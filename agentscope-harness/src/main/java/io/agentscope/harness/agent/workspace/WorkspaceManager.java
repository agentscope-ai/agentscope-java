/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.harness.agent.workspace;

import static io.agentscope.harness.agent.workspace.WorkspaceConstants.AGENTS_DIR;
import static io.agentscope.harness.agent.workspace.WorkspaceConstants.AGENTS_MD;
import static io.agentscope.harness.agent.workspace.WorkspaceConstants.KNOWLEDGE_DIR;
import static io.agentscope.harness.agent.workspace.WorkspaceConstants.KNOWLEDGE_MD;
import static io.agentscope.harness.agent.workspace.WorkspaceConstants.MEMORY_DIR;
import static io.agentscope.harness.agent.workspace.WorkspaceConstants.MEMORY_MD;
import static io.agentscope.harness.agent.workspace.WorkspaceConstants.SESSIONS_DIR;
import static io.agentscope.harness.agent.workspace.WorkspaceConstants.SKILLS_DIR;
import static io.agentscope.harness.agent.workspace.WorkspaceConstants.TASKS_DIR;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.BakedContextFilesystem;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.OverlayFilesystem;
import io.agentscope.harness.agent.filesystem.RoutedSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stateless accessor for workspace content using a two-layer read architecture.
 *
 * <p><strong>Read path:</strong> For every read (AGENTS.md, MEMORY.md, knowledge, etc.),
 * the {@link AbstractFilesystem} is queried first. If it returns non-empty content, that
 * content is used (filesystem overrides). Otherwise, the local workspace disk is read as a
 * fallback. The filesystem layer applies user/session scoping transparently via
 * {@link NamespaceFactory}.
 *
 * <p><strong>Write path:</strong> All writes (memory, sessions, etc.) go through the
 * {@link AbstractFilesystem}.
 *
 * <p><strong>Listing:</strong> File listings (memory files, knowledge files, session logs) union
 * results from both the filesystem layer and local disk, deduplicating by relative path.
 *
 * <p>Expected layout:
 *
 * <pre>
 * workspace/
 * ├── AGENTS.md
 * ├── MEMORY.md
 * ├── memory/YYYY-MM-DD.md
 * ├── skills/&lt;skill-name&gt;/SKILL.md
 * ├── knowledge/KNOWLEDGE.md
 * ├── knowledge/*
 * ├── subagents/&lt;id&gt;.md                     (subagent declarations)
 * ├── agents/&lt;agentId&gt;/workspace/           (isolated subagent runtime root, auto-created)
 * ├── agents/&lt;agentId&gt;/sessions/sessions.json
 * └── .agentscope-runtime/ — private native session journal (local backend)
 * </pre>
 */
public class WorkspaceManager implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceManager.class);
    private static final ObjectMapper TASK_RECORD_JSON =
            new ObjectMapper()
                    .registerModule(new JavaTimeModule())
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private static final TypeReference<Map<String, TaskRecord>> TASK_MAP_TYPE =
            new TypeReference<>() {};
    private static final Pattern DIRECT_TASK_SESSION_ID =
            Pattern.compile("[^/\\\\\\p{Cntrl}]{1,240}");
    private static final Pattern ENCODED_TASK_FILE = Pattern.compile("~[0-9a-f]{64}\\.task");
    private static final Pattern LEGACY_ENCODED_TASK_FILE = Pattern.compile("~[0-9a-f]{64}\\.json");

    /**
     * Per-path locks for workspace-relative files to prevent concurrent read-modify-write races.
     * Keyed by workspace-relative path (e.g. {@code agents/X/tasks/Y.json},
     * {@code agents/X/sessions/sessions.json}, {@code memory/YYYY-MM-DD.md}).
     *
     * <p>This is an in-process lock only. Workspace file RMW paths here are last-writer-wins
     * across replicas — {@code WorkspaceManager} does not perform server-side CAS. True
     * optimistic concurrency lives on {@code BaseStore#putIfVersion} and
     * {@code AgentStateStore#saveIfVersion}, not on these path locks.
     */
    private final Map<String, ReentrantLock> pathLocks = new ConcurrentHashMap<>();

    /**
     * Set of root-level memory paths already warned as un-namespaced leftovers. Prevents log spam
     * since memory is read on every call. Note: scoped to this manager instance, so a new instance
     * re-emits the warnings.
     */
    private final Set<String> warnedLegacyRootCopies = ConcurrentHashMap.newKeySet();

    private final Path workspace;
    private final AbstractFilesystem filesystem;
    private final AbstractFilesystem taskRoutes;
    private final RuntimeContext boundContext;
    private final NamespaceFactory namespaceFactory;
    private final WorkspaceIndex legacyIndex;

    public WorkspaceManager(Path workspace) {
        this(workspace, null, null, null);
    }

    public WorkspaceManager(Path workspace, AbstractFilesystem filesystem) {
        this(workspace, filesystem, null, null);
    }

    /** Creates a workspace with an explicit host-side namespace resolver. */
    public static WorkspaceManager withNamespace(
            Path workspace, AbstractFilesystem filesystem, NamespaceFactory namespaceFactory) {
        return new WorkspaceManager(workspace, filesystem, null, namespaceFactory);
    }

    /** @deprecated The caller's index is no longer used by workspace operations. */
    @Deprecated(since = "2.1.0")
    public WorkspaceManager(Path workspace, AbstractFilesystem filesystem, WorkspaceIndex index) {
        this(workspace, filesystem, index, null);
    }

    /** @deprecated Use the constructor without an index. */
    @Deprecated(since = "2.1.0")
    public WorkspaceManager(
            Path workspace,
            AbstractFilesystem filesystem,
            WorkspaceIndex index,
            NamespaceFactory namespaceFactory) {
        this(workspace, filesystem, index, namespaceFactory, null);
    }

    /** Creates a view whose file operations and task metadata use the supplied identity. */
    public static WorkspaceManager withBoundContext(
            Path workspace,
            AbstractFilesystem filesystem,
            NamespaceFactory namespaceFactory,
            RuntimeContext context) {
        return new WorkspaceManager(
                workspace, filesystem, null, namespaceFactory, Objects.requireNonNull(context));
    }

    private WorkspaceManager(
            Path workspace,
            AbstractFilesystem filesystem,
            WorkspaceIndex index,
            NamespaceFactory namespaceFactory,
            RuntimeContext boundContext) {
        if (workspace == null && filesystem == null) {
            throw new IllegalArgumentException("A workspace or filesystem is required");
        }
        this.workspace = workspace;
        this.taskRoutes = filesystem;
        this.boundContext = boundContext;
        this.filesystem =
                boundContext == null
                        ? filesystem
                        : new BakedContextFilesystem(filesystem, boundContext);
        this.namespaceFactory = namespaceFactory;
        this.legacyIndex = index;
    }

    /**
     * No-op. The manager holds no resources of its own; {@link AutoCloseable} is retained so
     * existing {@code try}-with-resources call sites keep compiling.
     */
    @Override
    public void close() {}

    public NamespaceFactory getNamespaceFactory() {
        return namespaceFactory;
    }

    /** @deprecated Returns only a caller-supplied index; the manager never creates or updates it. */
    @Deprecated(since = "2.1.0")
    public WorkspaceIndex getIndex() {
        return legacyIndex;
    }

    public AbstractFilesystem getFilesystem() {
        return filesystem;
    }

    /**
     * Validates the workspace exists and key files are present. Logs warnings for anything
     * missing. Called once at HarnessAgent build time.
     */
    public void validate() {
        if (workspace == null) {
            // Remote scopes cannot be inspected without the caller's identity.
            return;
        }
        if (!Files.isDirectory(workspace)) {
            log.warn(
                    "Workspace directory does not exist: {}. "
                            + "Please create it and add AGENTS.md.",
                    workspace.toAbsolutePath());
            return;
        }
        boolean agentsMdExists = Files.isRegularFile(workspace.resolve(AGENTS_MD));
        if (!agentsMdExists && filesystem != null) {
            try {
                agentsMdExists = filesystem.exists(RuntimeContext.empty(), AGENTS_MD);
            } catch (Exception e) {
                log.debug(
                        "Filesystem not available at build time, skipping exists check: {}",
                        e.getMessage());
            }
        }
        if (!agentsMdExists) {
            log.warn(
                    "AGENTS.md not found in workspace: {}. "
                            + "AGENTS.md defines persona and local conventions for the agent.",
                    workspace.toAbsolutePath());
        }
    }

    /** Returns the host workspace directory, or {@code null} for a remote-only workspace. */
    public Path getWorkspace() {
        return workspace;
    }

    /**
     * Resolves a workspace-relative path for runtime user data, applying namespace prefix.
     * Use for paths that contain per-user data (sessions, tasks, memory).
     *
     * <p>The runtime context is forwarded to the {@link NamespaceFactory} so per-call
     * identity (user/session) drives the namespace, not a shared mutable reference.
     */
    public Path resolveRuntimeDataPath(RuntimeContext rc, String relativePath) {
        if (workspace == null) {
            throw new IllegalStateException("Remote workspace has no host filesystem path");
        }
        List<String> ns = namespaceOf(rc);
        return ns.isEmpty()
                ? workspace.resolve(relativePath)
                : resolveInNamespace(ns, relativePath);
    }

    /** Namespace segments for this call; empty when nothing scopes the workspace. */
    private List<String> namespaceOf(RuntimeContext rc) {
        if (namespaceFactory == null) {
            return List.of();
        }
        List<String> ns = namespaceFactory.getNamespace(rc != null ? rc : RuntimeContext.empty());
        return ns == null ? List.of() : ns;
    }

    private Path resolveInNamespace(List<String> ns, String relativePath) {
        return workspace.resolve(String.join("/", ns)).resolve(relativePath);
    }

    /** Reads AGENTS.md content, returns empty string if not found. */
    public String readAgentsMd(RuntimeContext rc) {
        return readWithOverride(rc, AGENTS_MD);
    }

    /** Reads KNOWLEDGE.md content from the knowledge directory. */
    public String readKnowledgeMd(RuntimeContext rc) {
        return readWithOverride(rc, KNOWLEDGE_DIR + "/" + KNOWLEDGE_MD);
    }

    /**
     * Reads MEMORY.md content. Under a sandbox-backed filesystem this reads the host copy —
     * memory files are cross-call metadata written by the fire-and-forget flush after the
     * sandbox may be gone (#3110), so the host copy is the authoritative one; a stale sandbox
     * copy must never shadow it.
     */
    public String readMemoryMd(RuntimeContext rc) {
        return readMemoryFileUtf8(rc, MEMORY_MD);
    }

    /**
     * Reads a memory-family UTF-8 file (e.g. {@code MEMORY.md}, {@code memory/&lt;date&gt;.md},
     * memory state). Each family member follows the backend serving its own path — a routed
     * persistent store when one is mounted for it (e.g. on the {@code memory/} prefix), the
     * host runtime-data namespace when that backend is the per-call sandbox proxy (memory
     * files are cross-call metadata written by the fire-and-forget flush after the sandbox
     * may be gone, #3110), and a namespace-anchored two-layer read otherwise.
     *
     * <p><b>Durability assumption:</b> host-side routing presumes the host workspace outlives
     * the process or is shared across replicas. A stateless multi-replica deployment with
     * pod-local workspaces needs the whole family on a shared persistent backend — either a
     * non-sandbox persistent primary filesystem, or explicit routes covering both {@code
     * memory/} and root-level {@code MEMORY.md} — otherwise a session whose next call is
     * served by another replica sees no {@code MEMORY.md} and no ledgers.
     */
    public String readMemoryFileUtf8(RuntimeContext rc, String relativePath) {
        String normalized = managedPath(relativePath);
        if (normalized.isEmpty()) {
            return "";
        }
        if (memoryFilesRouteToLiveSandbox(normalized)) {
            Path hostPath = resolveRuntimeDataPath(rc, normalized);
            if (!Files.isRegularFile(hostPath)) {
                warnWhenSandboxLayerStillHolds(rc, normalized, hostPath);
            }
            return readFileQuietly(hostPath);
        }
        return readNamespacedRuntimeData(rc, normalized);
    }

    /**
     * Best-effort upgrade visibility (#3110): on the first calls after upgrading a sandbox
     * deployment the host copy does not exist yet while the pre-fix sandbox snapshot may
     * still hold one. The sandbox copy is deliberately not adopted — it is stale by design,
     * every post-stream write was already lost from it — so this only surfaces the situation
     * for an operator who wants to copy the file host-side. When the sandbox layer itself is
     * unreachable (post-lease) the probe is skipped silently: there is nothing left to adopt.
     */
    private void warnWhenSandboxLayerStillHolds(RuntimeContext rc, String relPath, Path hostPath) {
        try {
            if (filesystem.exists(rc, relPath)) {
                log.warn(
                        "Memory file {} exists in the sandbox layer but not host-side ({}); the"
                                + " host copy is authoritative (#3110) and sandbox content is not"
                                + " adopted — copy it host-side to keep it",
                        relPath,
                        hostPath);
            }
        } catch (Exception e) {
            log.debug("Sandbox presence probe failed for {}: {}", relPath, e.getMessage());
        }
    }

    /**
     * Appends to a memory-family UTF-8 file. Host-side append when the filesystem serving the
     * path is the per-call sandbox proxy (the fire-and-forget flush runs after the stream —
     * and possibly the sandbox — is gone, #3110); otherwise the standard filesystem
     * read-merge-write append.
     */
    public void appendMemoryFileUtf8(RuntimeContext rc, String relativePath, String content) {
        if (relativePath == null || content == null) {
            return;
        }
        String normalized = managedPath(relativePath);
        if (normalized.isEmpty()) {
            return;
        }
        if (memoryFilesRouteToLiveSandbox(normalized)) {
            ReentrantLock lock = pathLocks.computeIfAbsent(normalized, k -> new ReentrantLock());
            lock.lock();
            try {
                appendLocalPath(
                        resolveRuntimeDataPath(rc, normalized).normalize(), normalized, content);
            } finally {
                lock.unlock();
            }
            return;
        }
        appendUtf8WorkspaceRelative(rc, relativePath, content);
    }

    /**
     * Overwrites a memory-family UTF-8 file. Host-side atomic write when the filesystem
     * serving the path is the per-call sandbox proxy (#3110); otherwise the standard
     * filesystem write.
     */
    public void writeMemoryFileUtf8(RuntimeContext rc, String relativePath, String content) {
        if (relativePath == null || content == null) {
            return;
        }
        String normalized = managedPath(relativePath);
        if (normalized.isEmpty()) {
            return;
        }
        if (memoryFilesRouteToLiveSandbox(normalized)) {
            ReentrantLock lock = pathLocks.computeIfAbsent(normalized, k -> new ReentrantLock());
            lock.lock();
            try {
                writeLocalPath(
                        resolveRuntimeDataPath(rc, normalized).normalize(), normalized, content);
            } finally {
                lock.unlock();
            }
            return;
        }
        writeUtf8WorkspaceRelative(rc, relativePath, content);
    }

    /**
     * Reads a UTF-8 file under the workspace, using the two-layer pattern:
     * filesystem first, then local disk fallback.
     *
     * <p>Same namespace caveat as {@link #readWithOverride}: the fallback reads the workspace
     * root, so this suits build-time configuration files ({@code additionalContextFiles},
     * {@code tools.json}), not per-identity runtime data.
     */
    public String readManagedWorkspaceFileUtf8(RuntimeContext rc, String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return "";
        }
        if (workspace == null) {
            return readRemoteText(rc, managedPath(relativePath));
        }
        String normalized = normalizeRelativePath(relativePath);
        if (normalized.isEmpty()) {
            return "";
        }
        Path resolved = workspace.resolve(normalized).normalize();
        if (!resolved.startsWith(workspace)) {
            return "";
        }
        return readWithOverride(rc, normalized);
    }

    /**
     * Returns the {@code memory/} directory for the given context's runtime-data namespace —
     * the location memory files are stored when their IO is routed host-side (sandbox-backed
     * filesystems, #3110), mirroring the namespaced layout remote filesystems use.
     */
    public Path getMemoryDir(RuntimeContext rc) {
        return resolveRuntimeDataPath(rc, MEMORY_DIR);
    }

    public Path getSkillsDir() {
        return workspace == null ? null : workspace.resolve(SKILLS_DIR);
    }

    public Path getKnowledgeDir() {
        return workspace == null ? null : workspace.resolve(KNOWLEDGE_DIR);
    }

    /**
     * Lists knowledge files as host paths. Use {@link #listKnowledgeFileNames(RuntimeContext)}
     * when the workspace contains files that may not be representable as host paths.
     */
    public List<Path> listKnowledgeFiles(RuntimeContext rc) {
        List<Path> result = new ArrayList<>();
        for (String rel : collectKnowledgeFileNames(rc, true)) {
            result.add(workspace == null ? Path.of(rel) : workspace.resolve(rel));
        }
        return result;
    }

    /** Lists workspace-relative knowledge file names from the filesystem and local disk. */
    public List<String> listKnowledgeFileNames(RuntimeContext rc) {
        return collectKnowledgeFileNames(rc, false);
    }

    private List<String> collectKnowledgeFileNames(RuntimeContext rc, boolean hostPaths) {
        Set<String> relativePaths = new TreeSet<>();

        if (filesystem != null) {
            GlobResult glob = filesystem.glob(rc, "*", KNOWLEDGE_DIR);
            if (glob.isSuccess() && glob.matches() != null) {
                for (FileInfo fi : glob.matches()) {
                    String name = fi.path();
                    if (name != null && !name.isBlank()) {
                        String relative = name.startsWith("/") ? name.substring(1) : name;
                        // Portable backend results already inside knowledge/ are literal keys.
                        // Keep the fallback for backends reporting native separators.
                        relativePaths.add(
                                !hostPaths && relative.startsWith(KNOWLEDGE_DIR + "/")
                                        ? relative
                                        : normalizeRelativePath(name.trim()));
                    }
                }
            }
        }

        Path dir = getKnowledgeDir();
        if (dir != null && Files.isDirectory(dir)) {
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.filter(Files::isRegularFile)
                        .forEach(
                                p -> {
                                    String rel =
                                            workspace
                                                    .relativize(p.normalize())
                                                    .toString()
                                                    .replace('\\', '/');
                                    relativePaths.add(rel);
                                });
            } catch (IOException e) {
                log.warn("Failed to list knowledge files: {}", e.getMessage());
            }
        }

        return List.copyOf(relativePaths);
    }

    public Path getSessionDir(RuntimeContext rc, String agentId) {
        return resolveRuntimeDataPath(rc, AGENTS_DIR + "/" + agentId + "/" + SESSIONS_DIR);
    }

    /**
     * Returns the legacy session file path (.json) without creating directories.
     *
     * @deprecated Native session history is stored through ThreadJournalStore; use explicit migration
     *     when importing old state files.
     */
    @Deprecated
    public Path resolveSessionFile(RuntimeContext rc, String agentId, String sessionId) {
        return getSessionDir(rc, agentId).resolve(sessionId + ".json");
    }

    /**
     * Appends UTF-8 text to a workspace-relative file, creating parent directories when needed.
     * All writes go through the {@link AbstractFilesystem}.
     *
     * <p>A per-path {@link ReentrantLock} serialises concurrent callers so that the
     * read→merge→write cycle is atomic within this process. Across replicas the append is
     * last-writer-wins in hybrid mode. A remote-only workspace uses backend CAS.
     */
    public void appendUtf8WorkspaceRelative(
            RuntimeContext rc, String relativePath, String content) {
        if (relativePath == null || content == null) {
            return;
        }
        String normalized = managedPath(relativePath);
        if (normalized.isEmpty()) {
            return;
        }
        if (workspace == null) {
            WriteResult result = filesystem.appendText(rc, normalized, content);
            if (!result.isSuccess()) {
                throw new IllegalStateException(result.error());
            }
            return;
        }
        ReentrantLock lock = pathLocks.computeIfAbsent(normalized, k -> new ReentrantLock());
        lock.lock();
        try {
            if (filesystem == null) {
                appendLocalFile(normalized, content);
                return;
            }
            ReadResult rr = filesystem.read(rc, normalized, 0, 0);
            String existing = "";
            if (rr.isSuccess() && rr.fileData() != null && rr.fileData().content() != null) {
                existing = rr.fileData().content();
            }
            String merged = existing + content;
            filesystem.uploadFiles(
                    rc, List.of(Map.entry(normalized, merged.getBytes(StandardCharsets.UTF_8))));
        } finally {
            lock.unlock();
        }
    }

    // ==================== Task record methods ====================

    /**
     * {@code true} when the filesystem layer serving task-record paths is the per-call sandbox
     * proxy. Task records are cross-call orchestration metadata: the heartbeat and orphan
     * sweeper of {@code WorkspaceTaskRepository} maintain them from scheduler threads that run
     * outside any agent call, where {@code SandboxBackedFilesystem} holds no live sandbox and
     * every operation throws. In that case task-record IO is routed to the host workspace
     * directly — the same location used when no filesystem layer is configured — so task
     * liveness bookkeeping keeps working between calls. Explicit prefix routes (e.g. a
     * persistent store mounted for {@code agents/}) are respected and still take over.
     */
    private boolean taskRecordsRouteToLiveSandbox(String relPath) {
        return isLiveSandboxServingPath(relPath);
    }

    /**
     * {@code true} when the filesystem layer serving memory-file paths is the per-call sandbox
     * proxy. Memory files ({@code MEMORY.md}, {@code memory/*.md}, the memory state) are
     * cross-call metadata: the fire-and-forget flush and the periodic consolidation run AFTER
     * the agent event stream terminates — by then the sandbox lease may already be released,
     * and every write through {@code SandboxBackedFilesystem} would fail with "No active
     * sandbox" (#3110). When this holds, memory-file IO is routed to the host workspace
     * directly — the same location used when no filesystem layer is configured — so reads and
     * writes stay symmetric (a host-side write is never shadowed by a stale sandbox copy on
     * read). Explicit prefix routes are respected and still take over; each family member is
     * anchored on its own path, so a {@code memory/} prefix route moves the ledgers and the
     * watermark to the routed store while root-level {@code MEMORY.md} keeps following the
     * sandbox primary (host-side routing).
     */
    private boolean memoryFilesRouteToLiveSandbox(String relPath) {
        return isLiveSandboxServingPath(relPath);
    }

    private boolean isLiveSandboxServingPath(String relPath) {
        AbstractFilesystem fs = this.filesystem;
        if (fs instanceof RoutedSandboxFilesystem routed) {
            fs = routed.backendFor(relPath);
        }
        return fs instanceof SandboxBackedFilesystem;
    }

    /**
     * Upserts a {@link TaskRecord} in {@code agents/<agentId>/tasks/<sessionId>.json}.
     *
     * <p>Remote-only workspaces retain bounded single-segment hybrid keys. Longer IDs and IDs
     * containing separators or control characters use a bounded key instead. Legacy paths for
     * such IDs require explicit migration; guessing their spelling can alias another session.
     *
     * <p>Reads the existing map, merges or inserts the record keyed by {@code taskId}, then
     * writes the updated map back. Acquires a per-file {@link ReentrantLock} to prevent
     * concurrent read-modify-write races when multiple tasks share the same session file.
     */
    public void writeTaskRecord(
            RuntimeContext rc, String agentId, String sessionId, TaskRecord record) {
        if (agentId == null
                || agentId.isBlank()
                || sessionId == null
                || sessionId.isBlank()
                || record == null
                || record.getTaskId() == null) {
            return;
        }
        String rel = taskRecordPath(agentId, sessionId);
        registerTaskScope(rc, agentId);
        mutateTaskMap(
                rc,
                rel,
                map -> {
                    TaskRecord current = map.get(record.getTaskId());
                    // Re-evaluated after each CAS conflict: a delayed heartbeat must not revive a
                    // task that another node has already completed, cancelled, or declared
                    // orphaned.
                    if (current != null
                            && current.getStatus() != null
                            && current.getStatus().isTerminal()
                            && current.getStatus() != record.getStatus()) {
                        return false;
                    }
                    if (current != null
                            && current.isCancelRequested()
                            && !record.isCancelRequested()
                            && (record.getStatus() == null || !record.getStatus().isTerminal())) {
                        return false;
                    }
                    record.touch();
                    map.put(record.getTaskId(), record);
                    return true;
                });
    }

    private AbstractFilesystem taskFilesystem(String rel) {
        AbstractFilesystem fs = taskRoutes;
        while (fs != null) {
            if (fs instanceof CompositeFilesystem composite) {
                fs = composite.filesystemFor(rel);
            } else if (fs instanceof RoutedSandboxFilesystem routed) {
                fs = routed.backendFor(rel);
            } else if (fs instanceof OverlayFilesystem overlay) {
                fs = overlay.upper();
            } else {
                return fs;
            }
        }
        return null;
    }

    private RemoteFilesystem taskRemoteFilesystem(String rel) {
        AbstractFilesystem fs = taskFilesystem(rel);
        return fs instanceof RemoteFilesystem remote ? remote : null;
    }

    /**
     * Resolves the storage namespace for local task-handle identity. Uses the actual task
     * backend rather than the manager's host-path factory, which may have different anonymous
     * user rules or may be ignored by a shared local backend.
     *
     * @param rc call identity
     * @param agentId parent agent identifier
     * @param sessionId parent session identifier
     * @return an immutable namespace snapshot; empty for shared host task storage
     */
    public List<String> taskStorageNamespace(RuntimeContext rc, String agentId, String sessionId) {
        AbstractFilesystem fs = taskFilesystem(taskRecordPath(agentId, sessionId));
        if (fs == null || fs instanceof SandboxBackedFilesystem) {
            return List.of();
        }
        RuntimeContext context =
                boundContext != null ? boundContext : rc != null ? rc : RuntimeContext.empty();
        if (fs instanceof RemoteFilesystem remote) {
            return remote.storageNamespace(context);
        }
        if (fs instanceof LocalFilesystem local) {
            return local.storageNamespace(context);
        }
        NamespaceFactory factory = namespaceFactory;
        List<String> namespace = factory == null ? List.of() : factory.getNamespace(context);
        return namespace == null ? List.of() : List.copyOf(namespace);
    }

    private void registerTaskScope(RuntimeContext rc, String agentId) {
        RemoteFilesystem remote = taskRemoteFilesystem(taskRecordPath(agentId, "_"));
        if (remote != null) {
            try {
                remote.registerTaskScope(boundContext != null ? boundContext : rc, agentId);
            } catch (Exception e) {
                // Preserve best-effort persistence; subsequent reads/writes retry registration.
                log.warn(
                        "Failed to register task maintenance scope for agent {}: {}",
                        agentId,
                        e.getMessage());
            }
        }
    }

    /** A task record and the routing context required to maintain its original store scope. */
    public record ScopedTaskRecord(RuntimeContext context, TaskRecord record) {}

    /**
     * Lists task records for host-side maintenance across registered scopes. Ordinary task
     * reads remain scoped to the caller. Old files are included: downtime may exceed the
     * normal recent-file window while a non-terminal record still needs orphan recovery.
     */
    public Collection<ScopedTaskRecord> listTaskRecordsForMaintenance(String agentId) {
        RemoteFilesystem remote = taskRemoteFilesystem(taskRecordPath(agentId, "_"));
        List<RuntimeContext> contexts =
                boundContext != null
                        ? List.of(boundContext)
                        : remote == null
                                ? List.of(RuntimeContext.empty())
                                : remote.taskMaintenanceContexts(agentId);
        List<ScopedTaskRecord> records = new ArrayList<>();
        for (RuntimeContext context : contexts) {
            for (TaskRecord record : listAllTaskRecords(context, agentId, null)) {
                records.add(new ScopedTaskRecord(context, record));
            }
        }
        return records;
    }

    /**
     * Marks a local task orphaned only if the current persisted record is still stale.
     * Remote CAS retries recheck the heartbeat and terminal status before writing.
     */
    public boolean failOrphanedTask(
            RuntimeContext rc,
            String agentId,
            String sessionId,
            String taskId,
            Instant threshold,
            String error) {
        return mutateTaskMap(
                rc,
                taskRecordPath(agentId, sessionId),
                map -> {
                    TaskRecord current = map.get(taskId);
                    if (current == null
                            || current.getStatus() == null
                            || current.getStatus().isTerminal()
                            || current.isAgentProtocolTransport()
                            || current.getLastUpdatedAt() == null
                            || current.getLastUpdatedAt().isAfter(threshold)) {
                        return false;
                    }
                    current.setStatus(TaskStatus.FAILED);
                    current.setErrorMessage(error);
                    current.touch();
                    return true;
                });
    }

    private boolean mutateTaskMap(
            RuntimeContext rc, String rel, Function<Map<String, TaskRecord>, Boolean> mutation) {
        ReentrantLock lock = pathLocks.computeIfAbsent(rel, k -> new ReentrantLock());
        lock.lock();
        try {
            RemoteFilesystem remote = taskRemoteFilesystem(rel);
            boolean atomic = remote != null && remote.supportsAtomicUpdates();
            for (int attempt = 0; attempt < 5; attempt++) {
                if (!atomic) {
                    Map<String, TaskRecord> map = readTaskMap(rc, rel);
                    if (!mutation.apply(map)) {
                        return false;
                    }
                    persistTaskMap(rc, rel, map);
                    return true;
                }
                // Read through the route so prefix remapping and overlays remain intact.
                ReadResult read = filesystem.read(rc, rel, 0, 0);
                String json =
                        read.isSuccess() && read.fileData() != null
                                ? read.fileData().content()
                                : null;
                Map<String, TaskRecord> map = decodeTaskMap(rel, json);
                if (!mutation.apply(map)) {
                    return false;
                }
                String updated =
                        TASK_RECORD_JSON.writerWithDefaultPrettyPrinter().writeValueAsString(map);
                boolean written =
                        json == null
                                ? filesystem.write(rc, rel, updated).isSuccess()
                                : filesystem.edit(rc, rel, json, updated, false).isSuccess();
                if (written) {
                    return true;
                }
            }
            log.warn("Task record update conflicted repeatedly for {}", rel);
        } catch (IOException e) {
            log.error(
                    "Failed to parse or update task record store {}, aborting write to avoid data"
                            + " loss.",
                    rel,
                    e);
        } finally {
            lock.unlock();
        }
        return false;
    }

    /**
     * Reads a single {@link TaskRecord} by task ID, or {@link Optional#empty()} if not found.
     */
    public Optional<TaskRecord> readTaskRecord(
            RuntimeContext rc, String agentId, String sessionId, String taskId) {
        if (agentId == null
                || agentId.isBlank()
                || sessionId == null
                || sessionId.isBlank()
                || taskId == null
                || taskId.isBlank()) {
            return Optional.empty();
        }
        registerTaskScope(rc, agentId);
        String rel = taskRecordPath(agentId, sessionId);
        Map<String, TaskRecord> map = readTaskMapLocked(rc, rel);
        return Optional.ofNullable(map.get(taskId));
    }

    /**
     * Returns all {@link TaskRecord}s for the given agent and session, in insertion order.
     */
    public Collection<TaskRecord> listTaskRecords(
            RuntimeContext rc, String agentId, String sessionId) {
        if (agentId == null || agentId.isBlank() || sessionId == null || sessionId.isBlank()) {
            return Collections.emptyList();
        }
        registerTaskScope(rc, agentId);
        String rel = taskRecordPath(agentId, sessionId);
        return List.copyOf(readTaskMapLocked(rc, rel).values());
    }

    /**
     * Returns all {@link TaskRecord}s for the given agent across <em>all</em> sessions that have
     * been active within {@code recentWindow}, in no particular order.
     *
     * <p>Unions task JSON files from the local disk and the filesystem layer. Files whose last
     * modification time (from disk mtime or {@link FileInfo#modifiedAt()}) is known and older than
     * {@code recentWindow} are skipped. Maintenance passes no cutoff because old files may
     * contain non-terminal tasks whose executor disappeared during prolonged downtime.
     *
     * @param agentId the parent agent identifier
     * @param recentWindow only consider files modified within this duration; files known to be
     *     older are skipped; {@code null} includes all retained files
     */
    public Collection<TaskRecord> listAllTaskRecords(
            RuntimeContext rc, String agentId, Duration recentWindow) {
        if (agentId == null || agentId.isBlank()) {
            return Collections.emptyList();
        }
        Instant cutoff = recentWindow == null ? null : Instant.now().minus(recentWindow);
        String tasksRelDir = AGENTS_DIR + "/" + agentId + "/" + TASKS_DIR;

        // workspace-relative path → Optional<Instant> last-modified (empty = mtime unknown)
        Map<String, Optional<Instant>> relPaths = new LinkedHashMap<>();

        if (filesystem != null && !taskRecordsRouteToLiveSandbox(tasksRelDir)) {
            GlobResult glob =
                    filesystem.glob(
                            rc, workspace == null ? "*.{json,task}" : "*.json", tasksRelDir);
            if (glob.isSuccess() && glob.matches() != null) {
                for (FileInfo fi : glob.matches()) {
                    if (fi.path() == null || fi.path().isBlank()) {
                        continue;
                    }
                    String rel = normalizeRelativePath(fi.path().trim());
                    if (workspace == null && !isRemoteTaskFile(tasksRelDir, rel)) {
                        continue;
                    }
                    Instant mtime = parseInstantQuiet(fi.modifiedAt());
                    relPaths.put(rel, Optional.ofNullable(mtime));
                }
            }
        }

        Path tasksDir = workspace == null ? null : resolveRuntimeDataPath(rc, tasksRelDir);
        if (tasksDir != null && Files.isDirectory(tasksDir)) {
            try (Stream<Path> stream = Files.list(tasksDir)) {
                stream.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".json"))
                        .forEach(
                                p -> {
                                    String rel = tasksRelDir + "/" + p.getFileName();
                                    if (!relPaths.containsKey(rel)) {
                                        relPaths.put(rel, Optional.ofNullable(diskMtime(p)));
                                    }
                                });
            } catch (IOException e) {
                log.warn("Failed to list task files for agent {}: {}", agentId, e.getMessage());
            }
        }

        List<TaskRecord> all = new ArrayList<>();
        for (Map.Entry<String, Optional<Instant>> entry : relPaths.entrySet()) {
            Optional<Instant> mtime = entry.getValue();
            // Skip only when mtime is known and clearly before the cutoff
            if (cutoff != null && mtime.isPresent() && mtime.get().isBefore(cutoff)) {
                continue;
            }
            all.addAll(readTaskMapLocked(rc, entry.getKey()).values());
        }
        return all;
    }

    private static Instant parseInstantQuiet(String iso) {
        if (iso == null || iso.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(iso);
        } catch (Exception e) {
            return null;
        }
    }

    private Instant diskMtime(Path p) {
        try {
            return Files.getLastModifiedTime(p).toInstant();
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean isRemoteTaskFile(String directory, String path) {
        if (!path.startsWith(directory + "/")) return false;
        String file = path.substring(directory.length() + 1);
        // Do not discover a legacy nested path that per-session reads cannot address.
        if (file.endsWith(".json")) {
            String sessionId = file.substring(0, file.length() - ".json".length());
            return DIRECT_TASK_SESSION_ID.matcher(sessionId).matches();
        }
        return ENCODED_TASK_FILE.matcher(file).matches();
    }

    private String taskRecordPath(String agentId, String sessionId) {
        String fileName;
        if (workspace == null
                && sessionId != null
                && !DIRECT_TASK_SESSION_ID.matcher(sessionId).matches()) {
            try {
                // A hybrid session can literally be named "~<digest>"; its file ends in .json.
                fileName =
                        "~"
                                + HexFormat.of()
                                        .formatHex(
                                                MessageDigest.getInstance("SHA-256")
                                                        .digest(
                                                                sessionId.getBytes(
                                                                        StandardCharsets.UTF_8)))
                                + ".task";
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 unavailable", impossible);
            }
        } else {
            fileName = sessionId + ".json";
        }
        return AGENTS_DIR + "/" + agentId + "/" + TASKS_DIR + "/" + fileName;
    }

    /**
     * Acquires the per-file lock before delegating to {@link #readTaskMap(RuntimeContext, String)},
     * so that reads
     * are mutually exclusive with the read-modify-write cycle in {@link #writeTaskRecord}. This
     * prevents a concurrent writer's non-atomic file update (truncate → write) from being observed
     * as a partial JSON read.
     */
    private Map<String, TaskRecord> readTaskMapLocked(RuntimeContext rc, String rel) {
        ReentrantLock lock = pathLocks.computeIfAbsent(rel, k -> new ReentrantLock());
        lock.lock();
        try {
            try {
                return readTaskMap(rc, rel);
            } catch (IOException e) {
                // Surface corruption loudly, but do not mutate or reinitialize the backing file.
                log.error(
                        "Failed to parse task record store {}, returning empty in-memory view.",
                        rel,
                        e);
                return Collections.emptyMap();
            }
        } finally {
            lock.unlock();
        }
    }

    private Map<String, TaskRecord> readTaskMap(RuntimeContext rc, String rel) throws IOException {
        String json =
                taskRecordsRouteToLiveSandbox(rel)
                        // Same normalization/validation as the non-routed branch, so a poisoned
                        // sessionId cannot read outside the workspace via the host-disk path.
                        ? readFileQuietly(workspace.resolve(requireSafeRelativePath(rel)))
                        : readWritableWorkspaceRelativeUtf8(rc, rel);
        return decodeTaskMap(rel, json);
    }

    private Map<String, TaskRecord> decodeTaskMap(String rel, String json) throws IOException {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        Map<String, TaskRecord> map = TASK_RECORD_JSON.readValue(json, TASK_MAP_TYPE);
        if (workspace == null && map != null) {
            String file = rel.substring(rel.lastIndexOf('/') + 1);
            if (LEGACY_ENCODED_TASK_FILE.matcher(file).matches()) {
                String literalId = file.substring(0, file.length() - ".json".length());
                // An old encoded file has this spelling too. Never adopt or overwrite it
                // as a literal hybrid session unless its records agree on the owner.
                for (TaskRecord task : map.values()) {
                    if (task == null || !literalId.equals(task.getParentSessionId())) {
                        throw new IOException("Task file needs explicit migration: " + rel);
                    }
                }
            }
        }
        return map != null ? new LinkedHashMap<>(map) : new LinkedHashMap<>();
    }

    private void persistTaskMap(RuntimeContext rc, String rel, Map<String, TaskRecord> map) {
        try {
            String serialized =
                    TASK_RECORD_JSON.writerWithDefaultPrettyPrinter().writeValueAsString(map);
            if (taskRecordsRouteToLiveSandbox(rel)) {
                writeLocalFile(rel, serialized);
                return;
            }
            writeUtf8WorkspaceRelative(rc, rel, serialized);
        } catch (IOException e) {
            log.warn("Failed to write task record store {}: {}", rel, e.getMessage());
        }
    }

    /** Reads a workspace-relative file whose writes are namespaced, so its fallback stays there. */
    private String readWritableWorkspaceRelativeUtf8(RuntimeContext rc, String relativePath) {
        String normalized = managedPath(relativePath);
        if (normalized.isEmpty()) return "";
        return readNamespacedRuntimeData(rc, normalized);
    }

    /** Overwrites a workspace-relative UTF-8 file. All writes go through the filesystem. */
    public void writeUtf8WorkspaceRelative(RuntimeContext rc, String relativePath, String content) {
        if (relativePath == null || content == null) {
            return;
        }
        String normalized = managedPath(relativePath);
        if (normalized.isEmpty()) {
            return;
        }
        if (filesystem == null) {
            writeLocalFile(normalized, content);
            return;
        }
        filesystem.uploadFiles(
                rc, List.of(Map.entry(normalized, content.getBytes(StandardCharsets.UTF_8))));
    }

    // ==================== Skill self-learning helpers====================

    /**
     * Detection helper for the heuristic used by {@link #writeDraftSkillFile} and
     * {@link #moveSkill}: returns {@code true} when the lower layer of an overlay is a
     * non-local KV / remote backend (e.g. {@code RemoteFilesystem}). Drafts on such
     * stores should be stored on the lower layer so external approval systems can read
     * them across replicas.
     */
    private static boolean isRemoteLowerLayer(AbstractFilesystem fs) {
        if (!(fs instanceof OverlayFilesystem overlay)) {
            return false;
        }
        AbstractFilesystem lower = overlay.lower();
        if (lower == null) {
            return false;
        }
        String name = lower.getClass().getSimpleName();
        // Non-local KV / KV-overlay implementations expose their content cross-replica.
        return name.contains("Remote") || name.contains("Kv") || name.contains("KV");
    }

    /**
     * Write a single file under {@code skills/_drafts/} (or whatever drafts dir the caller
     * passes). When the underlying filesystem is an {@link OverlayFilesystem} backed by a
     * {@code RemoteFilesystem} lower layer, the draft is written directly to that lower layer
     * so it is visible to other replicas / external approval systems. Otherwise it goes
     * through the standard upper-layer write path.
     *
     * @param rc the runtime context (passed straight through to the filesystem)
     * @param relativePath workspace-relative path (must include the drafts prefix)
     * @param content UTF-8 content
     */
    public void writeDraftSkillFile(RuntimeContext rc, String relativePath, String content) {
        if (relativePath == null || content == null) {
            return;
        }
        String normalized = managedPath(relativePath);
        if (normalized.isEmpty()) {
            return;
        }
        if (filesystem instanceof OverlayFilesystem overlay && isRemoteLowerLayer(filesystem)) {
            // Cross-replica draft: target the shared (lower) backend directly.
            overlay.lower()
                    .uploadFiles(
                            rc,
                            List.of(
                                    Map.entry(
                                            normalized, content.getBytes(StandardCharsets.UTF_8))));
            return;
        }
        // Default path — same as writeUtf8WorkspaceRelative.
        writeUtf8WorkspaceRelative(rc, relativePath, content);
    }

    /**
     * Move a directory inside the workspace (used by promotion: {@code skills/_drafts/<x>}
     * → {@code skills/<x>}). Best-effort — falls back to the underlying filesystem's native
     * {@code move} when available; returns {@code true} on success.
     */
    public boolean moveSkill(RuntimeContext rc, String fromRelative, String toRelative) {
        if (fromRelative == null || toRelative == null || filesystem == null) {
            return false;
        }
        String src = managedPath(fromRelative);
        String dst = managedPath(toRelative);
        if (src.isEmpty() || dst.isEmpty()) {
            return false;
        }
        try {
            // For overlay+remote-lower setups: source might live on lower (drafts) and we
            // want destination to also be on lower so it stays cross-replica. The overlay
            // contract handles this transparently via its own move.
            WriteResult r = filesystem.move(rc, src, dst);
            return r.isSuccess();
        } catch (Exception e) {
            log.warn("moveSkill {} → {} failed: {}", src, dst, e.getMessage());
            return false;
        }
    }

    // ==================== Two-layer read/write helpers ====================

    /**
     * Two-layer read for shared content: filesystem first (a per-caller copy wins), then the
     * workspace-root copy. Per-identity data uses {@link #readNamespacedRuntimeData} instead.
     */
    private String readWithOverride(RuntimeContext rc, String relativePath) {
        if (workspace == null) {
            return readRemoteText(rc, relativePath);
        }
        String fsContent = readTextThroughFilesystem(rc, relativePath);
        if (!fsContent.isEmpty()) {
            return fsContent;
        }
        return readFileQuietly(workspace.resolve(relativePath));
    }

    /**
     * Two-layer read for per-identity runtime data: filesystem first, then the caller's namespace.
     * The fallback never reads the workspace root — a copy there belongs to no identity, and a
     * relative path such as {@code other-user/MEMORY.md} would name a sibling's directory.
     * Contexts without a namespace keep the historical root read.
     */
    private String readNamespacedRuntimeData(RuntimeContext rc, String relativePath) {
        if (workspace == null) {
            return readRemoteText(rc, relativePath);
        }
        String fsContent = readTextThroughFilesystem(rc, relativePath);
        if (!fsContent.isEmpty()) {
            return fsContent;
        }
        List<String> ns = namespaceOf(rc);
        if (filesystem == null || ns.isEmpty()) {
            // Nothing namespaces the write path either (see writeUtf8WorkspaceRelative), so
            // the root copy is the caller's own.
            return readFileQuietly(workspace.resolve(relativePath));
        }
        Path namespaced = resolveInNamespace(ns, relativePath);
        String content = readFileQuietly(namespaced);
        if (content.isEmpty()) {
            warnWhenUnnamespacedRootCopyExists(relativePath, namespaced);
        }
        return content;
    }

    /** Reports a pre-namespace root copy once per path, so an operator knows to move it. */
    private void warnWhenUnnamespacedRootCopyExists(String relPath, Path namespacedPath) {
        if (Files.isRegularFile(workspace.resolve(relPath))
                && warnedLegacyRootCopies.add(relPath)) {
            log.warn(
                    "Memory file {} exists at the workspace root but not in the caller's"
                            + " namespace ({}); root copies are no longer served to identified"
                            + " callers — move it into the namespace directory to keep it",
                    relPath,
                    namespacedPath);
        }
    }

    private String readFileQuietly(Path path) {
        if (!Files.isRegularFile(path)) {
            return "";
        }
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("Failed to read {}: {}", path, e.getMessage());
            return "";
        }
    }

    private String readTextThroughFilesystem(RuntimeContext rc, String filePath) {
        if (filesystem == null) {
            return "";
        }
        ReadResult r = filesystem.read(rc, filePath, 0, 0);
        if (!r.isSuccess() || r.fileData() == null) {
            return "";
        }
        String c = r.fileData().content();
        return c != null ? c : "";
    }

    private String readRemoteText(RuntimeContext rc, String path) {
        return path.isEmpty() ? "" : remoteText(filesystem.read(rc, path, 0, 0), path);
    }

    private static String remoteText(ReadResult result, String path) {
        if (result.isNotFound()) {
            return "";
        }
        if (!result.isSuccess() || result.fileData() == null) {
            throw new IllegalStateException(
                    "Cannot read remote workspace file " + path + ": " + result.error());
        }
        String content = result.fileData().content();
        return content == null ? "" : content;
    }

    private void appendLocalFile(String relativePath, String content) {
        appendLocalPath(workspace.resolve(relativePath).normalize(), relativePath, content);
    }

    private void appendLocalPath(Path local, String relativePath, String content) {
        if (!local.startsWith(workspace)) {
            log.warn("Refusing to write outside workspace: {}", relativePath);
            return;
        }
        try {
            if (local.getParent() != null) {
                Files.createDirectories(local.getParent());
            }
            Files.writeString(
                    local,
                    content,
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("Failed to append {}: {}", local, e.getMessage());
        }
    }

    /**
     * Atomically overwrites a workspace-relative UTF-8 file on local disk.
     *
     * <p>The content is first written to a sibling temp file, then renamed over the target using
     * {@link StandardCopyOption#ATOMIC_MOVE} (best-effort; falls back to a plain move when the
     * underlying filesystem does not support atomic rename). This prevents concurrent readers from
     * observing a partially-written file.
     */
    private void writeLocalFile(String relativePath, String content) {
        writeLocalPath(workspace.resolve(relativePath).normalize(), relativePath, content);
    }

    private void writeLocalPath(Path local, String relativePath, String content) {
        if (!local.startsWith(workspace)) {
            log.warn("Refusing to write outside workspace: {}", relativePath);
            return;
        }
        Path temp = local.resolveSibling(local.getFileName() + ".tmp." + UUID.randomUUID());
        try {
            if (local.getParent() != null) {
                Files.createDirectories(local.getParent());
            }
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                Files.move(
                        temp,
                        local,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException ex) {
                Files.move(temp, local, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            log.warn("Failed to write {}: {}", local, e.getMessage());
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
            }
        }
    }

    private String managedPath(String path) {
        if (workspace != null || filesystem.requiresLegacyFilesystemReplay()) {
            return requireSafeRelativePath(path);
        }
        if (path == null || path.isBlank()) return "";
        // A remote name is already a storage key. Validate without rewriting its characters.
        AbstractFilesystem.validatePath(path);
        return path.startsWith("/") && !path.startsWith("//") ? path.substring(1) : path;
    }

    static String normalizeRelativePath(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return "";
        }
        String s = relativePath.replace('\\', '/').stripLeading();
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        return s;
    }

    /**
     * Normalizes a caller-supplied relative path: converts backslashes to slashes, strips
     * leading whitespace/slashes, and rejects ".." segments.
     *
     * <p>Used for host-backed paths and historical replay. Returns "" for null or blank input.
     *
     * @throws IllegalArgumentException if the path contains a ".." segment
     */
    public static String requireSafeRelativePath(String relativePath) {
        String normalized = normalizeRelativePath(relativePath);
        if (!normalized.isEmpty()) {
            AbstractFilesystem.validatePath(normalized);
        }
        return normalized;
    }

    /**
     * Lists memory ledger files as {@link FileInfo}s (path, size, mtime) for watermark-based
     * eligibility filtering. Under a sandbox-backed filesystem the authoritative copies live
     * host-side in the context's runtime-data namespaced memory directory — the same scope
     * the memory-scoped IO reads and writes, mirroring the namespaced layout of remote
     * filesystems — so the listing is host-side too (the sandbox glob would throw once the
     * lease is released, and its copies are stale by design). Otherwise the filesystem
     * layer is globbed. This is the single home for memory listing so callers (consolidator,
     * tools) can never drift from the routing decision.
     */
    public List<FileInfo> listMemoryFileInfos(RuntimeContext rc) {
        if (memoryFilesRouteToLiveSandbox(MEMORY_DIR)) {
            List<FileInfo> out = new ArrayList<>();
            Path memDir = resolveRuntimeDataPath(rc, MEMORY_DIR);
            if (!Files.isDirectory(memDir)) {
                return out;
            }
            try (Stream<Path> walk = Files.list(memDir)) {
                walk.filter(Files::isRegularFile)
                        .filter(pp -> pp.toString().endsWith(".md"))
                        .forEach(
                                pp -> {
                                    try {
                                        out.add(
                                                FileInfo.ofFile(
                                                        MEMORY_DIR + "/" + pp.getFileName(),
                                                        Files.size(pp),
                                                        Files.getLastModifiedTime(pp).toMillis()));
                                    } catch (IOException e) {
                                        log.warn("Failed to stat {}: {}", pp, e.getMessage());
                                    }
                                });
            } catch (IOException e) {
                log.warn("Failed to list host memory dir: {}", e.getMessage());
            }
            return out;
        }
        List<FileInfo> out = new ArrayList<>();
        if (filesystem != null) {
            GlobResult glob = filesystem.glob(rc, "*.md", MEMORY_DIR);
            if (glob != null && glob.isSuccess() && glob.matches() != null) {
                out.addAll(glob.matches());
            }
        }
        return out;
    }

    /**
     * Moves a memory ledger within its authoritative backend. Sandbox-backed paths use the
     * same host runtime-data namespace as memory reads, writes and listing; persistent
     * filesystem routes retain their native move behavior. Moves between host and persistent
     * backends are rejected rather than copying or deleting a potentially stale sandbox file.
     */
    public WriteResult moveMemoryFile(RuntimeContext rc, String fromRelative, String toRelative) {
        String src = managedPath(fromRelative);
        String dst = managedPath(toRelative);
        if (!src.startsWith(MEMORY_DIR + "/") || !dst.startsWith(MEMORY_DIR + "/")) {
            return WriteResult.fail("Memory moves require paths under memory/");
        }
        boolean hostSource = memoryFilesRouteToLiveSandbox(src);
        boolean hostTarget = memoryFilesRouteToLiveSandbox(dst);
        if (hostSource != hostTarget) {
            return WriteResult.fail(
                    "Cannot move memory files between host and filesystem backends");
        }
        if (!hostSource) {
            return filesystem == null
                    ? WriteResult.fail("No filesystem configured")
                    : filesystem.move(rc, src, dst);
        }
        Path from = resolveRuntimeDataPath(rc, src);
        Path to = resolveRuntimeDataPath(rc, dst);
        if (!Files.exists(from)) {
            return WriteResult.fail("Source does not exist: " + src);
        }
        try {
            Files.createDirectories(to.getParent());
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
            return WriteResult.ok(dst);
        } catch (IOException e) {
            return WriteResult.fail(
                    "Error moving '" + src + "' to '" + dst + "': " + e.getMessage());
        }
    }

    /**
     * After a failed daily archive move, checks whether another worker already moved the source.
     * Both observations use the same runtime namespace and backend routing as the move.
     */
    public boolean isDailyMemoryFileArchived(RuntimeContext rc, LocalDate date) {
        String name = date + ".md";
        String src = MEMORY_DIR + "/" + name;
        String archive = MEMORY_DIR + "/archive";
        String dst = archive + "/" + name;
        boolean host = memoryFilesRouteToLiveSandbox(src);
        if (host != memoryFilesRouteToLiveSandbox(dst)) {
            return false;
        }
        if (host) {
            return Files.notExists(resolveRuntimeDataPath(rc, src))
                    && Files.isRegularFile(resolveRuntimeDataPath(rc, dst));
        }
        if (filesystem == null || filesystem.exists(rc, src)) {
            return false;
        }
        // exists() also returns true for directories; require the exact archived file instead.
        GlobResult glob = filesystem.glob(rc, name, archive);
        if (glob == null || !glob.isSuccess() || glob.matches() == null) {
            return false;
        }
        String namespaced =
                workspace == null
                        ? dst
                        : toWorkspaceRelativeString(resolveRuntimeDataPath(rc, dst));
        return glob.matches().stream()
                .anyMatch(
                        file -> {
                            String path = managedPath(file.path());
                            return !file.isDirectory()
                                    && (path.equals(dst) || path.equals(namespaced));
                        });
    }

    /**
     * Returns workspace-relative paths of all memory files ({@code MEMORY.md} and {@code
     * memory/*.md}), unioning the {@link AbstractFilesystem} layer and the local disk,
     * deduplicating by relative path. Each family member is anchored on the backend serving
     * its own path: {@code MEMORY.md} is root-level — a {@code memory/} prefix route never
     * matches it, so under a sandbox-backed filesystem its authoritative copy lives
     * host-side and its existence is never probed through the per-call sandbox proxy —
     * while the ledgers follow the backend serving {@code memory/} (a routed store when one
     * is mounted, the host side under a bare sandbox). The local part observes the context's
     * runtime-data namespace — the same namespaced scope the memory-scoped IO writes when
     * routed host-side (user isolation preserved) and the location {@code getMemoryDir}
     * resolves.
     */
    public List<String> listMemoryFilePaths(RuntimeContext rc) {
        Set<String> paths = new LinkedHashSet<>();

        if (filesystem != null) {
            // Under a sandbox-backed filesystem MEMORY.md lives host-side (#3110): the
            // sandbox copy is stale-by-design, and probing it after the lease is released
            // would throw. The ledgers glob follows the memory/ directory's own backend.
            if (!memoryFilesRouteToLiveSandbox(MEMORY_MD)) {
                ReadResult memMd = filesystem.read(rc, MEMORY_MD, 0, 1);
                if (memMd.isSuccess()) {
                    paths.add(MEMORY_MD);
                }
            }
            if (!memoryFilesRouteToLiveSandbox(MEMORY_DIR)) {
                GlobResult glob = filesystem.glob(rc, "*.md", MEMORY_DIR);
                if (glob.isSuccess() && glob.matches() != null) {
                    for (FileInfo fi : glob.matches()) {
                        if (fi.path() != null && !fi.path().isBlank()) {
                            String rel =
                                    managedPath(workspace == null ? fi.path() : fi.path().trim());
                            if (!rel.isEmpty()) {
                                paths.add(rel);
                            }
                        }
                    }
                }
            }
        }

        if (workspace == null) {
            return new ArrayList<>(paths);
        }
        if (Files.isRegularFile(resolveRuntimeDataPath(rc, MEMORY_MD))) {
            paths.add(MEMORY_MD);
        }
        Path memDir = getMemoryDir(rc);
        if (Files.isDirectory(memDir)) {
            try (Stream<Path> walk = Files.list(memDir)) {
                walk.filter(p -> p.toString().endsWith(".md"))
                        .filter(Files::isRegularFile)
                        .forEach(p -> paths.add(MEMORY_DIR + "/" + p.getFileName()));
            } catch (IOException e) {
                log.warn("Failed to list memory dir: {}", e.getMessage());
            }
        }
        return new ArrayList<>(paths);
    }

    /** Workspace-relative path for indexing. */
    public String toWorkspaceRelativeString(Path absoluteUnderWorkspace) {
        return workspace
                .relativize(absoluteUnderWorkspace.normalize())
                .toString()
                .replace('\\', '/');
    }
}
