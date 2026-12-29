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
package io.agentscope.harness.agent.filesystem;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.internal.ListingCompatibility;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.ListingResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.sandbox.AbstractSandboxFilesystem;
import java.nio.file.FileSystems;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Routes file operations to different {@link AbstractFilesystem} stores by path prefix.
 *
 * <p>Paths are matched against route prefixes (longest first). Unmatched paths fall through to the
 * default store.
 *
 * <p>Composite deliberately implements only {@link AbstractFilesystem} — it is the unified,
 * non-sandbox view that blends a local workspace with remote-store-backed paths. Shell execution
 * is intentionally not supported in this mode: routing shell commands across stores is
 * ambiguous, and the primary use case (distributed memory with per-user/session isolation) does
 * not need it. If you need shell execution, use a sandbox-backed filesystem
 * ({@link AbstractSandboxFilesystem}) or {@link LocalFilesystemWithShell} directly instead.
 *
 * <p>Example:
 *
 * <pre>{@code
 * CompositeFilesystem fs = new CompositeFilesystem(
 *     localFs,
 *     Map.of("/memories/", storeFs, "/cache/", inMemoryFs)
 * );
 * fs.read(RuntimeContext.empty(), "/memories/notes.md", 0, 100);  // → storeFs.read(...)
 * fs.read(RuntimeContext.empty(), "/src/Main.java", 0, 100);      // → localFs.read(...)
 * }</pre>
 */
public class CompositeFilesystem implements AbstractFilesystem, WorkspaceGlob.View {

    @Override
    public boolean testGlobOrigin(
            RuntimeContext rc, String path, Predicate<AbstractFilesystem> test) {
        var route = routeForPath(path);
        return WorkspaceGlob.testOrigin(route.backend(), rc, route.backendPath(), test);
    }

    @Override
    public WorkspaceGlob.Origins globOrigins(RuntimeContext rc, String scope) {
        if (getClass() != CompositeFilesystem.class) {
            return WorkspaceGlob.View.super.globOrigins(rc, scope);
        }
        var selected = routeForPath(scope);
        Map<String, WorkspaceGlob.Origins> origins = new HashMap<>();
        return (path, test) -> {
            var route = routeForPath(path);
            if (route.routePrefix() != null && !route.matchesChildren()) {
                // An exact mount has one candidate. Check it directly without listing its store.
                return WorkspaceGlob.testOrigin(route.backend(), rc, route.backendPath(), test);
            }
            var lookup =
                    origins.computeIfAbsent(
                            route.routePrefix(),
                            prefix -> {
                                String directory =
                                        Objects.equals(prefix, selected.routePrefix())
                                                ? selected.backendPath()
                                                : "/";
                                return WorkspaceGlob.origins(route.backend(), rc, directory);
                            });
            return lookup.test(route.backendPath(), test);
        };
    }

    @Override
    public boolean requiresLegacyFilesystemReplay() {
        return defaultBackend.requiresLegacyFilesystemReplay()
                || sortedRoutes.stream()
                        .anyMatch(route -> route.backend().requiresLegacyFilesystemReplay());
    }

    @Override
    public <T> T readSnapshot(Supplier<T> read) {
        var backends =
                Collections.newSetFromMap(new IdentityHashMap<AbstractFilesystem, Boolean>());
        var chain = read;
        for (var route : sortedRoutes) {
            var backend = route.backend();
            if (backend != defaultBackend && backends.add(backend)) {
                var next = chain;
                chain = () -> backend.readSnapshot(next);
            }
        }
        return defaultBackend.readSnapshot(chain);
    }

    @Override
    public io.agentscope.core.journal.AtomicJournalStorage journalStorage(RuntimeContext rc) {
        return journalBackend.journalStorage(rc);
    }

    private final AbstractFilesystem defaultBackend;
    private final AbstractFilesystem journalBackend;
    private final List<RouteEntry> sortedRoutes;

    /**
     * Creates a composite filesystem with a default backend and prefix-based routes.
     *
     * @param defaultBackend backend for paths that don't match any route
     * @param routes map of paths to stores; routes ending in {@code "/"} match directories
     *     and their descendants, and other routes match one file
     */
    public CompositeFilesystem(
            AbstractFilesystem defaultBackend, Map<String, AbstractFilesystem> routes) {
        this(defaultBackend, routes, null);
    }

    /**
     * Creates a composite filesystem with an explicit backend for native thread journals.
     * File operations continue to use the prefix routes independently of this backend.
     *
     * @param defaultBackend backend for paths that do not match a route
     * @param routes path prefixes and their backends
     * @param journalBackend backend for journal storage, or {@code null} to preserve the
     *     legacy selection using the {@code agents/} route and default backend
     */
    public CompositeFilesystem(
            AbstractFilesystem defaultBackend,
            Map<String, AbstractFilesystem> routes,
            AbstractFilesystem journalBackend) {
        this(defaultBackend, routes, journalBackend, Set.of());
    }

    /**
     * Creates a composite filesystem with explicit prefix routes that may omit a trailing slash.
     *
     * <p>This preserves existing prefix-based APIs whose routes match both the named file and
     * its children. Other routes without a trailing slash match one file.
     *
     * @param defaultBackend backend for paths that do not match a route
     * @param routes paths and their backends
     * @param journalBackend explicit journal backend, or {@code null} for legacy selection
     * @param prefixRoutes keys from {@code routes} that also match child paths
     */
    public CompositeFilesystem(
            AbstractFilesystem defaultBackend,
            Map<String, AbstractFilesystem> routes,
            AbstractFilesystem journalBackend,
            Set<String> prefixRoutes) {
        if (defaultBackend == null) {
            throw new IllegalArgumentException("defaultBackend must not be null");
        }
        this.defaultBackend = defaultBackend;

        List<RouteEntry> entries = new ArrayList<>();
        if (routes != null) {
            for (Map.Entry<String, AbstractFilesystem> e : routes.entrySet()) {
                entries.add(
                        new RouteEntry(
                                e.getKey(),
                                e.getValue(),
                                e.getKey().endsWith("/")
                                        || (prefixRoutes != null
                                                && prefixRoutes.contains(e.getKey()))));
            }
        }
        entries.sort(Comparator.comparingInt((RouteEntry e) -> e.prefix().length()).reversed());
        this.sortedRoutes = List.copyOf(entries);
        this.journalBackend =
                journalBackend != null ? journalBackend : routeForPath("agents/").backend();
    }

    // ==================== Routing ====================

    private record RouteEntry(String prefix, AbstractFilesystem backend, boolean matchesChildren) {}

    private record RouteResult(
            AbstractFilesystem backend,
            String backendPath,
            String routePrefix,
            boolean matchesChildren) {}

    /**
     * Returns the backend filesystem that would serve {@code path}: the longest matching prefix
     * route, or the default backend when no route matches.
     */
    public AbstractFilesystem filesystemFor(String path) {
        return routeForPath(path).backend();
    }

    private RouteResult routeForPath(String path) {
        // Canonicalize both sides by stripping any leading slash before matching so callers can
        // pass either "/skills/foo" (the {@link AbstractFilesystem} contract) or "skills/foo"
        // (the convention used by {@code WorkspaceManager.writeUtf8WorkspaceRelative}) and route
        // to the same store. The original {@code entry.prefix()} is preserved in the
        // {@link RouteResult} so path remapping output stays in the prefix's stored form.
        String matchPath = stripLeadingSlash(path);
        for (RouteEntry entry : sortedRoutes) {
            String canonicalPrefix = stripLeadingSlash(entry.prefix());
            boolean directory = canonicalPrefix.endsWith("/");
            String prefixNoSlash =
                    directory
                            ? canonicalPrefix.substring(0, canonicalPrefix.length() - 1)
                            : canonicalPrefix;
            if (matchPath.equals(prefixNoSlash)) {
                if (directory) {
                    return new RouteResult(entry.backend(), "/", entry.prefix(), true);
                }
                String backendPath = path.startsWith("/") ? path : "/" + path;
                return new RouteResult(entry.backend(), backendPath, entry.prefix(), false);
            }
            if (!entry.matchesChildren() && !requiresLegacyFilesystemReplay()) {
                continue;
            }
            String normalizedPrefix = directory ? canonicalPrefix : canonicalPrefix + "/";
            if (matchPath.startsWith(normalizedPrefix)) {
                String suffix = matchPath.substring(normalizedPrefix.length());
                String backendPath = suffix.isEmpty() ? "/" : "/" + suffix;
                return new RouteResult(
                        entry.backend(), backendPath, entry.prefix(), enumeratesChildren(entry));
            }
        }
        return new RouteResult(defaultBackend, path, null, false);
    }

    private static String stripLeadingSlash(String s) {
        if (s == null || s.isEmpty()) {
            return s == null ? "" : s;
        }
        int i = 0;
        while (i < s.length() && s.charAt(i) == '/') {
            i++;
        }
        return s.substring(i);
    }

    // ==================== Path remapping helpers ====================

    private static String prependRoute(
            String routePrefix, String backendPath, boolean matchesChildren) {
        // Exact-file route: the backend holds one logical key, so the externally visible path
        // is the route prefix itself — appending the backend's "/<file>" would yield
        // "AGENTS.md/AGENTS.md".
        if (!matchesChildren) {
            return routePrefix;
        }
        String base =
                routePrefix.endsWith("/")
                        ? routePrefix.substring(0, routePrefix.length() - 1)
                        : routePrefix;
        // A store that strips leading slashes reports "notes/a.md"; keep the separator.
        return base + (backendPath.startsWith("/") ? backendPath : "/" + backendPath);
    }

    private static FileInfo remapFileInfo(
            FileInfo fi, String routePrefix, boolean matchesChildren) {
        return new FileInfo(
                prependRoute(routePrefix, fi.path(), matchesChildren),
                fi.isDirectory(),
                fi.size(),
                fi.modifiedAt());
    }

    private static GrepMatch remapGrepMatch(
            GrepMatch m, String routePrefix, boolean matchesChildren) {
        return new GrepMatch(
                prependRoute(routePrefix, m.path(), matchesChildren), m.line(), m.text());
    }

    private static String stripRouteFromPattern(String pattern, String routePrefix) {
        String barePattern = pattern.startsWith("/") ? pattern.substring(1) : pattern;
        String barePrefix = routePrefix.replaceAll("^/|/$", "") + "/";
        if (barePattern.startsWith(barePrefix)) {
            return barePattern.substring(barePrefix.length());
        }
        return pattern;
    }

    private static String relativeMountPattern(String pattern) {
        return WorkspaceGlob.replayMatching()
                ? stripLeadingSlash(pattern)
                : WorkspaceGlob.relativePattern(pattern);
    }

    private static String globPatternForMount(String pattern) {
        String relativePattern = relativeMountPattern(pattern);
        if (relativePattern.startsWith("**/")) {
            relativePattern = relativePattern.substring(3);
        }
        int slash = relativePattern.lastIndexOf('/');
        String name = relativePattern.substring(slash + 1);
        // A backend may only match basenames. Retain that prefilter when it cannot exclude
        // a workspace match; the composite checks the full path after reattaching the mount.
        if (name.isEmpty()
                || name.contains("**")
                || relativePattern.chars().anyMatch(c -> "[{\\".indexOf(c) >= 0)
                || (slash >= 0 && "\\".equals(FileSystems.getDefault().getSeparator()))) {
            return "**/*";
        }
        return slash < 0 ? pattern : name;
    }

    private String exactRoutePath(RouteEntry entry) {
        return "/"
                + (requiresLegacyFilesystemReplay()
                        ? entry.prefix()
                        : stripLeadingSlash(entry.prefix()));
    }

    private boolean enumeratesChildren(RouteEntry entry) {
        // Legacy receipts used the trailing slash, not prefixRoutes, to select enumeration calls.
        return entry.prefix().endsWith("/")
                || (!requiresLegacyFilesystemReplay() && entry.matchesChildren());
    }

    private boolean isVisibleFrom(String path, String routePrefix) {
        return requiresLegacyFilesystemReplay()
                || Objects.equals(routeForPath(path).routePrefix(), routePrefix);
    }

    private static boolean isRootScope(String path) {
        return path == null || "/".equals(path) || ".".equals(path);
    }

    private static String scopeDirectory(String path) {
        if (isRootScope(path)) {
            return "";
        }
        String scope = stripLeadingSlash(path);
        return scope.endsWith("/") ? scope : scope + "/";
    }

    private static String comparableMutationPath(String path, boolean literalKeys) {
        if (literalKeys) {
            String key = stripLeadingSlash(path);
            // Object keys retain interior separators and dot segments.
            return key.endsWith("/") ? key.substring(0, key.length() - 1) : key;
        }
        String local = stripLeadingSlash(path.replace('\\', '/'));
        if (local.length() >= 3
                && Character.isLetter(local.charAt(0))
                && local.charAt(1) == ':'
                && local.charAt(2) == '/') {
            local = local.substring(3);
        }
        // Compare local aliases without changing the path sent to the backend.
        return java.util.Arrays.stream(local.split("/"))
                .filter(part -> !part.isEmpty() && !".".equals(part))
                .collect(java.util.stream.Collectors.joining("/"));
    }

    private enum Mutation {
        DELETE,
        MOVE_SOURCE,
        MOVE_DESTINATION
    }

    private boolean mutationTouchesAnotherRoute(String path, RouteResult route, Mutation mutation) {
        AbstractFilesystem backend = route.backend();
        // Delete can only change the upper layer. Move can also read a shared template.
        while (mutation == Mutation.DELETE && backend instanceof OverlayFilesystem overlay) {
            backend = overlay.getUpper();
        }
        boolean literalKeys = backend instanceof RemoteFilesystem;
        String workspacePath = comparableMutationPath(path, literalKeys);
        String target = comparableRouteMutationPath(workspacePath, route, backend, mutation);
        if (pathTouchesAnotherRoute(target, route.routePrefix(), literalKeys)) {
            return true;
        }
        // A mount can also be registered under the literal spelling of a normalized remote path.
        return literalKeys
                && !workspacePath.equals(target)
                && pathTouchesAnotherRoute(workspacePath, route.routePrefix(), true);
    }

    private boolean pathTouchesAnotherRoute(
            String target, String routePrefix, boolean literalKeys) {
        if (!Objects.equals(routePrefix, routeForPath(target).routePrefix())) {
            return true;
        }
        String directory = target.isEmpty() ? "" : target + "/";
        return sortedRoutes.stream()
                .filter(entry -> !Objects.equals(entry.prefix(), routePrefix))
                .map(entry -> comparableMutationPath(entry.prefix(), literalKeys))
                .anyMatch(mount -> mount.startsWith(directory) || mount.equals(target));
    }

    private static String comparableRouteMutationPath(
            String workspacePath,
            RouteResult route,
            AbstractFilesystem backend,
            Mutation mutation) {
        if (route.routePrefix() != null && route.matchesChildren()) {
            // The backend resolves its own path, so aliases can start after the mount prefix.
            if (backend instanceof RemoteFilesystem remote) {
                String key = remote.normalizeMutationPath(route.backendPath());
                if ("/".equals(key)) {
                    // At the remote root, only a move destination can include descendants.
                    return mutation == Mutation.MOVE_DESTINATION
                            ? comparableMutationPath(route.routePrefix(), true)
                            : workspacePath;
                }
                return stripLeadingSlash(prependRoute(route.routePrefix(), key, true));
            }
            String prefix = comparableMutationPath(route.routePrefix(), false);
            String relative = comparableMutationPath(route.backendPath(), false);
            if (relative.isEmpty()) {
                return prefix;
            }
            return prefix.isEmpty() ? relative : prefix + "/" + relative;
        }
        if (route.routePrefix() == null
                && mutation == Mutation.MOVE_DESTINATION
                && backend instanceof RemoteFilesystem remote
                && "/".equals(remote.normalizeMutationPath(route.backendPath()))) {
            // A default remote root alias can receive descendants from the source.
            return "";
        }
        return workspacePath;
    }

    private List<RouteEntry> descendantRoutes(String path) {
        String directory = scopeDirectory(path);
        return sortedRoutes.stream()
                .filter(entry -> stripLeadingSlash(entry.prefix()).startsWith(directory))
                .filter(entry -> !stripLeadingSlash(entry.prefix()).equals(directory))
                .toList();
    }

    private List<RouteResult> scopedSearchRoutes(String path) {
        List<RouteResult> routes = new ArrayList<>();
        RouteResult selected = routeForPath(path);
        routes.add(selected);
        for (RouteEntry entry : descendantRoutes(path)) {
            if (!Objects.equals(entry.prefix(), selected.routePrefix())) {
                routes.add(
                        new RouteResult(
                                entry.backend(),
                                entry.matchesChildren() ? "/" : exactRoutePath(entry),
                                entry.prefix(),
                                entry.matchesChildren()));
            }
        }
        return routes;
    }

    private ListingResult<LsResult> scopedLs(RuntimeContext context, String path) {
        RouteResult route = routeForPath(isRootScope(path) ? "/" : path);
        var page =
                OverlayFilesystem.legacyListing()
                        ? ListingResult.of(route.backend().ls(context, route.backendPath()))
                        : route.backend().lsDetailed(context, route.backendPath());
        LsResult result = page.result();
        if (!result.isSuccess() && (!result.isNotFound() || page.truncated())) {
            return page;
        }
        Map<String, FileInfo> entries = new HashMap<>();
        if (result.isSuccess() && result.entries() != null) {
            for (FileInfo file : result.entries()) {
                FileInfo remapped =
                        route.routePrefix() == null
                                ? file
                                : remapFileInfo(file, route.routePrefix(), route.matchesChildren());
                if (isVisibleFrom(remapped.path(), route.routePrefix())) {
                    entries.put(stripLeadingSlash(remapped.path()), remapped);
                }
            }
        }
        String directory = scopeDirectory(path);
        for (RouteEntry entry : descendantRoutes(path)) {
            if (!isMountedEntryVisible(context, entry)) {
                continue;
            }
            String relative = stripLeadingSlash(entry.prefix()).substring(directory.length());
            int slash = relative.indexOf('/');
            FileInfo mounted;
            if (slash >= 0) {
                int leadingSlashes =
                        entry.prefix().length() - stripLeadingSlash(entry.prefix()).length();
                mounted =
                        FileInfo.ofDir(
                                entry.prefix()
                                        .substring(
                                                0, leadingSlashes + directory.length() + slash + 1),
                                "");
            } else if (entry.matchesChildren()) {
                mounted = FileInfo.ofDir(entry.prefix() + "/", "");
            } else {
                mounted = FileInfo.ofFile(entry.prefix(), 0L, "");
            }
            entries.put(stripLeadingSlash(mounted.path()), mounted);
        }
        if (entries.isEmpty() && result.isNotFound() && !isDirectoryMountRoot(path, route)) {
            return page;
        }
        return new ListingResult<>(
                LsResult.success(
                        entries.values().stream()
                                .sorted(
                                        Comparator.comparing(
                                                file -> stripLeadingSlash(file.path())))
                                .toList()),
                page.truncated());
    }

    private static boolean isDirectoryMountRoot(String path, RouteResult route) {
        return route.routePrefix() != null
                && route.routePrefix().endsWith("/")
                && scopeDirectory(path).equals(stripLeadingSlash(route.routePrefix()));
    }

    private boolean isMountedEntryVisible(RuntimeContext context, RouteEntry entry) {
        return entry.matchesChildren() || entry.backend().exists(context, exactRoutePath(entry));
    }

    // A non-legacy child of a replaying view keeps its own routing rules but must still
    // invoke the backend operations used to produce the original receipts.
    private static ListingResult<GrepResult> grepBackend(
            AbstractFilesystem backend,
            RuntimeContext context,
            String pattern,
            String path,
            String glob) {
        return WorkspaceGlob.replayMatching()
                ? ListingResult.of(backend.grep(context, pattern, path, glob))
                : backend.grepDetailed(context, pattern, path, glob);
    }

    private static ListingResult<GlobResult> globBackend(
            AbstractFilesystem backend, RuntimeContext context, String pattern, String path) {
        return WorkspaceGlob.replayMatching()
                ? ListingResult.of(backend.glob(context, pattern, path))
                : backend.globDetailed(context, pattern, path);
    }

    private ListingResult<GrepResult> scopedGrep(
            RuntimeContext context, String pattern, String path, String glob) {
        List<GrepMatch> matches = new ArrayList<>();
        boolean truncated = false;
        for (RouteResult route : scopedSearchRoutes(path)) {
            if (route.routePrefix() != null
                    && !route.matchesChildren()
                    && !Objects.equals(route.routePrefix(), routeForPath(path).routePrefix())
                    && !route.backend().exists(context, route.backendPath())) {
                continue;
            }
            var page = grepBackend(route.backend(), context, pattern, route.backendPath(), glob);
            GrepResult result = page.result();
            if (!result.isSuccess()) {
                return page;
            }
            truncated |= page.truncated();
            if (result.matches() == null) {
                continue;
            }
            for (GrepMatch match : result.matches()) {
                if (route.routePrefix() != null
                        && !route.matchesChildren()
                        && !stripLeadingSlash(match.path())
                                .equals(stripLeadingSlash(route.backendPath()))) {
                    continue;
                }
                GrepMatch remapped =
                        route.routePrefix() == null
                                ? match
                                : remapGrepMatch(
                                        match, route.routePrefix(), route.matchesChildren());
                if (isVisibleFrom(remapped.path(), route.routePrefix())) {
                    matches.add(remapped);
                }
            }
        }
        matches.sort(Comparator.comparing(match -> stripLeadingSlash(match.path())));
        return new ListingResult<>(GrepResult.success(matches), truncated);
    }

    private ListingResult<GlobResult> scopedGlob(
            RuntimeContext context, String pattern, String path) {
        var matcher = new WorkspaceGlob.MountMatcher(relativeMountPattern(pattern), true);
        String directory = scopeDirectory(path);
        RouteResult selected = routeForPath(path);
        List<FileInfo> matches = new ArrayList<>();
        boolean truncated = false;
        for (RouteResult route : scopedSearchRoutes(path)) {
            boolean descendant = !Objects.equals(route.routePrefix(), selected.routePrefix());
            String routePattern = pattern;
            if (descendant) {
                String relativeRoute =
                        stripLeadingSlash(route.routePrefix()).substring(directory.length());
                if (!route.matchesChildren()) {
                    if (matcher.matches(
                                    route.backend(), context, route.backendPath(), relativeRoute)
                            && route.backend().exists(context, route.backendPath())) {
                        matches.add(FileInfo.ofFile(route.routePrefix(), 0L, ""));
                    }
                    continue;
                }
                routePattern = globPatternForMount(pattern);
            }
            var page = globBackend(route.backend(), context, routePattern, route.backendPath());
            GlobResult result = page.result();
            if (!result.isSuccess()) {
                return page;
            }
            truncated |= page.truncated();
            if (result.matches() == null) {
                continue;
            }
            var origins = WorkspaceGlob.origins(route.backend(), context, route.backendPath());
            for (FileInfo file : result.matches()) {
                FileInfo remapped =
                        route.routePrefix() == null
                                ? file
                                : remapFileInfo(file, route.routePrefix(), route.matchesChildren());
                if (isVisibleFrom(remapped.path(), route.routePrefix())
                        && (!descendant
                                || matchesMounted(matcher, origins, file, remapped, directory))) {
                    matches.add(remapped);
                }
            }
        }
        matches.sort(Comparator.comparing(file -> stripLeadingSlash(file.path())));
        return new ListingResult<>(GlobResult.success(matches), truncated);
    }

    private static boolean matchesMounted(
            WorkspaceGlob.MountMatcher matcher,
            WorkspaceGlob.Origins origins,
            FileInfo file,
            FileInfo remapped,
            String directory) {
        String key = stripLeadingSlash(remapped.path());
        return key.startsWith(directory)
                && matcher.matches(origins, file.path(), key.substring(directory.length()));
    }

    // ==================== AbstractFilesystem ====================

    @Override
    public LsResult ls(RuntimeContext runtimeContext, String path) {
        return ListingCompatibility.legacyLs(queryLs(runtimeContext, path));
    }

    @Override
    public ListingResult<LsResult> lsDetailed(RuntimeContext runtimeContext, String path) {
        if (ListingCompatibility.overridesLs(this, CompositeFilesystem.class)) {
            return ListingResult.of(ls(runtimeContext, path));
        }
        return queryLs(runtimeContext, path);
    }

    private ListingResult<LsResult> queryLs(RuntimeContext runtimeContext, String path) {
        return requiresLegacyFilesystemReplay()
                ? ListingResult.of(
                        OverlayFilesystem.withLegacyListing(() -> legacyLs(runtimeContext, path)))
                : scopedLs(runtimeContext, path);
    }

    private LsResult legacyLs(RuntimeContext runtimeContext, String path) {
        RouteResult route = routeForPath(path);

        if (route.routePrefix() != null) {
            LsResult result = route.backend().ls(runtimeContext, route.backendPath());
            if (!result.isSuccess()) {
                return result;
            }
            List<FileInfo> remapped = new ArrayList<>();
            for (FileInfo fi : result.entries()) {
                remapped.add(remapFileInfo(fi, route.routePrefix(), route.matchesChildren()));
            }
            return LsResult.success(remapped);
        }

        if ("/".equals(path) || ".".equals(path)) {
            List<FileInfo> results = new ArrayList<>();
            LsResult defaultResult = defaultBackend.ls(runtimeContext, "/");
            if (defaultResult.isSuccess() && defaultResult.entries() != null) {
                results.addAll(defaultResult.entries());
            }
            for (RouteEntry entry : sortedRoutes) {
                if (enumeratesChildren(entry)) {
                    String directory =
                            entry.prefix().endsWith("/") ? entry.prefix() : entry.prefix() + "/";
                    results.add(FileInfo.ofDir(directory, ""));
                    continue;
                }
                // Exact-file route: surface as a file entry iff the backend has it.
                String exactPath = exactRoutePath(entry);
                if (entry.backend().exists(runtimeContext, exactPath)) {
                    results.add(FileInfo.ofFile(entry.prefix(), 0L, ""));
                }
            }
            results.sort(Comparator.comparing(FileInfo::path));
            return LsResult.success(results);
        }

        return defaultBackend.ls(runtimeContext, path);
    }

    @Override
    public ReadResult read(RuntimeContext runtimeContext, String filePath, int offset, int limit) {
        RouteResult route = routeForPath(filePath);
        return route.backend().read(runtimeContext, route.backendPath(), offset, limit);
    }

    @Override
    public WriteResult write(RuntimeContext runtimeContext, String filePath, String content) {
        RouteResult route = routeForPath(filePath);
        WriteResult result = route.backend().write(runtimeContext, route.backendPath(), content);
        if (result.isSuccess() && route.routePrefix() != null) {
            return WriteResult.ok(filePath);
        }
        return result;
    }

    @Override
    public WriteResult appendText(RuntimeContext runtimeContext, String filePath, String content) {
        RouteResult route = routeForPath(filePath);
        return route.backend().appendText(runtimeContext, route.backendPath(), content);
    }

    @Override
    public EditResult edit(
            RuntimeContext runtimeContext,
            String filePath,
            String oldString,
            String newString,
            boolean replaceAll) {
        RouteResult route = routeForPath(filePath);
        EditResult result =
                route.backend()
                        .edit(
                                runtimeContext,
                                route.backendPath(),
                                oldString,
                                newString,
                                replaceAll);
        if (result.isSuccess() && route.routePrefix() != null) {
            return EditResult.ok(filePath, result.occurrences());
        }
        return result;
    }

    @Override
    public GrepResult grep(
            RuntimeContext runtimeContext, String pattern, String path, String glob) {
        return ListingCompatibility.legacyGrep(queryGrep(runtimeContext, pattern, path, glob));
    }

    @Override
    public ListingResult<GrepResult> grepDetailed(
            RuntimeContext runtimeContext, String pattern, String path, String glob) {
        if (ListingCompatibility.overridesGrep(this, CompositeFilesystem.class)) {
            return ListingResult.of(grep(runtimeContext, pattern, path, glob));
        }
        return queryGrep(runtimeContext, pattern, path, glob);
    }

    private ListingResult<GrepResult> queryGrep(
            RuntimeContext runtimeContext, String pattern, String path, String glob) {
        if (requiresLegacyFilesystemReplay()) {
            return WorkspaceGlob.withReplayMatcher(
                    () -> grepRoutes(runtimeContext, pattern, path, glob, true));
        }
        return grepRoutes(runtimeContext, pattern, path, glob, false);
    }

    private ListingResult<GrepResult> grepRoutes(
            RuntimeContext runtimeContext,
            String pattern,
            String path,
            String glob,
            boolean legacy) {
        if (!isRootScope(path) && !legacy) {
            return scopedGrep(runtimeContext, pattern, path, glob);
        }
        if (path != null) {
            RouteResult route = routeForPath(path);
            if (route.routePrefix() != null) {
                var page =
                        grepBackend(
                                route.backend(),
                                runtimeContext,
                                pattern,
                                route.backendPath(),
                                glob);
                GrepResult result = page.result();
                if (!result.isSuccess()) {
                    return page;
                }
                List<GrepMatch> remapped = new ArrayList<>();
                for (GrepMatch m : result.matches()) {
                    remapped.add(remapGrepMatch(m, route.routePrefix(), route.matchesChildren()));
                }
                return new ListingResult<>(GrepResult.success(remapped), page.truncated());
            }
        }

        if (path == null || "/".equals(path) || ".".equals(path)) {
            List<GrepMatch> allMatches = new ArrayList<>();
            var defaultPage = grepBackend(defaultBackend, runtimeContext, pattern, path, glob);
            GrepResult defaultResult = defaultPage.result();
            if (!defaultResult.isSuccess()) {
                return defaultPage;
            }
            boolean truncated = defaultPage.truncated();
            if (defaultResult.matches() != null) {
                for (GrepMatch m : defaultResult.matches()) {
                    if (isVisibleFrom(m.path(), null)) {
                        allMatches.add(m);
                    }
                }
            }
            for (RouteEntry entry : sortedRoutes) {
                if (!enumeratesChildren(entry)) {
                    // Exact-file route: scope grep to the single addressable file so we don't
                    // scan unrelated keys in the same backend namespace.
                    String exactPath = exactRoutePath(entry);
                    if (!entry.backend().exists(runtimeContext, exactPath)) {
                        continue;
                    }
                    var routePage =
                            grepBackend(entry.backend(), runtimeContext, pattern, exactPath, glob);
                    GrepResult routeResult = routePage.result();
                    if (!routeResult.isSuccess()) {
                        return routePage;
                    }
                    truncated |= routePage.truncated();
                    if (routeResult.matches() != null) {
                        for (GrepMatch m : routeResult.matches()) {
                            if (!legacy
                                    && !stripLeadingSlash(m.path())
                                            .equals(stripLeadingSlash(exactPath))) {
                                continue;
                            }
                            allMatches.add(remapGrepMatch(m, entry.prefix(), false));
                        }
                    }
                    continue;
                }
                var routePage = grepBackend(entry.backend(), runtimeContext, pattern, "/", glob);
                GrepResult routeResult = routePage.result();
                if (!routeResult.isSuccess()) {
                    return routePage;
                }
                truncated |= routePage.truncated();
                if (routeResult.matches() != null) {
                    for (GrepMatch m : routeResult.matches()) {
                        GrepMatch remapped = remapGrepMatch(m, entry.prefix(), true);
                        if (isVisibleFrom(remapped.path(), entry.prefix())) {
                            allMatches.add(remapped);
                        }
                    }
                }
            }
            return new ListingResult<>(GrepResult.success(allMatches), truncated);
        }

        return grepBackend(defaultBackend, runtimeContext, pattern, path, glob);
    }

    @Override
    public GlobResult glob(RuntimeContext runtimeContext, String pattern, String path) {
        return ListingCompatibility.legacyGlob(queryGlob(runtimeContext, pattern, path));
    }

    @Override
    public ListingResult<GlobResult> globDetailed(
            RuntimeContext runtimeContext, String pattern, String path) {
        if (ListingCompatibility.overridesGlob(this, CompositeFilesystem.class)) {
            return ListingResult.of(glob(runtimeContext, pattern, path));
        }
        return queryGlob(runtimeContext, pattern, path);
    }

    private ListingResult<GlobResult> queryGlob(
            RuntimeContext runtimeContext, String pattern, String path) {
        if (requiresLegacyFilesystemReplay()) {
            return WorkspaceGlob.withReplayMatcher(
                    () -> globRoutes(runtimeContext, pattern, path, true));
        }
        return globRoutes(runtimeContext, pattern, path, false);
    }

    private ListingResult<GlobResult> globRoutes(
            RuntimeContext runtimeContext, String pattern, String path, boolean legacyReplay) {
        if (!isRootScope(path) && !legacyReplay) {
            return scopedGlob(runtimeContext, pattern, path);
        }
        RouteResult route = routeForPath(path);

        if (route.routePrefix() != null) {
            var page = globBackend(route.backend(), runtimeContext, pattern, route.backendPath());
            GlobResult result = page.result();
            if (!result.isSuccess()) {
                return page;
            }
            List<FileInfo> remapped = new ArrayList<>();
            for (FileInfo fi : result.matches()) {
                remapped.add(remapFileInfo(fi, route.routePrefix(), route.matchesChildren()));
            }
            return new ListingResult<>(GlobResult.success(remapped), page.truncated());
        }

        // Non-root path that didn't match any route: delegate to default backend only.
        // Route scanning only makes sense for root-level recursive globs.
        if (path != null && !"/".equals(path) && !".".equals(path)) {
            return globBackend(defaultBackend, runtimeContext, pattern, path);
        }

        List<FileInfo> results = new ArrayList<>();
        var defaultPage = globBackend(defaultBackend, runtimeContext, pattern, path);
        GlobResult defaultResult = defaultPage.result();
        if (!defaultResult.isSuccess() && !legacyReplay) {
            return defaultPage;
        }
        boolean truncated = defaultPage.truncated();
        String effectivePattern = WorkspaceGlob.relativePattern(pattern);
        var matcher = new WorkspaceGlob.MountMatcher(effectivePattern, !legacyReplay);
        boolean replayMatching = WorkspaceGlob.replayMatching();
        if (defaultResult.isSuccess() && defaultResult.matches() != null) {
            var origins = WorkspaceGlob.origins(defaultBackend, runtimeContext, path);
            for (FileInfo fi : defaultResult.matches()) {
                if (isVisibleFrom(fi.path(), null)
                        && (replayMatching
                                || matcher.acceptsDefault(
                                        origins, fi.path(), stripLeadingSlash(fi.path())))) {
                    results.add(fi);
                }
            }
        }
        for (RouteEntry entry : sortedRoutes) {
            if (!enumeratesChildren(entry)) {
                // Exact-file route: check existence AND match against the glob pattern so
                // a glob("*.json", "/") does not surface AGENTS.md or other non-matching files.
                String entryPath =
                        legacyReplay ? entry.prefix() : stripLeadingSlash(entry.prefix());
                String exactPath = exactRoutePath(entry);
                if (matcher.matches(entry.backend(), runtimeContext, exactPath, entryPath)
                        && entry.backend().exists(runtimeContext, exactPath)) {
                    results.add(FileInfo.ofFile(entry.prefix(), 0L, ""));
                }
                continue;
            }
            String routePattern =
                    legacyReplay
                            ? stripRouteFromPattern(pattern, entry.prefix())
                            : globPatternForMount(pattern);
            var routePage = globBackend(entry.backend(), runtimeContext, routePattern, "/");
            GlobResult routeResult = routePage.result();
            if (!routeResult.isSuccess() && !legacyReplay) {
                return routePage;
            }
            truncated |= routePage.truncated();
            if (routeResult.isSuccess() && routeResult.matches() != null) {
                var origins = WorkspaceGlob.origins(entry.backend(), runtimeContext, "/");
                for (FileInfo fi : routeResult.matches()) {
                    FileInfo remapped = remapFileInfo(fi, entry.prefix(), true);
                    if (isVisibleFrom(remapped.path(), entry.prefix())
                            && (replayMatching
                                    || matchesMounted(matcher, origins, fi, remapped, ""))) {
                        results.add(remapped);
                    }
                }
            }
        }
        if (replayMatching && !legacyReplay) {
            // A non-legacy child historically filtered its aggregate only after all route calls.
            results.removeIf(file -> !matcher.matchesKey(stripLeadingSlash(file.path())));
        }
        results.sort(Comparator.comparing(FileInfo::path));
        return new ListingResult<>(GlobResult.success(results), truncated);
    }

    @Override
    public List<FileUploadResponse> uploadFiles(
            RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files) {
        FileUploadResponse[] results = new FileUploadResponse[files.size()];
        Map<AbstractFilesystem, List<IndexedFile>> batches = new HashMap<>();

        for (int i = 0; i < files.size(); i++) {
            Map.Entry<String, byte[]> file = files.get(i);
            RouteResult route = routeForPath(file.getKey());
            batches.computeIfAbsent(route.backend(), k -> new ArrayList<>())
                    .add(new IndexedFile(i, file.getKey(), route.backendPath(), file.getValue()));
        }

        for (Map.Entry<AbstractFilesystem, List<IndexedFile>> batch : batches.entrySet()) {
            List<Map.Entry<String, byte[]>> batchFiles = new ArrayList<>();
            for (IndexedFile f : batch.getValue()) {
                batchFiles.add(Map.entry(f.backendPath(), f.content()));
            }
            List<FileUploadResponse> responses =
                    batch.getKey().uploadFiles(runtimeContext, batchFiles);
            List<IndexedFile> indexed = batch.getValue();
            for (int i = 0; i < responses.size() && i < indexed.size(); i++) {
                FileUploadResponse backendResp = responses.get(i);
                String originalPath = indexed.get(i).originalPath();
                results[indexed.get(i).originalIndex()] =
                        backendResp.isSuccess()
                                ? FileUploadResponse.success(originalPath)
                                : FileUploadResponse.fail(originalPath, backendResp.error());
            }
        }

        return List.of(results);
    }

    @Override
    public List<FileDownloadResponse> downloadFiles(
            RuntimeContext runtimeContext, List<String> paths) {
        FileDownloadResponse[] results = new FileDownloadResponse[paths.size()];
        Map<AbstractFilesystem, List<int[]>> batches = new HashMap<>();
        Map<AbstractFilesystem, List<String>> batchPaths = new HashMap<>();

        for (int i = 0; i < paths.size(); i++) {
            RouteResult route = routeForPath(paths.get(i));
            batches.computeIfAbsent(route.backend(), k -> new ArrayList<>()).add(new int[] {i});
            batchPaths
                    .computeIfAbsent(route.backend(), k -> new ArrayList<>())
                    .add(route.backendPath());
        }

        for (Map.Entry<AbstractFilesystem, List<String>> batch : batchPaths.entrySet()) {
            List<FileDownloadResponse> responses =
                    batch.getKey().downloadFiles(runtimeContext, batch.getValue());
            List<int[]> indices = batches.get(batch.getKey());
            for (int i = 0; i < responses.size() && i < indices.size(); i++) {
                FileDownloadResponse resp = responses.get(i);
                int origIdx = indices.get(i)[0];
                results[origIdx] =
                        resp.error() != null
                                ? FileDownloadResponse.fail(paths.get(origIdx), resp.error())
                                : FileDownloadResponse.success(paths.get(origIdx), resp.content());
            }
        }

        return List.of(results);
    }

    @Override
    public WriteResult delete(RuntimeContext runtimeContext, String path) {
        AbstractFilesystem.validatePath(path);
        RouteResult route = routeForPath(path);
        if (!route.backend().requiresLegacyFilesystemReplay()
                && mutationTouchesAnotherRoute(path, route, Mutation.DELETE)) {
            return WriteResult.fail("Cannot delete across routes: '" + path + "'");
        }
        WriteResult result = route.backend().delete(runtimeContext, route.backendPath());
        if (result.isSuccess() && route.routePrefix() != null) {
            return WriteResult.ok(path);
        }
        return result;
    }

    @Override
    public WriteResult move(RuntimeContext runtimeContext, String fromPath, String toPath) {
        AbstractFilesystem.validatePath(fromPath);
        AbstractFilesystem.validatePath(toPath);
        RouteResult srcRoute = routeForPath(fromPath);
        RouteResult dstRoute = routeForPath(toPath);

        boolean legacyReplay =
                srcRoute.backend().requiresLegacyFilesystemReplay()
                        || dstRoute.backend().requiresLegacyFilesystemReplay();
        if (!legacyReplay
                && (mutationTouchesAnotherRoute(fromPath, srcRoute, Mutation.MOVE_SOURCE)
                        || mutationTouchesAnotherRoute(
                                toPath, dstRoute, Mutation.MOVE_DESTINATION))) {
            return WriteResult.fail(
                    "Cannot move across routes: '" + fromPath + "' to '" + toPath + "'");
        }
        if (Objects.equals(srcRoute.routePrefix(), dstRoute.routePrefix())
                || (legacyReplay && srcRoute.backend() == dstRoute.backend())) {
            WriteResult result =
                    srcRoute.backend()
                            .move(runtimeContext, srcRoute.backendPath(), dstRoute.backendPath());
            if (result.isSuccess()) {
                return WriteResult.ok(toPath);
            }
            return result;
        }

        if (legacyReplay) {
            return RemoteFilesystem.withLegacyKeySemantics(
                    () ->
                            replayLegacyCrossRouteMove(
                                    runtimeContext, fromPath, toPath, srcRoute, dstRoute));
        }
        // Copy then delete can remove a newer source written by another replica after the copy.
        return WriteResult.fail(
                "Cannot move across routes: '" + fromPath + "' to '" + toPath + "'");
    }

    private static WriteResult replayLegacyCrossRouteMove(
            RuntimeContext context,
            String from,
            String to,
            RouteResult source,
            RouteResult target) {
        var read = source.backend().read(context, source.backendPath(), 0, 0);
        if (!read.isSuccess() || read.fileData() == null) {
            return WriteResult.fail("Cannot read source for cross-backend move: " + from);
        }
        String content = read.fileData().content();
        var write =
                target.backend()
                        .write(context, target.backendPath(), content == null ? "" : content);
        if (!write.isSuccess()) {
            return WriteResult.fail(
                    "Cross-backend move write failed for '" + to + "': " + write.error());
        }
        // Preserve the calls that existing Durable finalization receipts were assigned to.
        source.backend().delete(context, source.backendPath());
        return WriteResult.ok(to);
    }

    @Override
    public boolean exists(RuntimeContext runtimeContext, String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        RouteResult route = routeForPath(path);
        return route.backend().exists(runtimeContext, route.backendPath())
                || (!requiresLegacyFilesystemReplay()
                        && (isDirectoryMountRoot(path, route)
                                || descendantRoutes(path).stream()
                                        .anyMatch(
                                                entry ->
                                                        isMountedEntryVisible(
                                                                runtimeContext, entry))));
    }

    /** Returns the default store. */
    public AbstractFilesystem getDefaultBackend() {
        return defaultBackend;
    }

    private record IndexedFile(
            int originalIndex, String originalPath, String backendPath, byte[] content) {}
}
