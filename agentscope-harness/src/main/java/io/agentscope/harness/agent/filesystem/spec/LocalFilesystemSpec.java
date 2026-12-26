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
import io.agentscope.harness.agent.filesystem.ProjectAwareOverlay;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.filesystem.sandbox.AbstractSandboxFilesystem;
import io.agentscope.harness.agent.workspace.LocalFsMode;
import io.agentscope.harness.agent.workspace.PathPolicy;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Specification for the local filesystem mode (with shell execution).
 *
 * <p>This spec produces a {@link LocalFilesystemWithShell} whose root is the agent workspace and
 * whose shell runs directly on the host as {@code sh -c <command>}. Long-term memory
 * ({@code MEMORY.md}, {@code memory/}) and session logs live on the same local disk.
 *
 * <p>Suitable for single-process deployments (personal assistants, CLI tools, local dev loops)
 * where distributed sharing is not required and the agent is trusted to run host shell commands.
 *
 * <p>For distributed deployments where long-term memory must be shared across replicas, prefer
 * {@link RemoteFilesystemSpec} (no shell) or a sandbox filesystem spec (shell via sandbox).
 */
public class LocalFilesystemSpec {

    private int executeTimeoutSeconds = LocalFilesystemWithShell.DEFAULT_EXECUTE_TIMEOUT;
    private int maxOutputBytes = 100_000;
    private final Map<String, String> env = new LinkedHashMap<>();
    private boolean inheritEnv = false;

    /**
     * Path-resolution policy for the upper {@link LocalFilesystemWithShell}. Defaults to
     * {@link LocalFsMode#ROOTED}, so absolute paths supplied by the agent are accepted only when
     * they fall under one of the configured roots (project + workspace + additionalRoots).
     */
    private LocalFsMode mode = LocalFsMode.ROOTED;

    private IsolationScope isolationScope;

    /**
     * Override for the workspace layer's namespace boundary; see
     * {@link #namespaceBoundary(Boolean)}. {@code null} applies the default (boundary on when
     * {@code mode == ROOTED}).
     */
    private Boolean namespaceBoundaryOverride;

    /**
     * User project root (lower layer of the resulting {@link OverlayFilesystem}). The agent reads
     * project-authored content (e.g. {@code AGENTS.md}, {@code knowledge/}, {@code skills/}) from
     * this directory and copies-on-write into the agent {@code workspace} when modified. Also
     * the shell {@code pwd} for {@code execute()} so command output matches user expectation.
     *
     * <p>{@code null} until {@link #project(Path)} is called; defaults to
     * {@link System#getProperty(String) System.getProperty("user.dir")} at
     * {@link #toFilesystem} time.
     */
    private Path project;

    /**
     * Extra host directories beyond {@code project} and {@code workspace} that the agent is
     * allowed to touch in {@link LocalFsMode#ROOTED} mode. Mirrors Claude Code CLI's
     * {@code --add-dir} flag.
     */
    private final List<Path> additionalRoots = new ArrayList<>();

    /**
     * When {@code true}, the agent's file-write operations for non-workspace paths (i.e. paths
     * that are not workspace metadata like {@code MEMORY.md}, {@code agents/}, {@code skills/})
     * are routed to the project directory instead of the workspace. Workspace metadata paths
     * continue to be written to the workspace.
     *
     * <p>Defaults to {@code false}, preserving the original overlay behaviour where all writes
     * land in the workspace.
     */
    private boolean projectWritable = false;

    /**
     * When {@code true}, the agent's file operations for non-routed paths resolve against the
     * shared workspace root without the per-user namespace prefix. The host application and the
     * agent then agree on physical locations: files written to the workspace root with plain
     * {@code java.nio} (e.g. {@code uploads/}) are readable by {@code read_file} /
     * {@code list_files}, and agent writes land where the host expects them.
     *
     * <p>Defaults to {@code false}, preserving the namespaced behaviour — the same read/write
     * asymmetry as {@link RemoteFilesystemSpec#sharedLocalWorkspace(boolean)} (#3245).
     *
     * <p><b>Not safe for multi-tenant workspaces:</b> shared mode disables per-user namespace
     * isolation at the workspace root — users/sessions configured on the same workspace
     * directory will read and overwrite each other's files there. Intended for single-tenant
     * host-app integrations.
     */
    private boolean sharedLocalWorkspace = false;

    /** Workspace directories every namespace may read; see {@link #addSharedPrefix(String)}. */
    private final Set<String> sharedPrefixes = new LinkedHashSet<>();

    /**
     * Sets the default command execution timeout in seconds.
     *
     * @param seconds timeout (must be positive)
     * @return this spec
     */
    public LocalFilesystemSpec executeTimeoutSeconds(int seconds) {
        if (seconds <= 0) {
            throw new IllegalArgumentException("timeout must be positive, got " + seconds);
        }
        this.executeTimeoutSeconds = seconds;
        return this;
    }

    /**
     * Sets the maximum number of output bytes captured from any single shell command.
     *
     * @param bytes byte cap (must be positive)
     * @return this spec
     */
    public LocalFilesystemSpec maxOutputBytes(int bytes) {
        if (bytes <= 0) {
            throw new IllegalArgumentException("maxOutputBytes must be positive, got " + bytes);
        }
        this.maxOutputBytes = bytes;
        return this;
    }

    /**
     * Adds an environment variable that will be set for every shell command.
     *
     * @param name variable name
     * @param value variable value
     * @return this spec
     */
    public LocalFilesystemSpec env(String name, String value) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("env name must not be blank");
        }
        this.env.put(name, value);
        return this;
    }

    /**
     * Controls whether the parent process environment is inherited by shell commands. When
     * {@code false} (default), only variables added via {@link #env(String, String)} are visible.
     *
     * @param inherit whether to inherit parent env
     * @return this spec
     */
    public LocalFilesystemSpec inheritEnv(boolean inherit) {
        this.inheritEnv = inherit;
        return this;
    }

    /**
     * Legacy: {@code true} maps to {@link LocalFsMode#SANDBOXED}, {@code false} to
     * {@link LocalFsMode#UNRESTRICTED}. Prefer {@link #mode(LocalFsMode)} so {@link LocalFsMode#ROOTED}
     * is also reachable.
     *
     * @param virtual whether to enable virtual mode
     * @return this spec
     * @deprecated use {@link #mode(LocalFsMode)} for the full three-way selection
     */
    @Deprecated
    public LocalFilesystemSpec virtualMode(boolean virtual) {
        return mode(virtual ? LocalFsMode.SANDBOXED : LocalFsMode.UNRESTRICTED);
    }

    /**
     * Sets the path-resolution policy for the upper {@link LocalFilesystemWithShell}. Defaults
     * to {@link LocalFsMode#ROOTED}.
     *
     * @param mode policy mode
     * @return this spec
     */
    public LocalFilesystemSpec mode(LocalFsMode mode) {
        if (mode == null) {
            throw new IllegalArgumentException("mode must not be null");
        }
        this.mode = mode;
        return this;
    }

    /**
     * Sets the isolation scope controlling how file paths are namespaced per user, session, or
     * agent. Defaults to {@link IsolationScope#USER} (consistent with
     * {@link RemoteFilesystemSpec} and sandbox specs).
     *
     * @param scope isolation scope
     * @return this spec
     */
    public LocalFilesystemSpec isolationScope(IsolationScope scope) {
        this.isolationScope = scope;
        return this;
    }

    /**
     * Overrides whether the workspace layer enforces the namespace boundary in
     * {@link LocalFsMode#ROOTED} mode (absolute paths must resolve inside the caller's own
     * namespace directory under the workspace root). The boundary is on by default there: the
     * namespace prefix only scopes <em>relative</em> keys, so without it any session or user
     * could address another's directory under the shared workspace root by absolute path
     * (#3261).
     *
     * <p>This is a behaviour change for deployments upgrading from versions where absolute
     * paths passed through: absolute keys that legitimately addressed shared content under the
     * workspace root (e.g. {@code <workspace>/skills/...}) now throw a
     * {@link SecurityException}. Shared content stays reachable through workspace-relative
     * paths, which the overlay resolves against the read-only project layer. Pass
     * {@code false} only for single-tenant workspaces whose absolute-path behaviour has been
     * vetted, to keep the pre-boundary behaviour without patching the library; pass
     * {@code true} to force the boundary on in every mode.
     *
     * @param enabled {@code true} to force the boundary on, {@code false} to force it off,
     *     {@code null} to restore the default (on for {@link LocalFsMode#ROOTED})
     * @return this spec
     */
    public LocalFilesystemSpec namespaceBoundary(Boolean enabled) {
        this.namespaceBoundaryOverride = enabled;
        return this;
    }

    /** Returns the configured isolation scope, or {@code null} to use the default. */
    public IsolationScope getIsolationScope() {
        return isolationScope;
    }

    /**
     * Adds an extra host directory the agent is allowed to access by absolute path under
     * {@link LocalFsMode#ROOTED}. {@code null} entries are ignored.
     *
     * @param root extra root to allow
     * @return this spec
     */
    public LocalFilesystemSpec addRoot(Path root) {
        if (root != null) {
            this.additionalRoots.add(root);
        }
        return this;
    }

    /**
     * Enables or disables project-writable mode. When {@code true}, the agent's file-write
     * operations for non-workspace paths are routed to the project directory.
     *
     * @param writable whether non-workspace writes go to the project directory
     * @return this spec
     */
    public LocalFilesystemSpec projectWritable(boolean writable) {
        this.projectWritable = writable;
        return this;
    }

    /** Returns whether project-writable mode is enabled. */
    public boolean isProjectWritable() {
        return projectWritable;
    }

    /**
     * Replaces the list of extra host directories. See {@link #addRoot(Path)}.
     *
     * @param roots extra roots ({@code null} clears)
     * @return this spec
     */
    public LocalFilesystemSpec additionalRoots(Collection<Path> roots) {
        this.additionalRoots.clear();
        if (roots != null) {
            for (Path r : roots) {
                if (r != null) {
                    this.additionalRoots.add(r);
                }
            }
        }
        return this;
    }

    /**
     * Sets the user project root used as the lower layer of the resulting
     * {@link OverlayFilesystem}. Reads of {@code AGENTS.md}, {@code knowledge/}, {@code skills/}
     * etc. fall back to this directory when the agent {@code workspace} does not contain them;
     * shell {@code execute()} runs with {@code pwd} set to this directory.
     *
     * <p>Defaults to {@code System.getProperty("user.dir")} when not set.
     *
     * @param project project root path
     * @return this spec
     */
    public LocalFilesystemSpec project(Path project) {
        this.project = project;
        return this;
    }

    /**
     * Builds the effective filesystem as an {@link OverlayFilesystem} with the agent
     * {@code workspace} as the upper (read-write, shell host) layer and the user
     * {@link #project(Path)} as the read-only lower layer. Writes always land in
     * {@code workspace}; reads check {@code workspace} first then fall back to {@code project},
     * giving copy-on-write semantics for files that originate in the project tree.
     *
     * @param workspace agent workspace root (becomes overlay upper)
     * @param localNamespaceFactory optional namespace factory for per-user/session folder scoping
     * @return an {@link OverlayFilesystem} wired with the options in this spec
     */
    /** Project root explicitly configured, or {@code null} to fall back to {@code ${user.dir}}. */
    public Path getProject() {
        return project;
    }

    /** Currently configured path-resolution policy mode. */
    public LocalFsMode getMode() {
        return mode;
    }

    /**
     * Enables or disables the shared workspace root for non-routed paths; see the field
     * javadoc. When enabled, the per-user namespace prefix is not applied to the upper or
     * project layers.
     *
     * @param shared whether non-routed paths resolve against the shared workspace root
     * @return this spec
     */
    public LocalFilesystemSpec sharedLocalWorkspace(boolean shared) {
        this.sharedLocalWorkspace = shared;
        return this;
    }

    /**
     * Shares one directory of the workspace root with every namespace. Content under
     * {@code <workspace>/<prefix>} becomes readable at {@code <prefix>} for all users/sessions,
     * and changes are copied on write into the caller's own namespace
     * ({@code <workspace>/<namespace>/<prefix>}), so the shared originals stay untouched. A
     * shared directory takes precedence over the {@link #project(Path)} directory of the same
     * name, and its writes stay in the workspace under {@link #projectWritable(boolean)}.
     *
     * <p>A caller whose namespace is the shared directory itself, contains it or lies inside it
     * (for example user {@code docs} with prefix {@code docs/}, ignoring case) is refused with a
     * {@link SecurityException}. A caller without a namespace works on the workspace root, so it
     * writes the shared originals directly.
     *
     * <p>Applies to file tools only; shell commands see the physical directories.
     *
     * @param prefix workspace-relative directory, e.g. {@code "docs/"}
     * @return this spec
     * @throws IllegalArgumentException if the prefix is blank, names the workspace root, contains
     *     {@code ..} or addresses the session journal
     */
    public LocalFilesystemSpec addSharedPrefix(String prefix) {
        AbstractFilesystem.validatePath(prefix);
        List<String> segments = new ArrayList<>();
        for (String segment : prefix.strip().replace('\\', '/').split("/")) {
            if (segment.equalsIgnoreCase(".agentscope-runtime")) {
                throw new IllegalArgumentException(
                        "Session journal is reserved for the runtime: " + prefix);
            }
            if (!segment.isEmpty() && !segment.equals(".")) {
                segments.add(segment);
            }
        }
        if (segments.isEmpty()) {
            throw new IllegalArgumentException(
                    "Shared prefix must name a directory below the workspace root: " + prefix);
        }
        this.sharedPrefixes.add(String.join("/", segments) + "/");
        return this;
    }

    /** Snapshot of configured extra roots. */
    public List<Path> getAdditionalRoots() {
        return List.copyOf(additionalRoots);
    }

    public AbstractFilesystem toFilesystem(Path workspace, NamespaceFactory localNamespaceFactory) {
        Path effectiveProject =
                project != null ? project : Paths.get(System.getProperty("user.dir"));
        // sharedLocalWorkspace: drop the per-user prefix so host-app writes at the workspace
        // root and agent reads/writes agree on physical locations (#3245).
        NamespaceFactory effectiveNamespaceFactory =
                sharedLocalWorkspace ? null : outsideSharedPrefixes(localNamespaceFactory);
        List<Path> policyRoots = new ArrayList<>();
        policyRoots.add(effectiveProject);
        policyRoots.add(workspace);
        policyRoots.addAll(additionalRoots);
        PathPolicy pathPolicy = PathPolicy.of(policyRoots);
        LocalFilesystemWithShell upper =
                new LocalFilesystemWithShell(
                        workspace,
                        mode,
                        pathPolicy,
                        executeTimeoutSeconds,
                        maxOutputBytes,
                        env.isEmpty() ? null : Map.copyOf(env),
                        inheritEnv,
                        effectiveNamespaceFactory,
                        effectiveProject);
        boolean boundaryEnabled =
                namespaceBoundaryOverride != null
                        ? namespaceBoundaryOverride
                        : mode == LocalFsMode.ROOTED;
        if (boundaryEnabled) {
            // The namespace prefix only scopes relative keys; without the boundary, an absolute
            // path would let one session/user address another session's directory under the
            // shared workspace root (#3261). SANDBOXED re-roots absolute paths under the
            // workspace already, and UNRESTRICTED is documented to pass absolute paths through;
            // namespaceBoundary(Boolean) overrides the default either way.
            upper.namespaceBoundary(true);
        }
        LocalFilesystem lower = new LocalFilesystem(effectiveProject, true, 10, null);
        Path projectRoot = effectiveProject.toAbsolutePath().normalize();
        Path projectReal = realOrSelf(projectRoot);
        Path workspaceReal = realOrSelf(workspace);
        Path hiddenRoot = null;
        // A workspace nested in the project must stay invisible to the namespaced lower layer.
        if (effectiveNamespaceFactory != null
                && !workspaceReal.equals(projectReal)
                && workspaceReal.startsWith(projectReal)) {
            // Registered in the project's spelling, because that is what the walk uses.
            hiddenRoot = projectRoot.resolve(projectReal.relativize(workspaceReal));
            lower = lower.excludeSubtree(hiddenRoot);
            // The workspace layer owns the subtree, so it cannot hide it; it refuses to walk
            // into it from a project-side ancestor instead.
            upper.refuseTraversal(hiddenRoot);
        }
        AbstractFilesystem readOnlyLayer =
                sharedPrefixes.isEmpty()
                        ? lower
                        : withSharedPrefixes(workspace, lower, projectRoot, hiddenRoot);
        if (projectWritable) {
            LocalFilesystem projectFs =
                    new LocalFilesystem(
                            effectiveProject, mode, pathPolicy, 10, effectiveNamespaceFactory);
            if (hiddenRoot != null) {
                // Absolute paths skip the namespace prefix, so they would route here.
                projectFs = projectFs.excludeSubtree(hiddenRoot);
            }
            return new ProjectAwareOverlay(
                    (AbstractSandboxFilesystem) upper,
                    readOnlyLayer,
                    projectFs,
                    workspace,
                    effectiveNamespaceFactory,
                    sharedPrefixes);
        }
        return OverlayFilesystem.of(upper, readOnlyLayer);
    }

    /**
     * Mounts each shared directory over the project layer. Every mount is rooted at its own
     * directory, so no path or search can reach the namespaces next to it.
     */
    private AbstractFilesystem withSharedPrefixes(
            Path workspace, LocalFilesystem projectLayer, Path projectRoot, Path hiddenRoot) {
        Map<String, AbstractFilesystem> routes = new LinkedHashMap<>();
        for (String prefix : sharedPrefixes) {
            LocalFilesystem shared = new LocalFilesystem(workspace.resolve(prefix), true, 10, null);
            LocalFilesystem fallback =
                    new LocalFilesystem(projectRoot.resolve(prefix), true, 10, null)
                            .excludeSubtree(hiddenRoot);
            routes.put(prefix, new OverlayFilesystem(shared, fallback));
        }
        return new CompositeFilesystem(projectLayer, routes);
    }

    /**
     * Refuses a namespace that overlaps a shared directory: its private files would be readable by
     * every other caller, and its writes would change the shared originals.
     */
    private NamespaceFactory outsideSharedPrefixes(NamespaceFactory delegate) {
        if (delegate == null || sharedPrefixes.isEmpty()) {
            return delegate;
        }
        Set<String> prefixes = Set.copyOf(sharedPrefixes);
        return rc -> {
            List<String> namespace = delegate.getNamespace(rc);
            if (namespace == null || namespace.isEmpty()) {
                return namespace;
            }
            // Ignores case because the host filesystem may.
            Path own = Path.of(String.join("/", namespace).toLowerCase(Locale.ROOT)).normalize();
            for (String prefix : prefixes) {
                Path shared = Path.of(prefix.toLowerCase(Locale.ROOT));
                if (own.startsWith(shared) || shared.startsWith(own)) {
                    throw new SecurityException(
                            "Namespace '"
                                    + String.join("/", namespace)
                                    + "' overlaps the shared workspace directory '"
                                    + prefix
                                    + "'");
                }
            }
            return namespace;
        };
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
}
