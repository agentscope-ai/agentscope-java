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
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.ExecuteResponse;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.sandbox.AbstractSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.util.FilesystemUtils;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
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
public class OverlayFilesystem implements AbstractFilesystem {

    @Override
    public <T> T readSnapshot(Supplier<T> read) {
        return upper.readSnapshot(() -> lower.readSnapshot(read));
    }

    @Override
    public io.agentscope.core.journal.AtomicJournalStorage journalStorage(RuntimeContext rc) {
        return upper.journalStorage(rc);
    }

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

    private static LsResult lsOrNothing(
            AbstractFilesystem layer, RuntimeContext runtimeContext, String path) {
        try {
            return layer.ls(runtimeContext, path);
        } catch (SecurityException invisible) {
            return LsResult.success(List.of());
        }
    }

    private static GrepResult grepOrNothing(
            AbstractFilesystem layer,
            RuntimeContext runtimeContext,
            String pattern,
            String path,
            String glob) {
        try {
            return layer.grep(runtimeContext, pattern, path, glob);
        } catch (SecurityException invisible) {
            return GrepResult.success(List.of());
        }
    }

    private static GlobResult globOrNothing(
            AbstractFilesystem layer,
            RuntimeContext runtimeContext,
            String pattern,
            String path,
            BiPredicate<AbstractFilesystem, FileInfo> filter) {
        try {
            return globFiltered(layer, runtimeContext, pattern, path, filter);
        } catch (SecurityException invisible) {
            return GlobResult.success(List.of());
        }
    }

    @Override
    public LsResult ls(RuntimeContext runtimeContext, String path) {
        LsResult upperResult = lsOrNothing(upper, runtimeContext, path);
        LsResult lowerResult = lsOrNothing(lower, runtimeContext, path);

        if (!upperResult.isSuccess() && !lowerResult.isSuccess()) {
            return lowerResult;
        }

        // Keyed by entry, not by spelling: the layers disagree on the leading slash, so the raw
        // path listed one entry twice and the upper layer never took precedence.
        Map<String, FileInfo> merged = new LinkedHashMap<>();
        if (lowerResult.isSuccess() && lowerResult.entries() != null) {
            for (FileInfo fi : lowerResult.entries()) {
                merged.put(FilesystemUtils.entryKey(fi.path()), fi);
            }
        }
        if (upperResult.isSuccess() && upperResult.entries() != null) {
            for (FileInfo fi : upperResult.entries()) {
                merged.put(FilesystemUtils.entryKey(fi.path()), fi);
            }
        }
        return LsResult.success(new ArrayList<>(merged.values()));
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
        return requiresLegacyFilesystemReplay()
                ? WorkspaceGlob.withReplayMatcher(
                        () -> grepLayers(runtimeContext, pattern, path, glob))
                : grepLayers(runtimeContext, pattern, path, glob);
    }

    private GrepResult grepLayers(
            RuntimeContext runtimeContext, String pattern, String path, String glob) {
        GrepResult upperResult = grepOrNothing(upper, runtimeContext, pattern, path, glob);
        GrepResult lowerResult = grepOrNothing(lower, runtimeContext, pattern, path, glob);

        if (!upperResult.isSuccess() && !lowerResult.isSuccess()) {
            return lowerResult;
        }

        Map<String, GrepMatch> merged = new LinkedHashMap<>();
        if (lowerResult.isSuccess() && lowerResult.matches() != null) {
            for (GrepMatch m : lowerResult.matches()) {
                merged.put(FilesystemUtils.entryKey(m.path()) + ":" + m.line(), m);
            }
        }
        if (upperResult.isSuccess() && upperResult.matches() != null) {
            for (GrepMatch m : upperResult.matches()) {
                merged.put(FilesystemUtils.entryKey(m.path()) + ":" + m.line(), m);
            }
        }
        return GrepResult.success(new ArrayList<>(merged.values()));
    }

    @Override
    public GlobResult glob(RuntimeContext runtimeContext, String pattern, String path) {
        return requiresLegacyFilesystemReplay()
                ? WorkspaceGlob.withReplayMatcher(
                        () -> globLayers(runtimeContext, pattern, path, null))
                : globLayers(runtimeContext, pattern, path, null);
    }

    // Apply a mount's path filter before merging so it can use the origin's case rules.
    static GlobResult globFiltered(
            AbstractFilesystem backend,
            RuntimeContext runtimeContext,
            String pattern,
            String path,
            BiPredicate<AbstractFilesystem, FileInfo> filter) {
        // Custom overlays may override glob() to expose a different set of layers.
        if (filter != null && isStandardOverlay(backend)) {
            var overlay = (OverlayFilesystem) backend;
            return overlay.globLayers(runtimeContext, pattern, path, filter);
        }
        GlobResult result = backend.glob(runtimeContext, pattern, path);
        return filter == null || !result.isSuccess() || result.matches() == null
                ? result
                : GlobResult.success(
                        result.matches().stream()
                                .filter(file -> filter.test(backend, file))
                                .toList());
    }

    private GlobResult globLayers(
            RuntimeContext runtimeContext,
            String pattern,
            String path,
            BiPredicate<AbstractFilesystem, FileInfo> filter) {
        GlobResult upperResult = globOrNothing(upper, runtimeContext, pattern, path, filter);
        GlobResult lowerResult = globOrNothing(lower, runtimeContext, pattern, path, filter);

        if (!upperResult.isSuccess() && !lowerResult.isSuccess()) {
            return lowerResult;
        }

        Map<String, FileInfo> merged = new LinkedHashMap<>();
        if (lowerResult.isSuccess() && lowerResult.matches() != null) {
            boolean mayDiffer =
                    !WorkspaceGlob.replayMatching()
                            && WorkspaceGlob.hasNativeCaseFolding()
                            && !(upper instanceof LocalFilesystem);
            var portable =
                    mayDiffer
                                    && filter == null
                                    && upper instanceof RemoteFilesystem
                                    && lower instanceof LocalFilesystem
                            ? WorkspaceGlob.recursive(WorkspaceGlob.relativePattern(pattern))
                            : null;
            for (FileInfo fi : lowerResult.matches()) {
                String key = FilesystemUtils.entryKey(fi.path());
                boolean localOnlyMatch =
                        mayDiffer
                                && (filter != null
                                        ? !filter.test(upper, fi)
                                        : portable != null
                                                && !portable.test(relativeGlobKey(key, path)));
                // When native case folding yields an extra lower hit, retain the same shadowing
                // as read(). Only this mismatched case needs a point lookup in the upper layer.
                if (!localOnlyMatch
                        || visibleGlobOrigin(upper, runtimeContext, fi.path()) == null) {
                    merged.put(key, fi);
                }
            }
        }
        if (upperResult.isSuccess() && upperResult.matches() != null) {
            for (FileInfo fi : upperResult.matches()) {
                merged.put(FilesystemUtils.entryKey(fi.path()), fi);
            }
        }
        return GlobResult.success(new ArrayList<>(merged.values()));
    }

    static AbstractFilesystem visibleGlobOrigin(
            AbstractFilesystem backend, RuntimeContext rc, String path) {
        if (isStandardOverlay(backend)) {
            var overlay = (OverlayFilesystem) backend;
            AbstractFilesystem upperOrigin = visibleGlobOrigin(overlay.upper, rc, path);
            return upperOrigin != null ? upperOrigin : visibleGlobOrigin(overlay.lower, rc, path);
        }
        try {
            return backend.exists(rc, path) ? backend : null;
        } catch (SecurityException invisible) {
            return null;
        }
    }

    private static boolean isStandardOverlay(AbstractFilesystem backend) {
        return backend.getClass() == OverlayFilesystem.class
                || backend instanceof ShellAwareOverlay;
    }

    private static String relativeGlobKey(String key, String path) {
        String directory = FilesystemUtils.entryKey(path);
        String prefix = directory + "/";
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
