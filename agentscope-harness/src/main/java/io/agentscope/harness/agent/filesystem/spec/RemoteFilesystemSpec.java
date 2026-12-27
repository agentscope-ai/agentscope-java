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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.OverlayFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.workspace.WorkspaceIndex;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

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
    private boolean sharedLocalWorkspace = false;
    private boolean remoteOnly;
    private boolean keepGlobalJournal;

    private static final String DEFAULT_REMOTE_SEGMENT = "__workspace_files_v1__";
    private static final String ROOT_SEGMENT = "root";
    private static final String SESSION_SEGMENT = "sessions";
    private static final List<String> ROOT_FILES = List.of("AGENTS.md", "MEMORY.md", "tools.json");
    private static final List<String> SHARED_DIRS =
            List.of("memory", "skills", "subagents", "knowledge", "plans");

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

    /** Snapshots configuration for a built agent's child factories, sharing the same store. */
    public RemoteFilesystemSpec snapshot() {
        RemoteFilesystemSpec snapshot = new RemoteFilesystemSpec();
        snapshot.store = store;
        snapshot.extraSharedPrefixes.addAll(extraSharedPrefixes);
        snapshot.anonymousUserId = anonymousUserId;
        snapshot.isolationScope = isolationScope;
        snapshot.sharedLocalWorkspace = sharedLocalWorkspace;
        snapshot.remoteOnly = remoteOnly;
        snapshot.keepGlobalJournal = keepGlobalJournal;
        return snapshot;
    }

    /** Gives an isolated child of a global workspace its own files without relocating its journal. */
    public RemoteFilesystemSpec forIsolatedRemoteChild() {
        if (!remoteOnly || isolationScope != IsolationScope.GLOBAL) {
            return this;
        }
        RemoteFilesystemSpec child = snapshot().isolationScope(IsolationScope.AGENT);
        child.keepGlobalJournal = true;
        return child;
    }

    /**
     * Returns whether the store has been set (either via constructor or injection).
     */
    public boolean hasStore() {
        return store != null;
    }

    /**
     * Serves every workspace path from the remote store, without local files or template fallback.
     * USER requires a runtime user ID; SESSION additionally requires a session ID and scopes it
     * within the user. AGENT and GLOBAL share files, but scope task records by agent and user.
     */
    public RemoteFilesystemSpec remoteOnly() {
        this.remoteOnly = true;
        return this;
    }

    public boolean isRemoteOnly() {
        return remoteOnly;
    }

    /** Whether this configuration needs a caller identity for its file routes. */
    public boolean requiresRuntimeIdentity() {
        return remoteOnly
                && (isolationScope == IsolationScope.USER
                        || isolationScope == IsolationScope.SESSION);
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
     * Prefixes without a trailing slash retain their existing file and child-path matching.
     * Adding an existing built-in route does not replace its namespace.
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
     * Retained for compatibility with callers that previously supplied a workspace index.
     *
     * @param index ignored workspace index; may be {@code null}
     * @return this instance
     * @deprecated Remove this call. Remote listings come from the store, and the supplied index
     *     is neither retained nor closed.
     */
    @Deprecated
    public RemoteFilesystemSpec workspaceIndex(WorkspaceIndex index) {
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
        if (remoteOnly) {
            validateRemoteWorkspace(workspace);
            return remoteFilesystem(
                    effectiveAgentId, storeNamespace(effectiveAgentId), runtimeIdentityPredicate());
        }
        // sharedLocalWorkspace: same construction as the workspace-template layer below — shared
        // root, no namespace prefix, traversal blocked (#3245).
        AbstractFilesystem local =
                sharedLocalWorkspace
                        ? new LocalFilesystem(workspace, true, 10, null)
                        : new LocalFilesystem(workspace, false, 10, localNamespaceFactory);

        // Read-only workspace-root template view for the exact-file overlays below. The lower
        // technically exposes the entire workspace, but CompositeFilesystem does not recurse into
        // exact-file routes (it does single-key exists/read), so the over-exposure is unreachable.
        LocalFilesystem workspaceTemplate = new LocalFilesystem(workspace, true, 10, null);

        Map<String, AbstractFilesystem> routes = new LinkedHashMap<>();
        Map<String, String> builtIns = builtInRoutes(effectiveAgentId);
        builtIns.forEach(
                (prefix, segment) ->
                        routes.put(
                                prefix,
                                ROOT_SEGMENT.equals(segment)
                                        ? exactFileOverlay(effectiveAgentId, workspaceTemplate)
                                        : overlayRoute(
                                                workspace.resolve(prefix),
                                                segment,
                                                effectiveAgentId)));
        AbstractFilesystem sessions = routes.get(agentRoute(effectiveAgentId, SESSION_SEGMENT));
        for (String extra : extraSharedPrefixes) {
            if (isBuiltInRoute(extra, builtIns)) {
                continue;
            }
            String segment = routeSegmentFromPrefix(extra);
            routes.put(extra, overlayRoute(workspace.resolve(segment), segment, effectiveAgentId));
        }
        return new CompositeFilesystem(local, routes, sessions, extraPrefixRoutes());
    }

    /**
     * Builds a remote-only child workspace sharing the parent's file namespace. The child's
     * task and journal routes continue to use its own agent and runtime session identity.
     */
    public AbstractFilesystem toSharedRemoteFilesystem(
            String childAgentId, String parentAgentId, RuntimeContext parentContext) {
        validateRemoteWorkspace(null);
        Predicate<RuntimeContext> admission = runtimeIdentityPredicate();
        NamespaceFactory parentNamespace = storeNamespace(parentAgentId);
        if (!requiresRuntimeIdentity()) {
            return remoteFilesystem(childAgentId, parentNamespace, admission);
        }
        if (!admission.test(parentContext)) {
            throw new IllegalArgumentException(
                    "Shared remote workspace requires a valid parent identity");
        }
        List<String> fileNamespace = parentNamespace.getNamespace(parentContext);
        String owner = parentContext.getUserId();
        return remoteFilesystem(
                childAgentId,
                rc -> fileNamespace,
                rc -> admission.test(rc) && owner.equals(rc.getUserId()));
    }

    private void validateRemoteWorkspace(Path workspace) {
        if (!remoteOnly || workspace != null || sharedLocalWorkspace) {
            throw new IllegalStateException(
                    "A remote-only filesystem cannot be configured with a local workspace");
        }
        if (store == null
                || !store.supportsAtomicJournalStorage()
                || !store.supportsNativeKeyListing()) {
            throw new IllegalStateException(
                    "A remote-only filesystem requires atomic writes and native key listing");
        }
    }

    private AbstractFilesystem remoteFilesystem(
            String agentId,
            NamespaceFactory filesNamespace,
            Predicate<RuntimeContext> filesAdmission) {
        Map<String, AbstractFilesystem> routes = new LinkedHashMap<>();
        Map<String, String> builtIns = builtInRoutes(agentId);
        RemoteFilesystem root = remoteForRoute(ROOT_SEGMENT, filesNamespace, filesAdmission);
        RemoteFilesystem sessions =
                keepGlobalJournal
                        ? remoteForRoute(SESSION_SEGMENT, rc -> List.of("global"), rc -> true)
                        : remoteForRoute(SESSION_SEGMENT, agentId);
        RemoteFilesystem tasks = remoteOnlyTaskRoute(agentId);
        builtIns.forEach(
                (prefix, segment) ->
                        routes.put(
                                prefix,
                                switch (segment) {
                                    case ROOT_SEGMENT -> root;
                                    case SESSION_SEGMENT -> sessions;
                                    case "tasks" -> tasks;
                                    default ->
                                            remoteForRoute(segment, filesNamespace, filesAdmission);
                                }));
        Set<String> segments = new LinkedHashSet<>(builtIns.values());
        segments.addAll(ROOT_FILES);
        segments.add(DEFAULT_REMOTE_SEGMENT);
        for (String extra : extraSharedPrefixes) {
            String segment = routeSegmentFromPrefix(extra);
            if (isBuiltInRoute(extra, builtIns)) {
                continue;
            }
            // Avoid exposing another route's namespace under a second path.
            if (!segments.add(segment)) {
                throw new IllegalStateException("Reserved remote workspace route: " + extra);
            }
            routes.put(extra, remoteForRoute(segment, filesNamespace, filesAdmission));
        }
        return new CompositeFilesystem(
                remoteForRoute(DEFAULT_REMOTE_SEGMENT, filesNamespace, filesAdmission),
                routes,
                sessions,
                extraPrefixRoutes());
    }

    private RemoteFilesystem remoteOnlyTaskRoute(String agentId) {
        if (isolationScope == IsolationScope.USER || isolationScope == IsolationScope.SESSION) {
            return remoteForRoute("tasks", agentId);
        }
        // The composite strips the agent prefix before looking up a task file.
        List<String> scope =
                isolationScope == IsolationScope.GLOBAL
                        ? List.of("global", "agents", agentId)
                        : List.of("agents", agentId, "shared");
        return remoteForRoute(
                "tasks",
                rc -> {
                    String userId = rc == null ? null : rc.getUserId();
                    List<String> namespace = new ArrayList<>(scope);
                    if (userId == null || userId.isBlank()) {
                        namespace.add("anonymous");
                    } else {
                        namespace.add("users");
                        namespace.add(userId);
                    }
                    return namespace;
                },
                rc -> true);
    }

    private Set<String> extraPrefixRoutes() {
        Set<String> prefixes = new LinkedHashSet<>(extraSharedPrefixes);
        prefixes.removeAll(ROOT_FILES);
        return prefixes;
    }

    private static boolean isBuiltInRoute(String prefix, Map<String, String> builtIns) {
        String path = routeSegmentFromPrefix(prefix);
        return builtIns.containsKey(path) || builtIns.containsKey(path + "/");
    }

    private static Map<String, String> builtInRoutes(String agentId) {
        Map<String, String> routes = new LinkedHashMap<>();
        ROOT_FILES.forEach(file -> routes.put(file, ROOT_SEGMENT));
        SHARED_DIRS.forEach(dir -> routes.put(dir + "/", dir));
        routes.put(agentRoute(agentId, SESSION_SEGMENT), SESSION_SEGMENT);
        routes.put(agentRoute(agentId, "tasks"), "tasks");
        return routes;
    }

    private static String agentRoute(String agentId, String segment) {
        return "agents/" + agentId + "/" + segment + "/";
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
    private OverlayFilesystem exactFileOverlay(String agentId, LocalFilesystem workspaceTemplate) {
        RemoteFilesystem upper = remoteForRoute(ROOT_SEGMENT, agentId);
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
                SESSION_SEGMENT,
                parentAgentId == null
                        ? base
                        : rc -> {
                            List<String> namespace =
                                    new ArrayList<>(List.of("agents", parentAgentId, "subagents"));
                            namespace.addAll(base.getNamespace(rc));
                            return namespace;
                        },
                rc -> true);
    }

    private RemoteFilesystem remoteForRoute(String routeSegment, String agentId) {
        return remoteForRoute(routeSegment, storeNamespace(agentId), runtimeIdentityPredicate());
    }

    private RemoteFilesystem remoteForRoute(
            String routeSegment, NamespaceFactory base, Predicate<RuntimeContext> admission) {
        NamespaceFactory extended =
                rc -> {
                    List<String> ns = new ArrayList<>(base.getNamespace(rc));
                    ns.add(routeSegment);
                    return ns;
                };
        return new RemoteFilesystem(store, extended, admission, remoteOnly);
    }

    private static String routeSegmentFromPrefix(String normalizedPrefix) {
        String segment = normalizedPrefix;
        while (segment.endsWith("/")) {
            segment = segment.substring(0, segment.length() - 1);
        }
        return segment.isEmpty() ? "extra" : segment;
    }

    private NamespaceFactory storeNamespace(String agentId) {
        return storeNamespace(agentId, false);
    }

    private NamespaceFactory storeNamespace(String agentId, boolean sessionScopedAnonymous) {
        IsolationScope scope = isolationScope;
        boolean byUserSession = remoteOnly && scope == IsolationScope.SESSION;
        String anonymous = anonymousUserId;
        Predicate<RuntimeContext> admission = runtimeIdentityPredicate();
        return rc -> {
            String uid = rc != null ? rc.getUserId() : null;
            String sid = rc != null ? rc.getSessionId() : null;
            boolean anonymousUser = uid == null || uid.isBlank();
            IsolationScope effectiveScope =
                    sessionScopedAnonymous && anonymousUser && scope == IsolationScope.USER
                            ? IsolationScope.SESSION
                            : scope;

            return switch (effectiveScope) {
                case SESSION -> {
                    String effectiveSid = (sid != null && !sid.isBlank()) ? sid : "default";
                    if (byUserSession && admission.test(rc)) {
                        yield List.of("agents", agentId, "users", uid, "sessions", effectiveSid);
                    }
                    yield List.of("agents", agentId, "sessions", effectiveSid);
                }
                case USER -> {
                    String effectiveUid = anonymousUser ? anonymous : uid;
                    yield List.of("agents", agentId, "users", effectiveUid);
                }
                case AGENT -> List.of("agents", agentId, "shared");
                case GLOBAL -> List.of("global");
            };
        };
    }

    /** Captures the identity requirements for a built filesystem or Harness. */
    public Predicate<RuntimeContext> runtimeIdentityPredicate() {
        if (!requiresRuntimeIdentity()) {
            return context -> true;
        }
        String anonymous = anonymousUserId;
        boolean needsSession = isolationScope == IsolationScope.SESSION;
        return context ->
                context != null
                        && context.getUserId() != null
                        && !context.getUserId().isBlank()
                        && !context.getUserId().equals(anonymous)
                        && (!needsSession
                                || (context.getSessionId() != null
                                        && !context.getSessionId().isBlank()));
    }

    private static String normalizePrefix(String prefix) {
        String normalized = prefix.replace('\\', '/').strip();
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }
}
