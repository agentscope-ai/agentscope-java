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
import io.agentscope.harness.agent.workspace.WorkspaceIndex;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    private static final Logger log = LoggerFactory.getLogger(RemoteFilesystemSpec.class);
    private static final AtomicBoolean UNRESTRICTED_DEFAULT_WARNED = new AtomicBoolean(false);

    private BaseStore store;
    private boolean autoInjectedStore;
    private final Set<String> extraSharedPrefixes = new LinkedHashSet<>();
    private String anonymousUserId = "_default";
    private IsolationScope isolationScope = IsolationScope.USER;
    private boolean sharedLocalWorkspace = false;
    private LocalFsMode localMode = LocalFsMode.UNRESTRICTED;
    private boolean localModeConfigured = false;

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
     * Sets the path-resolution mode for the default local backend.
     *
     * <p>Defaults to {@link LocalFsMode#UNRESTRICTED} for backward compatibility, mirroring the
     * legacy {@code virtualMode=false} constructor. Use {@link LocalFsMode#ROOTED} to reject
     * absolute host paths and traversal; under {@code ROOTED} the per-caller namespace boundary is
     * also enforced, so paths inside the workspace cannot address a sibling namespace. The default
     * will change to {@code ROOTED} in the next major release.
     *
     * @param mode path-resolution mode
     * @return this spec
     */
    public RemoteFilesystemSpec localMode(LocalFsMode mode) {
        if (mode == null) {
            throw new IllegalArgumentException("mode must not be null");
        }
        this.localMode = mode;
        this.localModeConfigured = true;
        return this;
    }

    public LocalFsMode getLocalMode() {
        return localMode;
    }

    /**
     * Builds the composite filesystem described by this spec.
     *
     * <ul>
     *   <li>default backend: {@link LocalFilesystem} (no shell), using {@link #localMode} (default
     *       {@link LocalFsMode#UNRESTRICTED}); {@link LocalFsMode#ROOTED} also enables the
     *       per-caller namespace boundary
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
        // sharedLocalWorkspace: same construction as the workspace-template layer below — shared
        // root, no namespace prefix, traversal blocked (#3245).
        AbstractFilesystem local =
                sharedLocalWorkspace
                        ? new LocalFilesystem(workspace, LocalFsMode.SANDBOXED, null, 10, null)
                        : createLocalBackend(workspace, localNamespaceFactory);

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

    private LocalFilesystem createLocalBackend(
            Path workspace, NamespaceFactory localNamespaceFactory) {
        if (!localModeConfigured
                && localMode == LocalFsMode.UNRESTRICTED
                && UNRESTRICTED_DEFAULT_WARNED.compareAndSet(false, true)) {
            log.warn(
                    "RemoteFilesystemSpec local backend uses LocalFsMode.UNRESTRICTED by default:"
                            + " absolute paths supplied to file tools can reach the host"
                            + " filesystem. Set localMode(LocalFsMode.ROOTED) to confine paths to"
                            + " the caller's namespace. This default will change to ROOTED in the"
                            + " next major release.");
        }
        LocalFilesystem fs =
                new LocalFilesystem(workspace, localMode, null, 10, localNamespaceFactory);
        if (localMode == LocalFsMode.ROOTED) {
            fs.namespaceBoundary(true);
        }
        return fs;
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
        return new RemoteFilesystem(store, extended);
    }

    private static String routeSegmentFromPrefix(String normalizedPrefix) {
        String segment = normalizedPrefix;
        while (segment.endsWith("/")) {
            segment = segment.substring(0, segment.length() - 1);
        }
        return segment.isEmpty() ? "extra" : segment;
    }

    private NamespaceFactory storeNamespace(String agentId, boolean sessionScopedAnonymous) {
        IsolationScope scope = isolationScope;
        String anonymous = anonymousUserId;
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

    private static String normalizePrefix(String prefix) {
        String normalized = prefix.replace('\\', '/').strip();
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }
}
