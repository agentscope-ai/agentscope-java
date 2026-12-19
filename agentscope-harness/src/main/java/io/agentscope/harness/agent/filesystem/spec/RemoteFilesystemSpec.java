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
package io.agentscope.harness.agent.filesystem.spec;

import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.OverlayFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.workspace.LocalFsMode;
import io.agentscope.harness.agent.workspace.PathPolicy;
import io.agentscope.harness.agent.workspace.WorkspaceIndex;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Specification for the non-sandbox "composite" filesystem mode.
 *
 * <p>This spec produces a {@link CompositeFilesystem} that blends:
 *
 * <ul>
 *   <li>a plain {@link LocalFilesystem} (no shell) for workspace-local, unmanaged files;
 *   <li>per-route {@link RemoteFilesystem} instances for cross-node paths (memory, skills,
 *       subagents, knowledge, sessions, tasks). Each route gets its own store namespace
 *       segment to prevent key collisions across routes.
 * </ul>
 *
 * <p>Because the default backend is {@link LocalFilesystem} (not {@link LocalFilesystemWithShell}),
 * shell execution is intentionally not available in this mode — use a sandbox filesystem spec or
 * {@link LocalFilesystemWithShell} if shell is required.
 *
 * <p>Default shared routes (each gets an isolated store namespace segment):
 *
 * <ul>
 *   <li>{@code AGENTS.md}, {@code MEMORY.md} → segment {@code root}
 *   <li>{@code memory/} → segment {@code memory}
 *   <li>{@code skills/} → segment {@code skills}
 *   <li>{@code subagents/} → segment {@code subagents}
 *   <li>{@code knowledge/} → segment {@code knowledge}
 *   <li>{@code plans/} → segment {@code plans}
 *   <li>{@code agents/<agentId>/sessions/} → segment {@code sessions}
 *   <li>{@code agents/<agentId>/tasks/} → segment {@code tasks}
 * </ul>
 *
 * <p>The store namespace for shared files is controlled by {@link #isolationScope(IsolationScope)},
 * which mirrors the sandbox isolation semantics:
 *
 * <ul>
 *   <li>{@link IsolationScope#SESSION} — namespace per session</li>
 *   <li>{@link IsolationScope#USER} (default) — namespace per user, shared across sessions</li>
 *   <li>{@link IsolationScope#AGENT} — namespace per agent, shared across all users</li>
 *   <li>{@link IsolationScope#GLOBAL} — single global namespace</li>
 * </ul>
 */
public class RemoteFilesystemSpec {

    private BaseStore store;
    private boolean autoInjectedStore;
    private final Set<String> extraSharedPrefixes = new LinkedHashSet<>();
    private String anonymousUserId = "_default";
    private IsolationScope isolationScope = IsolationScope.USER;
    private WorkspaceIndex workspaceIndex = null;
    private boolean sharedLocalWorkspace = false;

    /**
     * Path-resolution policy for the default backend. {@code null} keeps the historical
     * behaviour: {@link LocalFsMode#SANDBOXED} when {@link #sharedLocalWorkspace(boolean)} is on,
     * {@link LocalFsMode#UNRESTRICTED} otherwise (#2689).
     */
    private LocalFsMode mode = null;

    /** Extra host directories allowed by absolute path under {@link LocalFsMode#ROOTED}. */
    private final List<Path> additionalRoots = new ArrayList<>();

    /**
     * Read-only lower layer for the default backend. {@code null} (the default) leaves the
     * default backend single-layered, as before (#2689).
     */
    private Path project = null;

    /**
     * Creates a remote filesystem spec that defers store resolution to
     * {@link io.agentscope.harness.agent.DistributedStore#baseStore()}.
     *
     * <p>When used with {@code HarnessAgent.builder().distributedStore(store)},
     * the store is injected automatically during build. Without a distributed store,
     * an {@link IllegalStateException} is thrown at build time.
     */
    public RemoteFilesystemSpec() {
        this.store = null;
    }

    public RemoteFilesystemSpec(BaseStore store) {
        if (store == null) {
            throw new IllegalArgumentException("store must not be null");
        }
        this.store = store;
    }

    /**
     * Returns whether the store has been set (either via constructor or injection).
     */
    public boolean hasStore() {
        return store != null;
    }

    /**
     * Returns the configured {@link BaseStore}, or {@code null} if not yet set.
     *
     * <p>Used by coordination wiring (e.g. {@code PeriodicGate}) when a remote filesystem is
     * present without a full {@code DistributedStore}.
     */
    public BaseStore store() {
        return store;
    }

    /**
     * Injects the store if not already set. Called by the builder during auto-wiring.
     */
    public void injectStoreIfAbsent(BaseStore store) {
        if (this.store == null) {
            this.store = store;
            this.autoInjectedStore = true;
        }
    }

    /**
     * Restores a store captured before a failed HarnessAgent build. A store supplied through
     * the constructor remains explicit caller configuration and is not changed.
     */
    public void restoreAutoInjectedStore(BaseStore previousStore) {
        if (autoInjectedStore) {
            this.store = previousStore;
            this.autoInjectedStore = previousStore != null;
        }
    }

    /**
     * Adds an extra workspace-relative prefix routed to the shared store.
     *
     * <p>Examples: {@code knowledge/}, {@code prompts/}.
     */
    public RemoteFilesystemSpec addSharedPrefix(String prefix) {
        if (prefix != null && !prefix.isBlank()) {
            extraSharedPrefixes.add(normalizePrefix(prefix));
        }
        return this;
    }

    /**
     * Sets the fallback user identifier when runtime {@code userId} is absent/blank.
     */
    public RemoteFilesystemSpec anonymousUserId(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("anonymous user id must not be blank");
        }
        this.anonymousUserId = userId;
        return this;
    }

    /**
     * Sets the isolation scope that controls the store namespace for shared files.
     *
     * <p>Mirrors the sandbox {@link io.agentscope.harness.agent.sandbox.SandboxContext} isolation
     * semantics. Defaults to {@link IsolationScope#USER}.
     *
     * @param scope isolation scope
     * @return this spec
     */
    public RemoteFilesystemSpec isolationScope(IsolationScope scope) {
        if (scope == null) {
            throw new IllegalArgumentException("isolation scope must not be null");
        }
        this.isolationScope = scope;
        return this;
    }

    public IsolationScope getIsolationScope() {
        return isolationScope;
    }

    /**
     * Sets the workspace index for accelerating remote filesystem reads (ls/glob/exists/grep).
     * If not set, the remote filesystem falls back to full store scans.
     */
    public RemoteFilesystemSpec workspaceIndex(WorkspaceIndex index) {
        this.workspaceIndex = index;
        return this;
    }

    /**
     * When {@code true}, the default backend (everything not routed to a shared prefix) serves
     * the workspace root directly: no per-user namespace prefix and sandboxed path resolution.
     * Files the host application writes to the workspace root with plain {@code java.nio}
     * (e.g. {@code uploads/<sessionId>/result.md}) become visible to {@code read_file} /
     * {@code list_files} / {@code grep_files}, and absolute paths outside the workspace are
     * rejected instead of traversing up to the filesystem root — with the default namespaced
     * backend such reads resolve to {@code {workspace}/{userId}/...}, which the host never
     * writes, and UNRESTRICTED resolution lets {@code list_files} walk up to the drive root.
     *
     * <p>Shared prefix routes ({@code memory/}, {@code skills/}, ...) keep their per-user store
     * namespaces; only the default backend changes.
     *
     * <p><b>Not safe for multi-tenant workspaces:</b> shared mode disables per-user namespace
     * isolation at the workspace root — users/sessions configured on the same workspace
     * directory will read and overwrite each other's files there. Intended for single-tenant
     * host-app integrations where the host writes uploads directly to the workspace.
     *
     * <p>Defaults to {@code false}, preserving the namespaced default backend (#3245).
     *
     * @param shared whether the default backend serves the shared workspace root
     * @return this spec
     */
    public RemoteFilesystemSpec sharedLocalWorkspace(boolean shared) {
        this.sharedLocalWorkspace = shared;
        return this;
    }

    /**
     * Sets the path-resolution policy for the default backend — the layer that serves every
     * path not routed to a shared prefix. Mirrors {@link LocalFilesystemSpec#mode(LocalFsMode)}
     * so path confinement no longer has to be traded away for a shared store (#2689).
     *
     * <p>In {@link LocalFsMode#ROOTED} an absolute path is accepted only when it falls under the
     * workspace, the {@link #project(Path)} root, or an {@link #addRoot(Path)} root; anything
     * else is rejected with a {@link SecurityException} instead of being read from the host
     * filesystem. {@link LocalFsMode#SANDBOXED} anchors every path to the workspace root, and
     * {@link LocalFsMode#UNRESTRICTED} passes absolute paths through unchanged.
     *
     * <p>Shared prefix routes ({@code memory/}, {@code skills/}, ...) are unaffected: they
     * resolve through the store, not the host filesystem.
     *
     * <p>Defaults to {@code null}, which keeps the historical behaviour: {@code SANDBOXED} when
     * {@link #sharedLocalWorkspace(boolean)} is enabled, {@code UNRESTRICTED} otherwise.
     *
     * @param mode path-resolution policy, or {@code null} to restore the default
     * @return this spec
     */
    public RemoteFilesystemSpec mode(LocalFsMode mode) {
        this.mode = mode;
        return this;
    }

    /** Returns the configured mode, or {@code null} when the per-default behaviour applies. */
    public LocalFsMode getMode() {
        return mode;
    }

    /**
     * Adds an extra host directory the agent may address by absolute path under
     * {@link LocalFsMode#ROOTED}. {@code null} is ignored. Has no effect in the other modes,
     * which do not consult the path policy. Mirrors {@link LocalFilesystemSpec#addRoot(Path)}.
     *
     * @param root extra root to allow
     * @return this spec
     */
    public RemoteFilesystemSpec addRoot(Path root) {
        if (root != null) {
            additionalRoots.add(root);
        }
        return this;
    }

    /**
     * Replaces the extra host directories. See {@link #addRoot(Path)}.
     *
     * @param roots extra roots ({@code null} clears)
     * @return this spec
     */
    public RemoteFilesystemSpec additionalRoots(Collection<Path> roots) {
        additionalRoots.clear();
        if (roots != null) {
            for (Path root : roots) {
                addRoot(root);
            }
        }
        return this;
    }

    /** Snapshot of the configured extra roots. */
    public List<Path> getAdditionalRoots() {
        return List.copyOf(additionalRoots);
    }

    /**
     * Sets a read-only lower layer for the default backend, so workspace-relative paths the
     * model produces (e.g. {@code some-repo/Foo.java}) resolve against this directory when the
     * workspace has no such file. Mirrors {@link LocalFilesystemSpec#project(Path)} (#2689).
     *
     * <p>Writes always land in the workspace layer; reads check the workspace first and fall
     * back to the project, giving copy-on-write semantics. A workspace nested inside the
     * project is hidden from the lower layer so the namespaced workspace is not reachable
     * twice. The project root also joins the {@link LocalFsMode#ROOTED} allow-list.
     *
     * <p>Unlike {@link LocalFilesystemSpec}, this spec has no project default: leaving it unset
     * keeps the single-layer default backend this spec has always produced.
     *
     * @param project project root, or {@code null} for no lower layer
     * @return this spec
     */
    public RemoteFilesystemSpec project(Path project) {
        this.project = project;
        return this;
    }

    /** Returns the configured project root, or {@code null} when no lower layer is used. */
    public Path getProject() {
        return project;
    }

    /**
     * Builds the composite filesystem described by this spec.
     *
     * <ul>
     *   <li>default backend: {@link LocalFilesystem} (no shell), per-user namespaced
     *   <li>shared <b>prefix</b> routes ({@code memory/}, {@code skills/}, {@code subagents/},
     *       {@code knowledge/}, {@code plans/}, {@code agents/<id>/sessions/},
     *       {@code agents/<id>/tasks/}, plus
     *       any {@code addSharedPrefix} extras): wrapped in an {@link OverlayFilesystem} where
     *       the <em>upper</em> layer is the {@link RemoteFilesystem} (per-user, persisted in the
     *       {@link BaseStore}) and the <em>lower</em> layer is a read-only {@link LocalFilesystem}
     *       rooted at {@code workspace.resolve(<routeDir>)}. So scaffolded template content under
     *       {@code <workspace>/skills/}, {@code <workspace>/subagents/}, etc. is visible as a
     *       baseline; per-user edits land in the remote store via copy-on-write and override the
     *       template on subsequent reads.
     *   <li>{@code AGENTS.md}, {@code MEMORY.md}, {@code tools.json} exact-file routes: wrapped
     *       in an {@link OverlayFilesystem} where the <em>upper</em> is the {@code root}-segment
     *       {@link RemoteFilesystem} and the <em>lower</em> is a read-only {@link LocalFilesystem}
     *       rooted at the workspace, so the scaffolded template files at the workspace root are
     *       visible as the baseline. {@link CompositeFilesystem} does not recurse into exact-file
     *       routes when listing/globbing the tree; it performs a single {@code exists} check
     *       against the overlay, which is satisfied by either layer.
     * </ul>
     */
    public AbstractFilesystem toFilesystem(
            Path workspace, String agentId, NamespaceFactory localNamespaceFactory) {
        if (store == null) {
            throw new IllegalStateException(
                    "RemoteFilesystemSpec has no BaseStore. Either pass one via the constructor"
                            + " or configure a DistributedStore on the HarnessAgent builder.");
        }
        String effectiveAgentId = agentId == null || agentId.isBlank() ? "HarnessAgent" : agentId;
        AbstractFilesystem local = defaultBackend(workspace, localNamespaceFactory);

        // Read-only workspace-root template view for the exact-file overlays below. The lower
        // technically exposes the entire workspace, but CompositeFilesystem does not recurse into
        // exact-file routes (it does single-key exists/read), so the over-exposure is unreachable.
        LocalFilesystem workspaceTemplate = new LocalFilesystem(workspace, true, 10, null);

        Map<String, AbstractFilesystem> routes = new LinkedHashMap<>();
        routes.put("AGENTS.md", exactFileOverlay("root", effectiveAgentId, workspaceTemplate));
        routes.put("MEMORY.md", exactFileOverlay("root", effectiveAgentId, workspaceTemplate));
        routes.put("tools.json", exactFileOverlay("root", effectiveAgentId, workspaceTemplate));
        routes.put(
                "memory/", overlayRoute(workspace.resolve("memory"), "memory", effectiveAgentId));
        routes.put(
                "skills/", overlayRoute(workspace.resolve("skills"), "skills", effectiveAgentId));
        routes.put(
                "subagents/",
                overlayRoute(workspace.resolve("subagents"), "subagents", effectiveAgentId));
        routes.put(
                "knowledge/",
                overlayRoute(workspace.resolve("knowledge"), "knowledge", effectiveAgentId));
        routes.put("plans/", overlayRoute(workspace.resolve("plans"), "plans", effectiveAgentId));
        AbstractFilesystem sessions =
                overlayRoute(
                        workspace.resolve("agents").resolve(effectiveAgentId).resolve("sessions"),
                        "sessions",
                        effectiveAgentId);
        routes.put("agents/" + effectiveAgentId + "/sessions/", sessions);
        routes.put(
                "agents/" + effectiveAgentId + "/tasks/",
                overlayRoute(
                        workspace.resolve("agents").resolve(effectiveAgentId).resolve("tasks"),
                        "tasks",
                        effectiveAgentId));
        for (String extra : extraSharedPrefixes) {
            String segment = routeSegmentFromPrefix(extra);
            routes.put(extra, overlayRoute(workspace.resolve(segment), segment, effectiveAgentId));
        }
        return new CompositeFilesystem(local, routes, sessions);
    }

    /**
     * Builds the default backend: the layer serving every path not matched by a shared route.
     *
     * <p>{@link #mode(LocalFsMode)} selects the path-resolution policy; when it is unset the
     * historical behaviour applies — {@link LocalFsMode#SANDBOXED} with
     * {@link #sharedLocalWorkspace(boolean)} (shared root, no namespace prefix, traversal
     * blocked, #3245), {@link LocalFsMode#UNRESTRICTED} otherwise. {@link #project(Path)} adds a
     * read-only lower layer for workspace-relative paths that the workspace does not hold
     * (#2689).
     */
    private AbstractFilesystem defaultBackend(
            Path workspace, NamespaceFactory localNamespaceFactory) {
        NamespaceFactory effectiveNamespaceFactory =
                sharedLocalWorkspace ? null : localNamespaceFactory;
        LocalFsMode effectiveMode =
                mode != null
                        ? mode
                        : (sharedLocalWorkspace ? LocalFsMode.SANDBOXED : LocalFsMode.UNRESTRICTED);

        List<Path> policyRoots = new ArrayList<>();
        policyRoots.add(workspace);
        if (project != null) {
            policyRoots.add(project);
        }
        policyRoots.addAll(additionalRoots);
        PathPolicy pathPolicy = PathPolicy.of(policyRoots);

        LocalFilesystem upper =
                new LocalFilesystem(
                        workspace, effectiveMode, pathPolicy, 10, effectiveNamespaceFactory);
        if (effectiveMode == LocalFsMode.ROOTED && effectiveNamespaceFactory != null) {
            // The namespace prefix only scopes relative keys, so without the boundary an
            // absolute path under the shared workspace root would reach another user's
            // namespace directory (#3261).
            upper = upper.namespaceBoundary(true);
        }
        if (project == null) {
            return upper;
        }

        LocalFilesystem lower = new LocalFilesystem(project, true, 10, null);
        Path projectRoot = project.toAbsolutePath().normalize();
        Path projectReal = realOrSelf(project);
        Path workspaceReal = realOrSelf(workspace);
        // A workspace nested in the project must stay invisible to the lower layer, which has no
        // namespace prefix and would otherwise expose every user's workspace directory.
        if (!workspaceReal.equals(projectReal) && workspaceReal.startsWith(projectReal)) {
            // Registered in the project's own spelling, because that is what the walk uses.
            Path hiddenRoot = projectRoot.resolve(projectReal.relativize(workspaceReal));
            lower = lower.excludeSubtree(hiddenRoot);
            upper = upper.refuseTraversal(hiddenRoot);
        }
        return OverlayFilesystem.of(upper, lower);
    }

    /** Real path of an existing directory, or its absolute form when it cannot be resolved. */
    private static Path realOrSelf(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        try {
            return absolute.toRealPath();
        } catch (IOException e) {
            return absolute;
        }
    }

    /**
     * Builds an {@link OverlayFilesystem} for a workspace-prefix route. The upper layer is the
     * per-user {@link RemoteFilesystem} backed by {@link BaseStore}; the lower layer is a read-only
     * {@link LocalFilesystem} rooted at {@code localTemplateDir} so scaffolded template content is
     * visible as the baseline. {@code virtualMode=true} on the lower so it reports paths anchored
     * to its own root, which is what {@link CompositeFilesystem}'s route remapping expects.
     */
    private OverlayFilesystem overlayRoute(
            Path localTemplateDir, String routeSegment, String agentId) {
        RemoteFilesystem upper = remoteForRoute(routeSegment, agentId);
        LocalFilesystem lower = new LocalFilesystem(localTemplateDir, true, 10, null);
        return new OverlayFilesystem(upper, lower);
    }

    /**
     * Builds an {@link OverlayFilesystem} for an exact-file route (e.g. {@code AGENTS.md}).
     * The upper layer is the per-user {@link RemoteFilesystem} on the {@code root} namespace
     * segment; the lower layer is the shared workspace-root {@link LocalFilesystem} so the
     * scaffolded template file ({@code workspace/<filename>}) is visible as the baseline.
     */
    private OverlayFilesystem exactFileOverlay(
            String routeSegment, String agentId, LocalFilesystem workspaceTemplate) {
        RemoteFilesystem upper = remoteForRoute(routeSegment, agentId);
        return new OverlayFilesystem(upper, workspaceTemplate);
    }

    /**
     * Resolves the shared journal backend for a sandbox without mounting any remote file routes.
     * In USER scope, anonymous sandbox calls fall back to the current session.
     *
     * @param agentId resolved agent identity
     * @param parentAgentId enclosing agent identity for an isolated subagent, or {@code null}
     * @return remote filesystem for native Thread journals
     */
    public RemoteFilesystem sandboxJournalFilesystem(String agentId, String parentAgentId) {
        NamespaceFactory base = storeNamespace(agentId, true);
        return remoteForRoute(
                "sessions",
                parentAgentId == null
                        ? base
                        : rc -> {
                            List<String> namespace =
                                    new ArrayList<>(List.of("agents", parentAgentId, "subagents"));
                            namespace.addAll(base.getNamespace(rc));
                            return namespace;
                        });
    }

    private RemoteFilesystem remoteForRoute(String routeSegment, String agentId) {
        return remoteForRoute(routeSegment, storeNamespace(agentId, false));
    }

    private RemoteFilesystem remoteForRoute(String routeSegment, NamespaceFactory base) {
        NamespaceFactory extended =
                rc -> {
                    List<String> ns = new ArrayList<>(base.getNamespace(rc));
                    ns.add(routeSegment);
                    return ns;
                };
        return new RemoteFilesystem(store, extended).withIndex(workspaceIndex);
    }

    private static String routeSegmentFromPrefix(String normalizedPrefix) {
        String segment = normalizedPrefix;
        while (segment.endsWith("/")) {
            segment = segment.substring(0, segment.length() - 1);
        }
        return segment.isEmpty() ? "extra" : segment;
    }

    private NamespaceFactory storeNamespace(String agentId, boolean sessionScopedAnonymous) {
        return rc -> {
            String uid = rc != null ? rc.getUserId() : null;
            String sid = rc != null ? rc.getSessionId() : null;
            boolean anonymous = uid == null || uid.isBlank();
            IsolationScope effectiveScope =
                    sessionScopedAnonymous && anonymous && isolationScope == IsolationScope.USER
                            ? IsolationScope.SESSION
                            : isolationScope;

            return switch (effectiveScope) {
                case SESSION -> {
                    String effectiveSid = (sid != null && !sid.isBlank()) ? sid : "default";
                    yield List.of("agents", agentId, "sessions", effectiveSid);
                }
                case USER -> {
                    String effectiveUid = anonymous ? anonymousUserId : uid;
                    yield List.of("agents", agentId, "users", effectiveUid);
                }
                case AGENT -> List.of("agents", agentId, "shared");
                case GLOBAL -> List.of("global");
            };
        };
    }

    private static String normalizePrefix(String prefix) {
        String normalized = prefix.replace('\\', '/').strip();
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }
}
