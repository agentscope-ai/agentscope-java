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
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.ExecuteResponse;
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
import io.agentscope.harness.agent.filesystem.util.FilesystemUtils;
import java.nio.file.InvalidPathException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * A layered filesystem that overlays a user-specific "upper" layer on top of a shared "lower"
 * layer, providing copy-on-write semantics.
 *
 * <p>Read operations check the upper layer first and fall back to the lower layer. Write operations
 * always target the upper layer. This enables per-user customization of shared content (e.g.
 * skills, subagents) without modifying the shared originals.
 *
 * <p>Merge semantics:
 *
 * <ul>
 *   <li>{@code ls} — union of both layers; upper entries take precedence on path collision, which
 *       {@link FilesystemUtils#entryKey} decides because the layers spell one entry differently (a
 *       leading {@code /}, a trailing {@code /} on directories)
 *   <li>{@code read} — upper first, then lower
 *   <li>{@code write}/{@code edit} — always to upper (copy-on-write)
 *   <li>{@code delete} — removes from upper only; shared-layer files cannot be deleted
 *   <li>{@code grep}/{@code glob} — searches both layers; upper results override lower on path
 *       collision
 *   <li>{@code exists} — true if present in either layer
 * </ul>
 *
 */
public class OverlayFilesystem implements AbstractFilesystem, WorkspaceGlob.View {

    @Override
    public boolean testGlobOrigin(
            RuntimeContext rc, String path, Predicate<AbstractFilesystem> test) {
        return WorkspaceGlob.testOrigin(contains(upper, rc, path) ? upper : lower, rc, path, test);
    }

    @Override
    public WorkspaceGlob.Origins globOrigins(RuntimeContext rc, String scope) {
        // Public glob overrides and custom origin routing must retain their own semantics.
        if (getClass() != OverlayFilesystem.class && getClass() != ShellAwareOverlay.class) {
            return WorkspaceGlob.View.super.globOrigins(rc, scope);
        }
        return new WorkspaceGlob.Origins() {
            private Predicate<String> upperExists;
            private final WorkspaceGlob.Origins upperOrigins =
                    WorkspaceGlob.origins(upper, rc, scope);
            private final WorkspaceGlob.Origins lowerOrigins =
                    WorkspaceGlob.origins(lower, rc, scope);

            @Override
            public boolean test(String path, Predicate<AbstractFilesystem> test) {
                // Most patterns agree across backends. Only enumerate keys on the first
                // disagreement.
                if (upperExists == null) {
                    try {
                        upperExists = GlobListing.presence(upper, rc, scope);
                    } catch (SecurityException invisible) {
                        upperExists = file -> upper.exists(rc, file);
                    }
                }
                return (contains(upperExists, path) ? upperOrigins : lowerOrigins).test(path, test);
            }
        };
    }

    @Override
    public <T> T readSnapshot(Supplier<T> read) {
        return upper.readSnapshot(() -> lower.readSnapshot(read));
    }

    @Override
    public io.agentscope.core.journal.AtomicJournalStorage journalStorage(RuntimeContext rc) {
        return upper.journalStorage(rc);
    }

    // Inherit listing completeness through nested views without changing their path matching.
    private static final ThreadLocal<Boolean> LEGACY_LISTING = new ThreadLocal<>();

    private final AbstractFilesystem upper;
    private final AbstractFilesystem lower;

    /**
     * Creates an overlay filesystem.
     *
     * @param upper the user-specific layer (read/write); takes precedence on conflicts
     * @param lower the shared layer (read-only from the overlay's perspective)
     */
    public OverlayFilesystem(AbstractFilesystem upper, AbstractFilesystem lower) {
        if (upper == null) {
            throw new IllegalArgumentException("upper layer must not be null");
        }
        if (lower == null) {
            throw new IllegalArgumentException("lower layer must not be null");
        }
        this.upper = upper;
        this.lower = lower;
    }

    /** Returns the upper (writable) layer. */
    public AbstractFilesystem upper() {
        return upper;
    }

    /** Returns the lower (shared) layer. */
    public AbstractFilesystem lower() {
        return lower;
    }

    /**
     * Builds an overlay that automatically exposes shell execution when {@code upper} supports
     * it. Returns a {@link AbstractSandboxFilesystem}-implementing subclass when
     * {@code upper instanceof AbstractSandboxFilesystem}, otherwise a plain
     * {@link OverlayFilesystem}.
     *
     * <p>Use this factory in preference to the constructor when {@code upper} may carry shell
     * capability (e.g. {@link io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell})
     * — it lets callers like
     * {@code ReActAgent.Builder} keep their {@code instanceof AbstractSandboxFilesystem} check
     * working through the overlay.
     *
     * @param upper user-specific layer (read/write); takes precedence on conflicts
     * @param lower shared layer (read-only from the overlay's perspective)
     * @return overlay; either plain or shell-aware depending on {@code upper}
     */
    public static AbstractFilesystem of(AbstractFilesystem upper, AbstractFilesystem lower) {
        if (upper instanceof AbstractSandboxFilesystem shellUpper) {
            return new ShellAwareOverlay(shellUpper, lower);
        }
        return new OverlayFilesystem(upper, lower);
    }

    /**
     * Overlay subtype that delegates shell {@link #execute} and {@link #id} to a shell-capable
     * upper store. Filesystem operations inherit the standard overlay semantics from
     * {@link OverlayFilesystem}.
     */
    private static final class ShellAwareOverlay extends OverlayFilesystem
            implements AbstractSandboxFilesystem {

        private final AbstractSandboxFilesystem shellBackend;

        ShellAwareOverlay(AbstractSandboxFilesystem upper, AbstractFilesystem lower) {
            super(upper, lower);
            this.shellBackend = upper;
        }

        @Override
        public String id() {
            return shellBackend.id();
        }

        @Override
        public ExecuteResponse execute(
                RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
            return shellBackend.execute(runtimeContext, command, timeoutSeconds);
        }
    }

    /*
     * Enumeration answers from a layer that refuses the path outright are treated as "nothing to
     * contribute". This view is a mount over its layers, so a path one layer does not let the
     * caller see is absent from that layer rather than an error for the caller: read, exists and
     * grep already answer that way, and only the listing ops let the refusal escape, where the
     * same location then listed as an exception but read as not found.
     */

    private static ListingResult<LsResult> lsOrNothing(
            AbstractFilesystem layer, RuntimeContext runtimeContext, String path, boolean replay) {
        try {
            return replay
                    ? ListingResult.of(layer.ls(runtimeContext, path))
                    : layer.lsDetailed(runtimeContext, path);
        } catch (SecurityException invisible) {
            return ListingResult.of(LsResult.success(List.of()));
        }
    }

    private static ListingResult<GrepResult> grepOrNothing(
            AbstractFilesystem layer,
            RuntimeContext runtimeContext,
            String pattern,
            String path,
            String glob,
            boolean replay) {
        try {
            return replay
                    ? ListingResult.of(layer.grep(runtimeContext, pattern, path, glob))
                    : layer.grepDetailed(runtimeContext, pattern, path, glob);
        } catch (SecurityException invisible) {
            return ListingResult.of(GrepResult.success(List.of()));
        }
    }

    private static ListingResult<GlobResult> globOrNothing(
            AbstractFilesystem layer,
            RuntimeContext runtimeContext,
            String pattern,
            String path,
            boolean replay) {
        try {
            return replay
                    ? ListingResult.of(layer.glob(runtimeContext, pattern, path))
                    : layer.globDetailed(runtimeContext, pattern, path);
        } catch (SecurityException invisible) {
            return ListingResult.of(GlobResult.success(List.of()));
        }
    }

    @Override
    public LsResult ls(RuntimeContext runtimeContext, String path) {
        return ListingCompatibility.legacyLs(queryLs(runtimeContext, path));
    }

    @Override
    public ListingResult<LsResult> lsDetailed(RuntimeContext runtimeContext, String path) {
        if (ListingCompatibility.overridesLs(this, OverlayFilesystem.class)) {
            return ListingResult.of(ls(runtimeContext, path));
        }
        return queryLs(runtimeContext, path);
    }

    private ListingResult<LsResult> queryLs(RuntimeContext runtimeContext, String path) {
        return requiresLegacyFilesystemReplay()
                ? withLegacyListing(() -> listLayers(runtimeContext, path))
                : listLayers(runtimeContext, path);
    }

    static boolean legacyListing() {
        return Boolean.TRUE.equals(LEGACY_LISTING.get());
    }

    static <T> T withLegacyListing(Supplier<T> listing) {
        if (legacyListing()) return listing.get();
        LEGACY_LISTING.set(true);
        try {
            return listing.get();
        } finally {
            LEGACY_LISTING.remove();
        }
    }

    private ListingResult<LsResult> listLayers(RuntimeContext runtimeContext, String path) {
        boolean replay = legacyListing();
        var upperPage = lsOrNothing(upper, runtimeContext, path, replay);
        var lowerPage = lsOrNothing(lower, runtimeContext, path, replay);
        var upperResult = upperPage.result();
        var lowerResult = lowerPage.result();

        if (upperPage.truncated() && !upperResult.isSuccess()) return upperPage;
        if (lowerPage.truncated() && !lowerResult.isSuccess()) return lowerPage;
        if (!upperResult.isSuccess() && !lowerResult.isSuccess()) {
            return lowerPage;
        }

        // Keyed by entry, not by spelling: the layers disagree on the leading slash, so the raw
        // path listed one entry twice and the upper layer never took precedence.
        Map<String, FileInfo> merged = new LinkedHashMap<>();
        if (lowerResult.isSuccess() && lowerResult.entries() != null) {
            for (FileInfo fi : lowerResult.entries()) {
                // A missing entry in an incomplete upper page may still shadow this lower entry.
                if (upperPage.truncated() && contains(upper, runtimeContext, listedPath(fi))) {
                    continue;
                }
                merged.put(listingKey(lower, runtimeContext, fi), fi);
            }
        }
        if (upperResult.isSuccess() && upperResult.entries() != null) {
            for (FileInfo fi : upperResult.entries()) {
                merged.put(listingKey(upper, runtimeContext, fi), fi);
            }
        }
        return new ListingResult<>(
                LsResult.success(new ArrayList<>(merged.values())),
                upperPage.truncated() || lowerPage.truncated());
    }

    private String listingKey(AbstractFilesystem layer, RuntimeContext rc, FileInfo file) {
        String path = file.path();
        if (path.indexOf('\\') < 0 || requiresLegacyFilesystemReplay()) {
            return FilesystemUtils.entryKey(path);
        }
        return searchKey(layer, rc, listedPath(file));
    }

    private static String listedPath(FileInfo file) {
        // ls appends a slash to directories. Look up the name itself in the other layer,
        // where it may refer to a regular file. Backslashes in remote names remain literal.
        String path = file.path();
        return file.isDirectory() && path.length() > 1 && path.endsWith("/")
                ? path.substring(0, path.length() - 1)
                : path;
    }

    @Override
    public ReadResult read(RuntimeContext runtimeContext, String filePath, int offset, int limit) {
        if (upper.exists(runtimeContext, filePath)) {
            return upper.read(runtimeContext, filePath, offset, limit);
        }
        return lower.read(runtimeContext, filePath, offset, limit);
    }

    @Override
    public WriteResult write(RuntimeContext runtimeContext, String filePath, String content) {
        return upper.write(runtimeContext, filePath, content);
    }

    @Override
    public EditResult edit(
            RuntimeContext runtimeContext,
            String filePath,
            String oldString,
            String newString,
            boolean replaceAll) {
        if (upper.exists(runtimeContext, filePath)) {
            return upper.edit(runtimeContext, filePath, oldString, newString, replaceAll);
        }
        if (lower.exists(runtimeContext, filePath)) {
            ReadResult src = lower.read(runtimeContext, filePath, 0, Integer.MAX_VALUE);
            if (!src.isSuccess()) {
                return EditResult.fail("Cannot read shared file for copy-on-write: " + filePath);
            }
            upper.write(runtimeContext, filePath, src.fileData().content());
            return upper.edit(runtimeContext, filePath, oldString, newString, replaceAll);
        }
        return EditResult.fail("File not found: " + filePath);
    }

    @Override
    public GrepResult grep(
            RuntimeContext runtimeContext, String pattern, String path, String glob) {
        return ListingCompatibility.legacyGrep(queryGrep(runtimeContext, pattern, path, glob));
    }

    @Override
    public ListingResult<GrepResult> grepDetailed(
            RuntimeContext runtimeContext, String pattern, String path, String glob) {
        if (ListingCompatibility.overridesGrep(this, OverlayFilesystem.class)) {
            return ListingResult.of(grep(runtimeContext, pattern, path, glob));
        }
        return queryGrep(runtimeContext, pattern, path, glob);
    }

    private ListingResult<GrepResult> queryGrep(
            RuntimeContext runtimeContext, String pattern, String path, String glob) {
        return requiresLegacyFilesystemReplay()
                ? WorkspaceGlob.withReplayMatcher(
                        () -> grepLayers(runtimeContext, pattern, path, glob))
                : grepLayers(runtimeContext, pattern, path, glob);
    }

    private ListingResult<GrepResult> grepLayers(
            RuntimeContext runtimeContext, String pattern, String path, String glob) {
        boolean replay = WorkspaceGlob.replayMatching();
        GrepListing listing;
        try {
            listing = GrepListing.search(upper, runtimeContext, pattern, path, glob);
        } catch (SecurityException invisible) {
            listing =
                    new GrepListing(
                            GrepResult.success(List.of()), p -> contains(upper, runtimeContext, p));
        }
        var lowerPage = grepOrNothing(lower, runtimeContext, pattern, path, glob, replay);
        var upperResult = listing.result();
        var lowerResult = lowerPage.result();

        if (listing.truncated() && !upperResult.isSuccess()) {
            return new ListingResult<>(upperResult, true);
        }
        if (lowerPage.truncated() && !lowerResult.isSuccess()) return lowerPage;

        if (!upperResult.isSuccess() && !lowerResult.isSuccess()) {
            return lowerPage;
        }

        Map<String, GrepMatch> merged = new LinkedHashMap<>();
        if (lowerResult.isSuccess() && lowerResult.matches() != null) {
            // grep filters content before the merge. No upper hit does not imply no upper file.
            Map<String, Boolean> shadowed = new HashMap<>();
            var upperExists = listing.exists();
            if (!replay && upperResult.isSuccess() && upperResult.matches() != null) {
                upperResult.matches().forEach(hit -> shadowed.put(hit.path(), true));
            }
            for (GrepMatch m : lowerResult.matches()) {
                if (!replay && shadowed.computeIfAbsent(m.path(), p -> contains(upperExists, p))) {
                    continue;
                }
                merged.put(searchKey(lower, runtimeContext, m.path()) + ":" + m.line(), m);
            }
        }
        if (upperResult.isSuccess() && upperResult.matches() != null) {
            for (GrepMatch m : upperResult.matches()) {
                merged.put(searchKey(upper, runtimeContext, m.path()) + ":" + m.line(), m);
            }
        }
        return new ListingResult<>(
                GrepResult.success(new ArrayList<>(merged.values())),
                listing.truncated() || lowerPage.truncated());
    }

    @Override
    public GlobResult glob(RuntimeContext runtimeContext, String pattern, String path) {
        return ListingCompatibility.legacyGlob(queryGlob(runtimeContext, pattern, path));
    }

    @Override
    public ListingResult<GlobResult> globDetailed(
            RuntimeContext runtimeContext, String pattern, String path) {
        if (ListingCompatibility.overridesGlob(this, OverlayFilesystem.class)) {
            return ListingResult.of(glob(runtimeContext, pattern, path));
        }
        return queryGlob(runtimeContext, pattern, path);
    }

    private ListingResult<GlobResult> queryGlob(
            RuntimeContext runtimeContext, String pattern, String path) {
        return requiresLegacyFilesystemReplay()
                ? WorkspaceGlob.withReplayMatcher(() -> globLayers(runtimeContext, pattern, path))
                : globLayers(runtimeContext, pattern, path);
    }

    private ListingResult<GlobResult> globLayers(
            RuntimeContext runtimeContext, String pattern, String path) {
        boolean replay = WorkspaceGlob.replayMatching();
        GlobListing listing;
        try {
            listing = GlobListing.search(upper, runtimeContext, pattern, path);
        } catch (SecurityException invisible) {
            listing =
                    new GlobListing(
                            GlobResult.success(List.of()),
                            file -> contains(upper, runtimeContext, file));
        }
        var lowerPage = globOrNothing(lower, runtimeContext, pattern, path, replay);
        var upperResult = listing.result();
        var lowerResult = lowerPage.result();

        if (listing.truncated() && !upperResult.isSuccess()) {
            return new ListingResult<>(upperResult, true);
        }
        if (lowerPage.truncated() && !lowerResult.isSuccess()) return lowerPage;

        if (!upperResult.isSuccess() && !lowerResult.isSuccess()) {
            return lowerPage;
        }

        boolean truncated = listing.truncated() || lowerPage.truncated();
        Map<String, FileInfo> merged = new LinkedHashMap<>();
        if (lowerResult.isSuccess() && lowerResult.matches() != null) {
            var matcher =
                    replay || lowerResult.matches().isEmpty()
                            ? null
                            : new WorkspaceGlob.MountMatcher(
                                    WorkspaceGlob.relativePattern(pattern), true);
            String directory =
                    matcher == null || path == null || ".".equals(path)
                            ? ""
                            : searchKey(lower, runtimeContext, path);
            for (FileInfo fi : lowerResult.matches()) {
                String key = searchKey(lower, runtimeContext, fi.path());
                // For incomplete pages, a matching name need not have a returned upper row.
                if (matcher == null
                        || (!truncated
                                && matcher.matches(
                                        upper,
                                        runtimeContext,
                                        fi.path(),
                                        relativeGlobKey(key, directory)))
                        || !contains(listing.exists(), fi.path())) {
                    merged.put(key, fi);
                }
            }
        }
        if (upperResult.isSuccess() && upperResult.matches() != null) {
            for (FileInfo fi : upperResult.matches()) {
                merged.put(searchKey(upper, runtimeContext, fi.path()), fi);
            }
        }
        return new ListingResult<>(GlobResult.success(new ArrayList<>(merged.values())), truncated);
    }

    private static boolean contains(AbstractFilesystem backend, RuntimeContext rc, String path) {
        return contains(p -> backend.exists(rc, p), path);
    }

    private static boolean contains(Predicate<String> exists, String path) {
        try {
            return exists.test(path);
        } catch (InvalidPathException | SecurityException invisible) {
            return false;
        }
    }

    private static String searchKey(AbstractFilesystem layer, RuntimeContext rc, String path) {
        String nativeKey = FilesystemUtils.entryKey(path);
        if (WorkspaceGlob.replayMatching()) {
            return nativeKey;
        }
        String literal = WorkspaceGlob.relativePattern(path);
        // Native layers can emit aliases. Only consult the origin for ambiguous spellings.
        return !literal.equals(nativeKey)
                        && WorkspaceGlob.testOrigin(
                                layer, rc, path, RemoteFilesystem.class::isInstance)
                ? literal
                : nativeKey;
    }

    private static String relativeGlobKey(String key, String directory) {
        String prefix = directory.endsWith("/") ? directory : directory + "/";
        return !directory.isEmpty() && key.startsWith(prefix)
                ? key.substring(prefix.length())
                : key;
    }

    @Override
    public List<FileUploadResponse> uploadFiles(
            RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files) {
        return upper.uploadFiles(runtimeContext, files);
    }

    @Override
    public boolean requiresLegacyFilesystemReplay() {
        return upper.requiresLegacyFilesystemReplay() || lower.requiresLegacyFilesystemReplay();
    }

    @Override
    public List<FileDownloadResponse> downloadFiles(
            RuntimeContext runtimeContext, List<String> paths) {
        List<FileDownloadResponse> results = new ArrayList<>();
        for (String path : paths) {
            if (upper.exists(runtimeContext, path)) {
                results.addAll(upper.downloadFiles(runtimeContext, List.of(path)));
            } else {
                results.addAll(lower.downloadFiles(runtimeContext, List.of(path)));
            }
        }
        return results;
    }

    @Override
    public WriteResult delete(RuntimeContext runtimeContext, String path) {
        if (upper.exists(runtimeContext, path)) {
            return upper.delete(runtimeContext, path);
        }
        if (lower.exists(runtimeContext, path)) {
            return WriteResult.fail("Cannot delete shared file: " + path);
        }
        return WriteResult.ok(path);
    }

    @Override
    public WriteResult move(RuntimeContext runtimeContext, String fromPath, String toPath) {
        if (upper.exists(runtimeContext, fromPath)) {
            return upper.move(runtimeContext, fromPath, toPath);
        }
        if (lower.exists(runtimeContext, fromPath)) {
            ReadResult src = lower.read(runtimeContext, fromPath, 0, Integer.MAX_VALUE);
            if (!src.isSuccess()) {
                return WriteResult.fail("Cannot read source for move: " + fromPath);
            }
            return upper.write(runtimeContext, toPath, src.fileData().content());
        }
        return WriteResult.fail("Source not found: " + fromPath);
    }

    @Override
    public boolean exists(RuntimeContext runtimeContext, String path) {
        return upper.exists(runtimeContext, path) || lower.exists(runtimeContext, path);
    }

    /** Returns the user-specific (read/write) layer. */
    public AbstractFilesystem getUpper() {
        return upper;
    }

    /** Returns the shared (read-only-through-this-overlay) layer. */
    public AbstractFilesystem getLower() {
        return lower;
    }
}
