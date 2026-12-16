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
package io.agentscope.harness.agent.filesystem.local;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.FileData;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.filesystem.util.FilesystemUtils;
import io.agentscope.harness.agent.workspace.LocalFsMode;
import io.agentscope.harness.agent.workspace.PathPolicy;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link AbstractFilesystem} implementation that reads and writes files on the local disk.
 *
 * <p>Path-resolution behaviour is controlled by the {@link LocalFsMode} passed at construction:
 *
 * <ul>
 *   <li>{@link LocalFsMode#SANDBOXED} — paths anchored to {@code rootDir}, {@code ..} and
 *       outside-root absolute paths blocked. Equivalent to legacy {@code virtualMode=true}.
 *   <li>{@link LocalFsMode#ROOTED} — absolute paths accepted only when they fall under one of
 *       the configured {@link PathPolicy} roots; relative paths anchor to {@code rootDir}.
 *   <li>{@link LocalFsMode#UNRESTRICTED} — absolute paths pass through; relative paths anchor
 *       to {@code rootDir}. Equivalent to legacy {@code virtualMode=false}.
 * </ul>
 *
 * <p>In {@link LocalFsMode#ROOTED} mode an optional namespace boundary
 * ({@link #namespaceBoundary(boolean)}) further confines every key resolving under the root to
 * the caller's own namespace, compared on the physical (symlink-resolved) location.
 *
 * <p>Guarding is a path model: symbolic links and junctions are resolved before comparing, but a
 * hard link is a second directory entry for the same file, so it reads as an ordinary file
 * wherever it appears. Treat hard links, like {@code execute()} shell commands, as outside the
 * boundary.
 */
public class LocalFilesystem implements AbstractFilesystem {

    private static final Logger log = LoggerFactory.getLogger(LocalFilesystem.class);

    private static final int DEFAULT_MAX_FILE_SIZE_MB = 10;

    private final Path cwd;
    private final LocalFsMode mode;
    private final PathPolicy pathPolicy;
    private final long maxFileSizeBytes;
    private final NamespaceFactory namespaceFactory;

    /**
     * When {@code true}, paths that resolve under {@link #cwd} but outside the caller's own
     * namespace directory are rejected with a {@link SecurityException} in
     * {@link LocalFsMode#ROOTED} mode. Off by default; see {@link #namespaceBoundary(boolean)}.
     * Volatile so a configuration change on a shared instance is safely published to concurrent
     * readers — the contract remains to configure before exposing the filesystem.
     */
    private volatile boolean namespaceBoundary = false;

    /**
     * Physical form of {@link #cwd}, filled once and reused for the instance's lifetime. Only
     * an <em>existing</em> workspace root is cached: a cold anchor would sit above {@code cwd}
     * and keep a stale lexical form, so if the root later materialised as a symbolic link the
     * namespace resolution would follow it from that stale form and silently re-anchor the
     * boundary onto the link's target. A cache that goes stale after the fact (workspace root
     * swapped or removed) can only make the candidate and the namespace root disagree, which
     * fails closed. When {@code cwd} does not exist, every guarded call resolves from scratch
     * until it does; a root that materialises as a link is then followed the same way as a
     * pre-existing path alias (Windows 8.3 short names, macOS {@code /var} vs
     * {@code /private/var}), which is operator-level, outside tenant reach.
     */
    private volatile Path physicalCwdCache;

    /**
     * Per-path locks for the read-modify-write cycle inside {@link #edit}.
     * Keyed by the absolute, normalized path string so that two callers operating on
     * the same file (even with different input paths) always share the same lock.
     */
    private final ConcurrentHashMap<String, ReentrantLock> fileLocks = new ConcurrentHashMap<>();

    /**
     * Roots a caller may not reach from above; see {@link #excludeSubtree} and {@link
     * #refuseTraversal}. Kept under both spellings, because a link, a junction or an 8.3 short
     * name addresses the same root with a different one.
     */
    private final Set<GuardedSubtree> guardedSubtrees = ConcurrentHashMap.newKeySet();

    /** How much of a guarded root a caller loses. */
    private enum Bound {
        /** The root's content is gone too: content operations treat it as absent. */
        HIDDEN,
        /** Only the way in from an ancestor closes; the layer that owns it still reads inside. */
        REFUSED
    }

    /** A guarded root, as spelled and as resolved. */
    private record GuardedSubtree(Path path, Path realPath, Bound bound) {}

    /**
     * Same as {@link #LocalFilesystem(Path)} with {@link Path#of(String, String...) Path.of(path)}
     * after {@link String#strip()}. Pass {@code null} for the same CWD semantics as a {@code null}
     * {@link Path}. Blank strings are rejected.
     *
     * @param rootDir filesystem root as a path string, or {@code null} for process working directory
     */
    public LocalFilesystem(String rootDir) {
        this(rootDirFromString(rootDir), false, DEFAULT_MAX_FILE_SIZE_MB, null);
    }

    /**
     * Creates a abstract filesystem rooted at the given directory.
     *
     * @param rootDir root directory for all operations ({@code null} means CWD)
     */
    public LocalFilesystem(Path rootDir) {
        this(rootDir, false, DEFAULT_MAX_FILE_SIZE_MB, null);
    }

    /**
     * Creates a local filesystem with the default search file size limit.
     *
     * @param rootDir root directory for all operations ({@code null} means CWD)
     * @param virtualMode when true, all paths are anchored to rootDir and traversal is blocked
     */
    public LocalFilesystem(Path rootDir, boolean virtualMode) {
        this(rootDir, virtualMode, DEFAULT_MAX_FILE_SIZE_MB);
    }

    /**
     * Creates a abstract filesystem with explicit configuration.
     *
     * @param rootDir root directory for all operations ({@code null} means CWD)
     * @param virtualMode when true, all paths are anchored to rootDir and traversal is blocked
     * @param maxFileSizeMb maximum file size in megabytes for search operations
     */
    public LocalFilesystem(Path rootDir, boolean virtualMode, int maxFileSizeMb) {
        this(rootDir, virtualMode, maxFileSizeMb, null);
    }

    /**
     * Same as {@link #LocalFilesystem(Path, boolean, int)} with a path string; see
     * {@link #LocalFilesystem(String)} for {@code null} / blank rules.
     */
    public LocalFilesystem(String rootDir, boolean virtualMode, int maxFileSizeMb) {
        this(rootDirFromString(rootDir), virtualMode, maxFileSizeMb, null);
    }

    /**
     * Legacy constructor: maps {@code virtualMode} to {@link LocalFsMode#SANDBOXED} or
     * {@link LocalFsMode#UNRESTRICTED} and uses an empty {@link PathPolicy}. Prefer the
     * mode-aware constructor below when you need {@link LocalFsMode#ROOTED}.
     *
     * @param rootDir root directory for all operations ({@code null} means CWD)
     * @param virtualMode when true, all paths are anchored to rootDir and traversal is blocked
     * @param maxFileSizeMb maximum file size in megabytes for search operations
     * @param namespaceFactory optional namespace factory for path scoping ({@code null} for none)
     */
    public LocalFilesystem(
            Path rootDir,
            boolean virtualMode,
            int maxFileSizeMb,
            NamespaceFactory namespaceFactory) {
        this(
                rootDir,
                virtualMode ? LocalFsMode.SANDBOXED : LocalFsMode.UNRESTRICTED,
                null,
                maxFileSizeMb,
                namespaceFactory);
    }

    /**
     * Same as {@link #LocalFilesystem(Path, boolean, int, NamespaceFactory)} with a path string;
     * see {@link #LocalFilesystem(String)} for {@code null} / blank rules.
     */
    public LocalFilesystem(
            String rootDir,
            boolean virtualMode,
            int maxFileSizeMb,
            NamespaceFactory namespaceFactory) {
        this(rootDirFromString(rootDir), virtualMode, maxFileSizeMb, namespaceFactory);
    }

    /**
     * Creates a filesystem with explicit mode and path policy.
     *
     * <p>The {@code mode} controls how the agent's absolute paths are validated; see
     * {@link LocalFsMode} for the three options. In {@link LocalFsMode#ROOTED} mode, an absolute
     * path is accepted only when it falls under one of the {@code pathPolicy} roots or under
     * {@code rootDir} itself; in {@link LocalFsMode#SANDBOXED} every path is anchored to
     * {@code rootDir}; in {@link LocalFsMode#UNRESTRICTED} absolute paths pass through unchanged.
     *
     * @param rootDir root directory for relative paths ({@code null} means CWD)
     * @param mode path-resolution policy ({@code null} defaults to {@link LocalFsMode#UNRESTRICTED})
     * @param pathPolicy allow-list for {@link LocalFsMode#ROOTED}; ignored otherwise
     *     ({@code null} treated as empty)
     * @param maxFileSizeMb maximum file size in megabytes for search operations
     * @param namespaceFactory optional namespace factory for path scoping ({@code null} for none)
     */
    public LocalFilesystem(
            Path rootDir,
            LocalFsMode mode,
            PathPolicy pathPolicy,
            int maxFileSizeMb,
            NamespaceFactory namespaceFactory) {
        this.cwd =
                rootDir != null
                        ? rootDir.toAbsolutePath().normalize()
                        : Path.of("").toAbsolutePath();
        this.mode = mode != null ? mode : LocalFsMode.UNRESTRICTED;
        this.pathPolicy = pathPolicy != null ? pathPolicy : PathPolicy.empty();
        this.maxFileSizeBytes = (long) maxFileSizeMb * 1024 * 1024;
        this.namespaceFactory = namespaceFactory;
    }

    /**
     * Converts a root path string to {@link Path}. {@code null} yields {@code null} (CWD). Non-null
     * values must be non-blank after {@link String#strip()}.
     */
    static Path rootDirFromString(String rootDir) {
        if (rootDir == null) {
            return null;
        }
        String trimmed = rootDir.strip();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("root directory path must not be blank");
        }
        return Path.of(trimmed);
    }

    /**
     * Returns the root directory for this filesystem.
     */
    public Path getCwd() {
        return cwd;
    }

    /** Returns the active path-resolution mode. */
    public LocalFsMode getMode() {
        return mode;
    }

    /**
     * Returns the configured path policy. Empty when {@link #getMode()} is not
     * {@link LocalFsMode#ROOTED}; even with an empty policy, {@link LocalFsMode#ROOTED} still
     * implicitly accepts paths under {@link #getCwd()}.
     */
    public PathPolicy getPathPolicy() {
        return pathPolicy;
    }

    /**
     * Restricts paths to the caller's own namespace directory in
     * {@link LocalFsMode#ROOTED} mode.
     *
     * <p>The namespace factory scopes <em>relative</em> keys by prepending the namespace prefix
     * (e.g. {@code sessionId}), but other key forms bypass that prefix: absolute keys pass
     * through untouched, and the leading-slash virtual form ({@code /foo}) resolves against the
     * workspace root — so with a per-session namespace any session could address another
     * session's directory under the shared workspace root. When the boundary is enabled, every
     * key that resolves under {@link #getCwd() cwd} must resolve under {@code cwd/<namespace>}
     * to be accepted; anything else is rejected with a {@link SecurityException}. Paths under
     * the {@link PathPolicy} roots that lie outside {@link #getCwd() cwd} (e.g. the read-only
     * project layer) are unaffected, and with no namespace active (AGENT/GLOBAL scope, or
     * missing user/session identifiers) the check is a no-op.
     *
     * <p>The check runs on the physical location of the path, with symbolic links resolved: a
     * link planted inside the own namespace that leads to a sibling namespace or a shared
     * directory is rejected like a direct path, and casing is normalized on case-insensitive
     * hosts. The namespace root is resolved the same way, so the comparison stays consistent
     * when the workspace root does not exist yet or is reached through a path alias (Windows
     * 8.3 short names, macOS {@code /var} vs {@code /private/var}). Namespace directories
     * themselves are framework-managed and never links, so a link swapped in for one of them is
     * rejected outright rather than re-anchoring the boundary to its target. This adds a small
     * amount of filesystem I/O per resolved path while the boundary is active. Two limitations
     * remain: the check runs before the file operation, so a component swapped in between
     * (TOCTOU) is not covered; and the boundary is a filesystem-API control only — the
     * shell-bearing variant runs {@code execute()} commands without filtering, so
     * configurations that expose the shell rely on the sandbox layer, not on this check.
     * Likewise, a workspace root that materialises as a symbolic link after deployment anchors
     * the boundary at its target, the same way as a pre-existing path alias — an operator-level
     * concern outside tenant reach.
     *
     * <p>Must be configured before the filesystem is exposed to agent calls.
     *
     * @param enabled whether the namespace boundary is enforced
     * @return this filesystem
     */
    public LocalFilesystem namespaceBoundary(boolean enabled) {
        this.namespaceBoundary = enabled;
        return this;
    }

    @Override
    public Optional<FileInfo> stat(RuntimeContext runtimeContext, String path) {
        Path resolved;
        try {
            resolved = resolvePath(runtimeContext, path);
        } catch (SecurityException invisible) {
            return Optional.empty();
        }
        if (isHiddenFromCaller(resolved)) {
            return Optional.empty();
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(resolved, BasicFileAttributes.class);
            String entryPath = resolveEntryPath(runtimeContext, resolved);
            return Optional.of(
                    attrs.isDirectory()
                            ? FileInfo.ofDir(entryPath + "/", attrs.lastModifiedTime().toMillis())
                            : FileInfo.ofFile(
                                    entryPath, attrs.size(), attrs.lastModifiedTime().toMillis()));
        } catch (IOException absent) {
            return Optional.empty();
        }
    }

    @Override
    public LsResult ls(RuntimeContext runtimeContext, String path) {
        Path dirPath = resolvePath(runtimeContext, path);
        if (isWalkClosed(runtimeContext, dirPath)) {
            return LsResult.success(List.of());
        }
        if (!Files.exists(dirPath)) {
            // A caller with no directory yet has an empty root, not a broken one.
            return path == null || path.isBlank()
                    ? LsResult.success(List.of())
                    : LsResult.fail("Path does not exist: " + path);
        }
        if (!Files.isDirectory(dirPath)) {
            return LsResult.fail("Not a directory: " + path);
        }

        List<FileInfo> results = new ArrayList<>();
        WalkScope scope = new WalkScope(runtimeContext, dirPath);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dirPath)) {
            for (Path entry : ds) {
                // readAttributes() below follows links, so the link flag comes from the entry.
                if (scope.skips(entry, Files.isSymbolicLink(entry))) {
                    continue;
                }
                try {
                    BasicFileAttributes attrs =
                            Files.readAttributes(entry, BasicFileAttributes.class);
                    String entryPath = resolveEntryPath(runtimeContext, entry);
                    String modifiedAt =
                            Instant.ofEpochMilli(attrs.lastModifiedTime().toMillis()).toString();

                    if (attrs.isDirectory()) {
                        results.add(FileInfo.ofDir(entryPath + "/", modifiedAt));
                    } else {
                        results.add(FileInfo.ofFile(entryPath, attrs.size(), modifiedAt));
                    }
                } catch (IOException e) {
                    log.debug("Skipping unreadable entry: {}", entry);
                }
            }
        } catch (IOException e) {
            log.warn("ls failed for {}: {}", path, e.getMessage());
        }

        results.sort(Comparator.comparing(FileInfo::path));
        return LsResult.success(results);
    }

    @Override
    public ReadResult read(RuntimeContext runtimeContext, String filePath, int offset, int limit) {
        Path resolved = resolvePath(runtimeContext, filePath);
        if (isHiddenFromCaller(resolved)) {
            return ReadResult.fail("File '" + filePath + "' not found");
        }

        if (!Files.exists(resolved) || !Files.isRegularFile(resolved)) {
            return ReadResult.fail("File '" + filePath + "' not found");
        }

        try {
            if (!"text".equals(FilesystemUtils.getFileType(filePath))) {
                byte[] raw = Files.readAllBytes(resolved);
                String encoded = Base64.getEncoder().encodeToString(raw);
                return ReadResult.success(new FileData(encoded, "base64"));
            }

            String content = Files.readString(resolved, StandardCharsets.UTF_8);

            if (content.isEmpty() || content.isBlank()) {
                return ReadResult.success(
                        new FileData(
                                "System reminder: File exists but has empty contents", "utf-8"));
            }

            String[] lines = content.split("\n", -1);
            int startIdx = Math.max(0, offset);
            int endIdx = limit > 0 ? Math.min(startIdx + limit, lines.length) : lines.length;

            if (startIdx >= lines.length) {
                return ReadResult.fail(
                        "Line offset "
                                + offset
                                + " exceeds file length ("
                                + lines.length
                                + " lines)");
            }

            StringBuilder sb = new StringBuilder();
            for (int i = startIdx; i < endIdx; i++) {
                if (i > startIdx) {
                    sb.append('\n');
                }
                sb.append(lines[i]);
            }
            return ReadResult.success(new FileData(sb.toString(), "utf-8"));

        } catch (IOException e) {
            return ReadResult.fail("Error reading file '" + filePath + "': " + e.getMessage());
        }
    }

    @Override
    public WriteResult write(RuntimeContext runtimeContext, String filePath, String content) {
        Path resolved = resolvePath(runtimeContext, filePath);
        if (isHiddenFromCaller(resolved)) {
            return WriteResult.fail("Cannot write to '" + filePath + "': no such directory");
        }

        if (Files.exists(resolved)) {
            return WriteResult.alreadyExists(filePath);
        }

        try {
            if (resolved.getParent() != null) {
                Files.createDirectories(resolved.getParent());
            }
            Files.writeString(
                    resolved, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            return WriteResult.ok(filePath);
        } catch (FileAlreadyExistsException e) {
            return WriteResult.alreadyExists(filePath);
        } catch (IOException e) {
            return WriteResult.fail("Error writing file '" + filePath + "': " + e.getMessage());
        }
    }

    @Override
    public EditResult edit(
            RuntimeContext runtimeContext,
            String filePath,
            String oldString,
            String newString,
            boolean replaceAll) {
        EditResult invalid = FilesystemUtils.validateEditArguments(oldString, newString);
        if (invalid != null) {
            return invalid;
        }

        Path resolved = resolvePath(runtimeContext, filePath);
        if (isHiddenFromCaller(resolved)) {
            return EditResult.fail("Error: File '" + filePath + "' not found");
        }

        if (!Files.exists(resolved) || !Files.isRegularFile(resolved)) {
            return EditResult.fail("Error: File '" + filePath + "' not found");
        }

        // Serialize concurrent edits to the same file to prevent lost-update races.
        String lockKey = resolved.toAbsolutePath().normalize().toString();
        ReentrantLock lock = fileLocks.computeIfAbsent(lockKey, k -> new ReentrantLock());
        lock.lock();
        try {
            // Line-ending normalization lives in FilesystemUtils.stringReplacement so every
            // filesystem agrees on LF semantics; the content is written back accordingly.
            String content = Files.readString(resolved, StandardCharsets.UTF_8);

            FilesystemUtils.ReplacementResult result =
                    FilesystemUtils.stringReplacement(content, oldString, newString, replaceAll);

            if (!result.isSuccess()) {
                return EditResult.fail(result.error());
            }

            String newContent = result.content();
            int occurrences = result.occurrences();

            Files.writeString(resolved, newContent, StandardCharsets.UTF_8);
            return EditResult.ok(filePath, occurrences);
        } catch (IOException e) {
            return EditResult.fail("Error editing file '" + filePath + "': " + e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public GrepResult grep(
            RuntimeContext runtimeContext, String pattern, String path, String glob) {
        Path basePath;
        try {
            basePath = resolvePath(runtimeContext, path != null ? path : ".");
        } catch (SecurityException e) {
            return GrepResult.success(List.of());
        }

        if (!Files.exists(basePath)) {
            return GrepResult.success(List.of());
        }
        if (isWalkClosed(runtimeContext, basePath)) {
            return GrepResult.success(List.of());
        }

        List<GrepMatch> matches = ripgrepSearch(runtimeContext, pattern, basePath, glob);
        if (matches == null) {
            matches = javaSearch(runtimeContext, pattern, basePath, glob);
        }
        return GrepResult.success(matches);
    }

    @Override
    public GlobResult glob(RuntimeContext runtimeContext, String pattern, String path) {
        String effectivePattern = pattern;
        if (effectivePattern.startsWith("/")) {
            effectivePattern = effectivePattern.substring(1);
        }

        Path searchPath;
        if ("/".equals(path) || path == null) {
            searchPath = hasNamespace(runtimeContext) ? resolvePath(runtimeContext, ".") : cwd;
        } else {
            searchPath = resolvePath(runtimeContext, path);
        }

        if (!Files.exists(searchPath) || !Files.isDirectory(searchPath)) {
            return GlobResult.success(List.of());
        }
        if (isWalkClosed(runtimeContext, searchPath)) {
            return GlobResult.success(List.of());
        }

        String globExpr =
                effectivePattern.startsWith("**") ? effectivePattern : "**/" + effectivePattern;
        FileSystem fs = FileSystems.getDefault();
        PathMatcher matcher = fs.getPathMatcher("glob:" + globExpr);
        // Java's PathMatcher requires at least one separator for `**/<x>`, so depth-1 files
        // never satisfy patterns like `**/*`. Strip the leading `**/` so the direct matcher
        // catches files at the search root too.
        String directExpr;
        if (effectivePattern.startsWith("**/")) {
            directExpr = effectivePattern.substring(3);
        } else if (effectivePattern.equals("**")) {
            directExpr = "*";
        } else {
            directExpr = effectivePattern;
        }
        PathMatcher directMatcher = fs.getPathMatcher("glob:" + directExpr);

        List<FileInfo> results = new ArrayList<>();
        WalkScope scope = new WalkScope(runtimeContext, searchPath);
        try {
            Files.walkFileTree(
                    searchPath,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(
                                Path dir, BasicFileAttributes attrs) {
                            return scope.skips(dir, attrs.isSymbolicLink())
                                    ? FileVisitResult.SKIP_SUBTREE
                                    : FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (scope.skips(file, attrs.isSymbolicLink())) {
                                return FileVisitResult.CONTINUE;
                            }
                            Path rel = searchPath.relativize(file);
                            if (matcher.matches(rel) || directMatcher.matches(rel)) {
                                String filePath = resolveEntryPath(runtimeContext, file);
                                String modifiedAt =
                                        Instant.ofEpochMilli(attrs.lastModifiedTime().toMillis())
                                                .toString();
                                results.add(FileInfo.ofFile(filePath, attrs.size(), modifiedAt));
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) {
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException e) {
            log.warn("glob failed for {}: {}", pattern, e.getMessage());
        }

        results.sort(Comparator.comparing(FileInfo::path));
        return GlobResult.success(results);
    }

    @Override
    public FileUploadResponse uploadFile(
            RuntimeContext runtimeContext, String path, InputStream content, long contentLength) {
        Path resolved;
        try {
            resolved = resolvePath(runtimeContext, path);
            if (isHiddenFromCaller(resolved)) {
                return FileUploadResponse.fail(path, "path not found");
            }
        } catch (SecurityException | IllegalArgumentException e) {
            return FileUploadResponse.fail(path, "permission_denied");
        }
        FilesystemUtils.validateUpload(content, contentLength);
        try {
            if (resolved.getParent() != null) {
                Files.createDirectories(resolved.getParent());
            }
            try (OutputStream output = Files.newOutputStream(resolved)) {
                FilesystemUtils.copyExactly(content, output, contentLength);
            }
            return FileUploadResponse.success(path);
        } catch (IOException e) {
            return FileUploadResponse.fail(path, FilesystemUtils.transferErrorMessage(e));
        } catch (SecurityException e) {
            return FileUploadResponse.fail(path, "permission_denied");
        }
    }

    @Override
    public List<FileUploadResponse> uploadFiles(
            RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files) {
        List<FileUploadResponse> responses = new ArrayList<>();
        for (Map.Entry<String, byte[]> entry : files) {
            String filePath = entry.getKey();
            byte[] content = entry.getValue();
            try {
                Path resolved = resolvePath(runtimeContext, filePath);
                if (isHiddenFromCaller(resolved)) {
                    responses.add(FileUploadResponse.fail(filePath, "path not found"));
                    continue;
                }
                if (resolved.getParent() != null) {
                    Files.createDirectories(resolved.getParent());
                }
                Files.write(resolved, content);
                responses.add(FileUploadResponse.success(filePath));
            } catch (IOException e) {
                responses.add(FileUploadResponse.fail(filePath, e.getMessage()));
            } catch (SecurityException | IllegalArgumentException e) {
                responses.add(FileUploadResponse.fail(filePath, "permission_denied"));
            }
        }
        return responses;
    }

    @Override
    public FileDownloadResponse downloadFile(
            RuntimeContext runtimeContext, String path, OutputStream sink) {
        Path resolved;
        try {
            resolved = resolvePath(runtimeContext, path);
        } catch (SecurityException e) {
            return FileDownloadResponse.fail(path, "permission_denied");
        }
        Objects.requireNonNull(sink, "File output stream must not be null");
        try {
            if (isHiddenFromCaller(resolved) || !Files.exists(resolved)) {
                return FileDownloadResponse.fail(path, "file_not_found");
            }
            if (Files.isDirectory(resolved)) {
                return FileDownloadResponse.fail(path, "is_directory");
            }
            try (InputStream input = Files.newInputStream(resolved)) {
                input.transferTo(sink);
            }
            return FileDownloadResponse.success(path);
        } catch (IOException e) {
            return FileDownloadResponse.fail(path, FilesystemUtils.transferErrorMessage(e));
        } catch (SecurityException e) {
            return FileDownloadResponse.fail(path, "permission_denied");
        }
    }

    @Override
    public List<FileDownloadResponse> downloadFiles(
            RuntimeContext runtimeContext, List<String> paths) {
        List<FileDownloadResponse> responses = new ArrayList<>();
        for (String filePath : paths) {
            try {
                Path resolved = resolvePath(runtimeContext, filePath);
                if (isHiddenFromCaller(resolved) || !Files.exists(resolved)) {
                    responses.add(FileDownloadResponse.fail(filePath, "file_not_found"));
                    continue;
                }
                if (Files.isDirectory(resolved)) {
                    responses.add(FileDownloadResponse.fail(filePath, "is_directory"));
                    continue;
                }
                byte[] content = Files.readAllBytes(resolved);
                responses.add(FileDownloadResponse.success(filePath, content));
            } catch (IOException e) {
                responses.add(FileDownloadResponse.fail(filePath, e.getMessage()));
            } catch (SecurityException e) {
                responses.add(FileDownloadResponse.fail(filePath, "permission_denied"));
            }
        }
        return responses;
    }

    @Override
    public WriteResult delete(RuntimeContext runtimeContext, String path) {
        AbstractFilesystem.validatePath(path);
        Path resolved = resolvePath(runtimeContext, path);
        // A hidden path does not exist here; deleting a link drops the entry, not its target.
        boolean link = Files.isSymbolicLink(resolved);
        if ((!unlinkable(resolved, link) && isHiddenFromCaller(resolved))
                || !Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) {
            return WriteResult.ok(path); // idempotent
        }
        if (!link && Files.isDirectory(resolved) && containsGuardedSubtree(resolved)) {
            return WriteResult.fail("Cannot delete '" + path + "': the directory is not empty");
        }
        try {
            if (!link && Files.isDirectory(resolved)) {
                try (Stream<Path> walk = Files.walk(resolved)) {
                    walk.sorted(Comparator.reverseOrder())
                            .forEach(
                                    p -> {
                                        try {
                                            Files.delete(p);
                                        } catch (IOException e) {
                                            log.warn("Failed to delete {}: {}", p, e.getMessage());
                                        }
                                    });
                }
            } else {
                Files.delete(resolved);
            }
            return WriteResult.ok(path);
        } catch (IOException e) {
            return WriteResult.fail("Error deleting '" + path + "': " + e.getMessage());
        }
    }

    @Override
    public WriteResult move(RuntimeContext runtimeContext, String fromPath, String toPath) {
        AbstractFilesystem.validatePath(fromPath);
        AbstractFilesystem.validatePath(toPath);
        Path from = resolvePath(runtimeContext, fromPath);
        Path to = resolvePath(runtimeContext, toPath);
        // Moving a link moves the entry, not the hidden target.
        if ((!unlinkable(from, Files.isSymbolicLink(from)) && isHiddenFromCaller(from))
                || !Files.exists(from)) {
            return WriteResult.fail("Source does not exist: " + fromPath);
        }
        if (isHiddenFromCaller(to)) {
            return WriteResult.fail("Destination not found: " + toPath);
        }
        // A link moves its own entry, so the subtree it points at never comes along.
        if (Files.isDirectory(from, LinkOption.NOFOLLOW_LINKS) && containsGuardedSubtree(from)) {
            return WriteResult.fail("Cannot move '" + fromPath + "': the directory is not empty");
        }
        try {
            if (to.getParent() != null) {
                Files.createDirectories(to.getParent());
            }
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
            return WriteResult.ok(toPath);
        } catch (IOException e) {
            return WriteResult.fail(
                    "Error moving '" + fromPath + "' to '" + toPath + "': " + e.getMessage());
        }
    }

    @Override
    public boolean exists(RuntimeContext runtimeContext, String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        try {
            Path resolved = resolvePath(runtimeContext, path);
            return !isHiddenFromCaller(resolved) && Files.exists(resolved);
        } catch (SecurityException e) {
            return false;
        }
    }

    // ==================== Path resolution ====================

    protected NamespaceFactory getNamespaceFactory() {
        return namespaceFactory;
    }

    /**
     * Returns the configured path namespace as an immutable snapshot.
     *
     * @param rc call identity; null is treated as an empty context
     * @return namespace segments, or an empty list for a shared root
     */
    public List<String> storageNamespace(RuntimeContext rc) {
        NamespaceFactory factory = namespaceFactory;
        List<String> namespace =
                factory == null
                        ? List.of()
                        : factory.getNamespace(rc != null ? rc : RuntimeContext.empty());
        return namespace == null ? List.of() : List.copyOf(namespace);
    }

    @Override
    public io.agentscope.core.journal.AtomicJournalStorage journalStorage(RuntimeContext rc) {
        return new io.agentscope.harness.agent.journal.LocalJournalStorage(
                resolvePath(rc, ".").resolve(".agentscope-runtime"));
    }

    /**
     * Hides a subtree: enumeration skips it and every content operation treats it as absent,
     * including through a link into it. Call it before the instance is handed to callers.
     *
     * @param root absolute root to hide; relative and {@code null} roots are ignored
     * @return this filesystem, for chaining
     */
    public LocalFilesystem excludeSubtree(Path root) {
        return guard(root, Bound.HIDDEN);
    }

    /**
     * Refuses recursive reads and writes that would traverse into this subtree from above it,
     * without hiding the subtree's own content. Use it on a layer that owns the subtree, where
     * {@link #excludeSubtree} would hide everything the layer is for. Call it before the
     * instance is handed to callers.
     *
     * @param root absolute root that may not be reached from an ancestor; relative and
     *     {@code null} roots are ignored
     * @return this filesystem, for chaining
     */
    public LocalFilesystem refuseTraversal(Path root) {
        return guard(root, Bound.REFUSED);
    }

    private LocalFilesystem guard(Path root, Bound bound) {
        if (root != null && root.isAbsolute()) {
            Path normalized = root.normalize();
            Path real = realPath(normalized);
            guardedSubtrees.add(
                    new GuardedSubtree(normalized, real != null ? real : normalized, bound));
        }
        return this;
    }

    /**
     * True when dropping this link entry touches no target and no hidden directory: the link
     * itself has to sit outside every hidden root, or it is part of that subtree's content.
     */
    private boolean unlinkable(Path path, boolean isLink) {
        if (!isLink) {
            return false;
        }
        Path parent = path.getParent();
        return parent != null && !isHiddenFromCaller(parent);
    }

    /**
     * A walk root, resolved once. Entries below it compare positions without touching the disk
     * again, and an entry that only reaches a guarded root through an alias is recognised at any
     * depth instead of by the file name it happens to keep.
     */
    private final class WalkScope {

        private final Path spelled;
        private final Path physical;

        /** Physical root of the caller's own namespace, or {@code null} without isolation. */
        private final Path namespaceRoot;

        /** Physical root of this layer, compared against to tell its own content from the rest. */
        private final Path layerRoot;

        WalkScope(RuntimeContext runtimeContext, Path root) {
            this.spelled = root.toAbsolutePath().normalize();
            this.physical = guardedSubtrees.isEmpty() ? null : realPath(this.spelled);
            this.layerRoot = namespaceBoundary ? physicalCwd() : null;
            this.namespaceRoot = ownNamespaceRoot(runtimeContext);
        }

        /**
         * True for an entry this walk must neither list nor descend into: inside a hidden root by
         * either spelling, the way into a refused root from above it, or a link into a hidden root.
         */
        boolean skips(Path entry, boolean isLink) {
            if (entry == null) {
                return false;
            }
            Path absolute = entry.toAbsolutePath().normalize();
            if (escapesOwnNamespace(absolute)) {
                // A junction, a link or a bind mount is not a symbolic link, so it passes the
                // link flag below; its position is what says it left the caller's namespace.
                return true;
            }
            if (guardedSubtrees.isEmpty()) {
                return false;
            }
            Path position = positionOf(absolute);
            for (GuardedSubtree root : guardedSubtrees) {
                boolean spelledInside = absolute.startsWith(root.path());
                boolean positionInside = position != null && position.startsWith(root.realPath());
                if (root.bound() == Bound.HIDDEN) {
                    // A hidden root is gone for the caller whichever way it is reached.
                    if (spelledInside || positionInside) {
                        return true;
                    }
                } else if (!owns(root)
                        && ((absolute.equals(root.path()) && !absolute.equals(spelled))
                                || (!spelledInside && positionInside))) {
                    // A refused root closes the way in from above, for every layer that is not
                    // rooted in it -- including a walk that spells the way in through an alias.
                    return true;
                }
            }
            return isLink && isHiddenFromCaller(absolute);
        }

        /**
         * True when this layer's own root is {@code root}: the layer that lives in the subtree is
         * the one allowed to walk it, wherever inside it the walk starts.
         */
        private boolean owns(GuardedSubtree root) {
            Path own = physicalCwd();
            return own != null && own.equals(root.realPath());
        }

        /**
         * True for a directory that sits inside this layer yet outside the caller's namespace.
         * Entries only reach such a place through a link of some kind, and a walk that descends
         * into one lists a sibling's files even though reading them is refused.
         */
        private boolean escapesOwnNamespace(Path absolute) {
            if (namespaceRoot == null || layerRoot == null) {
                return false;
            }
            if (!Files.isDirectory(absolute)) {
                return false;
            }
            Path position = realPath(absolute);
            return position != null
                    && position.isAbsolute()
                    && position.startsWith(layerRoot)
                    && !position.startsWith(namespaceRoot);
        }

        /**
         * Where {@code absolute} lands on disk: derived from the walk root when the entry sits
         * below it, resolved on its own otherwise.
         */
        private Path positionOf(Path absolute) {
            if (physical == null) {
                return null;
            }
            if (absolute.startsWith(spelled)) {
                return physical.resolve(spelled.relativize(absolute));
            }
            return realPath(absolute);
        }
    }

    /**
     * True when a walk rooted at {@code path} must not happen at all: the root is hidden, or it is
     * reached from above a root this layer refuses. Answering empty keeps a shelled-out search
     * from looking into a subtree the walk would have skipped entry by entry.
     */
    private boolean isWalkClosed(RuntimeContext runtimeContext, Path path) {
        return (!guardedSubtrees.isEmpty() || ownNamespaceRoot(runtimeContext) != null)
                && new WalkScope(runtimeContext, path).skips(path, Files.isSymbolicLink(path));
    }

    /**
     * Physical root of the caller's own namespace directory, or {@code null} when this layer has
     * no boundary, no namespaces, or no location for them. The directory may not exist yet: a
     * caller that has not written anything still has a root.
     */
    private Path ownNamespaceRoot(RuntimeContext runtimeContext) {
        if (!namespaceBoundary || namespaceFactory == null) {
            return null;
        }
        List<String> namespace = namespaceFactory.getNamespace(runtimeContext);
        if (namespace == null || namespace.isEmpty()) {
            return null;
        }
        Path dir = physicalCwd();
        for (String segment : namespace) {
            dir = dir.resolve(segment);
        }
        Path physical = realPath(dir);
        return physical != null && physical.isAbsolute() ? physical : null;
    }

    /** Hidden: lexically inside a hidden root, or resolving into one through a link. */
    protected boolean isHiddenFromCaller(Path path) {
        return isHiddenFromCaller(path, null);
    }

    /** Same answer, resolving each directory once per search rather than once per hit. */
    private boolean isHiddenFromCaller(Path path, Map<Path, Path> resolvedDirs) {
        if (path == null) {
            return false;
        }
        Path absolute = path.toAbsolutePath().normalize();
        if (isSpelledInsideHiddenRoot(absolute)) {
            return true;
        }
        if (!hasBound(Bound.HIDDEN)) {
            return false;
        }
        Path parent = absolute.getParent();
        Path real =
                resolvedDirs == null || parent == null
                        ? realPath(absolute)
                        : resolveCached(resolvedDirs, parent, absolute);
        return real != null
                && guardedSubtrees.stream()
                        .anyMatch(
                                root ->
                                        root.bound() == Bound.HIDDEN
                                                && real.startsWith(root.realPath()));
    }

    private static Path resolveCached(Map<Path, Path> resolvedDirs, Path parent, Path path) {
        Path realParent = resolvedDirs.get(parent);
        if (realParent == null) {
            realParent = realPath(parent);
            resolvedDirs.put(parent, realParent);
        }
        return realParent == null ? realPath(path) : realParent.resolve(path.getFileName());
    }

    /**
     * Resolves through the nearest existing ancestor, so a file that does not exist yet still
     * resolves through a linked directory. {@code null} if nothing along it resolves.
     */
    private static Path realPath(Path path) {
        return FilesystemUtils.physicalPath(path);
    }

    /** True when the normalized {@code absolute} is spelled inside a hidden root. */
    private boolean isSpelledInsideHiddenRoot(Path absolute) {
        if (guardedSubtrees.isEmpty()) {
            return false;
        }
        return guardedSubtrees.stream()
                .anyMatch(root -> root.bound() == Bound.HIDDEN && absolute.startsWith(root.path()));
    }

    /** True when a recursive write on {@code path} would include a guarded root. */
    private boolean containsGuardedSubtree(Path path) {
        if (path == null || guardedSubtrees.isEmpty()) {
            return false;
        }
        Path absolute = path.toAbsolutePath().normalize();
        Path real = realPath(path);
        return guardedSubtrees.stream()
                .anyMatch(
                        root ->
                                root.path().startsWith(absolute)
                                        || (real != null && root.realPath().startsWith(real)));
    }

    private boolean hasBound(Bound bound) {
        return guardedSubtrees.stream().anyMatch(root -> root.bound() == bound);
    }

    protected Path resolvePath(RuntimeContext rc, String key) {
        if (key != null
                && java.util.Arrays.stream(key.replace('\\', '/').split("/"))
                        .anyMatch(".agentscope-runtime"::equalsIgnoreCase))
            throw new SecurityException("Session journal is reserved for the runtime");
        // A blank key is the caller's own root, not the shared workspace root it used to reach.
        String effectiveKey = applyNamespacePrefix(rc, (key == null || key.isBlank()) ? "." : key);
        if (effectiveKey == null || effectiveKey.isBlank()) {
            return cwd;
        }

        return switch (mode) {
            case SANDBOXED -> resolveSandboxed(effectiveKey);
            case ROOTED -> resolveRooted(rc, effectiveKey);
            case UNRESTRICTED -> resolveUnrestricted(effectiveKey);
        };
    }

    private Path resolveSandboxed(String effectiveKey) {
        String vpath = effectiveKey.startsWith("/") ? effectiveKey : "/" + effectiveKey;
        if (vpath.contains("..") || vpath.startsWith("~")) {
            throw new SecurityException("Path traversal not allowed");
        }
        // Strip Windows drive prefix ("C:\" / "C:/") so absolute Windows paths get re-rooted
        // under the sandbox the same way Unix absolute paths do; no-op on Unix input.
        Path full = cwd.resolve(stripWindowsDrive(vpath.substring(1))).normalize();
        if (!full.startsWith(cwd)) {
            throw new SecurityException("Path " + full + " outside root directory: " + cwd);
        }
        return full;
    }

    private static String stripWindowsDrive(String key) {
        if (key.length() >= 3
                && Character.isLetter(key.charAt(0))
                && key.charAt(1) == ':'
                && (key.charAt(2) == '\\' || key.charAt(2) == '/')) {
            return key.substring(3);
        }
        return key;
    }

    private Path resolveRooted(RuntimeContext rc, String effectiveKey) {
        AbstractFilesystem.validatePath(effectiveKey);
        Path target = Path.of(effectiveKey);
        if (target.isAbsolute()) {
            Path normalized = target.normalize();
            if (normalized.startsWith(cwd)) {
                requireOwnNamespace(rc, normalized);
                return normalized;
            }
            // A link can spell a workspace path from outside the root, so compare positions too.
            // The policy check uses the caller's spelling: a physical path can differ from every
            // configured root on Windows, where a short-name spelling resolves to a long one, and
            // comparing that form against the policy roots fell through to the unconditional
            // policy branch below, skipping the namespace check entirely.
            if (namespaceBoundary && namespaceFactory != null) {
                Path physical = physicalPath(normalized);
                if (physical.isAbsolute()
                        && physical.startsWith(physicalCwd())
                        && pathPolicy.isAllowed(normalized)) {
                    requireOwnNamespace(rc, normalized);
                    return normalized;
                }
            }
            if (pathPolicy.isAllowed(normalized)) {
                return normalized;
            }
            if (Files.exists(normalized)) {
                throw rootAccessDenied(normalized);
            }
            if (!effectiveKey.startsWith("/")) {
                throw rootAccessDenied(normalized);
            }
        }

        if (effectiveKey.startsWith("/")) {
            // "/" resolves to the workspace root itself via Path.resolve(""), so the boundary
            // check below applies to it like any other virtual path.
            String stripped = effectiveKey.substring(1);
            if (stripped.startsWith("~")) {
                throw new SecurityException("Path traversal not allowed: " + effectiveKey);
            }
            Path full = cwd.resolve(stripped).normalize();
            if (!full.startsWith(cwd)) {
                throw new SecurityException("Path " + full + " outside root directory: " + cwd);
            }
            requireOwnNamespace(rc, full);
            return full;
        }

        Path full = cwd.resolve(target).normalize();
        if (!full.startsWith(cwd)) {
            throw new SecurityException("Path " + full + " outside root directory: " + cwd);
        }
        // Relative keys are namespace-prefixed into the own namespace, but a link inside it
        // could still lead out; the physical check applies to them like any other key form.
        requireOwnNamespace(rc, full);
        return full;
    }

    private SecurityException rootAccessDenied(Path normalized) {
        return new SecurityException(
                "Absolute path "
                        + normalized
                        + " is not within an allowed root. Filesystem root: "
                        + cwd
                        + "; additional roots: "
                        + pathPolicy.roots());
    }

    /**
     * Rejects paths that resolve under {@link #cwd} but outside the caller's own namespace
     * directory when {@link #namespaceBoundary} is enabled and a namespace is active.
     *
     * <p>Both sides of the comparison are resolved through {@link #physicalPath}: the candidate
     * to its on-disk location, and the namespace root to the on-disk location of
     * {@code cwd/<namespace>}. Sharing one resolution path keeps the two sides comparable even
     * when {@link #cwd} itself does not exist yet or is reached through an alias — Windows 8.3
     * short names ({@code RUNNER~1}), macOS {@code /var} vs {@code /private/var} — because both
     * then walk up to the same nearest existing ancestor and real-path it. Symbolic links are
     * followed (broken ones included, via their link target) and casing is normalized to the
     * on-disk form, so a link planted inside the own namespace cannot lead the check past the
     * boundary and case-insensitive hosts compare consistently. Namespace directories
     * themselves are framework-managed and never links, so a link swapped in for one of them is
     * rejected outright (fail closed) instead of re-anchoring the boundary to its target.
     * Relative keys do reach this check — they arrive namespace-prefixed from
     * {@link #applyNamespacePrefix}, but a link inside the own namespace could still lead out
     * of it, which the physical resolution catches. The check runs before the actual file
     * operation, so a component swapped in between (TOCTOU) is out of scope.
     */
    private void requireOwnNamespace(RuntimeContext rc, Path resolved) {
        if (!namespaceBoundary || namespaceFactory == null) {
            return;
        }
        List<String> ns = namespaceFactory.getNamespace(rc);
        if (ns == null || ns.isEmpty()) {
            return;
        }
        Path nsDir = physicalCwd();
        for (String segment : ns) {
            nsDir = nsDir.resolve(segment);
            if (Files.isSymbolicLink(nsDir)) {
                throw new SecurityException(
                        "Namespace directory "
                                + nsDir
                                + " has been replaced by a symbolic link; refusing access to "
                                + resolved);
            }
        }
        Path nsRoot = physicalPath(nsDir);
        Path physical = physicalPath(resolved);
        if (!physical.isAbsolute()) {
            // physicalPath only floors to a relative lexical path when the resolution failed
            // outright (e.g. an unresolvable link chain); say so instead of a confusing
            // namespace error.
            throw new SecurityException(
                    "Path "
                            + resolved
                            + " could not be resolved to a physical location on disk"
                            + " (unresolvable symbolic-link chain); refusing access.");
        }
        if (physical.startsWith(nsRoot)) {
            return;
        }
        throw new SecurityException(
                "Path "
                        + resolved
                        + " is outside the isolated namespace '"
                        + String.join("/", ns)
                        + "' of the workspace root "
                        + cwd
                        + ". Paths under the workspace root may only address paths inside "
                        + nsRoot
                        + "; use workspace-relative paths for shared content.");
    }

    /**
     * Returns the cached physical form of {@link #cwd}, filling the cache only once
     * {@code cwd} exists; see {@link #physicalCwdCache} for why a cold anchor is never cached.
     */
    private Path physicalCwd() {
        Path cached = physicalCwdCache;
        if (cached != null) {
            return cached;
        }
        Path resolved = physicalPath(cwd);
        if (Files.exists(cwd)) {
            physicalCwdCache = resolved;
        }
        return resolved;
    }

    /**
     * Returns the physical location of {@code path} on disk: symbolic links are followed and
     * casing matches the on-disk form, so comparisons against the result cannot be bypassed by
     * a link planted along the path and stay consistent on case-insensitive filesystems.
     *
     * <p>Components that do not exist yet cannot hide a link, so the nearest existing ancestor
     * is resolved and the remaining components are appended lexically. Broken links are
     * followed lexically through their target ({@link Files#readSymbolicLink}), so the
     * eventual location of an operation through such a link is what gets compared. When the
     * path cannot be fully resolved (a link chain longer than the iteration guard), the
     * lexical form is returned as a floor: no resolvable outside location can slip through,
     * and the subsequent file operation fails on its own for the unresolvable remainder.
     */
    private static Path physicalPath(Path path) {
        Path p = path.normalize();
        Path tail = null;
        for (int hops = 0; hops < 64; hops++) {
            try {
                Path real = p.toRealPath();
                return tail == null ? real : real.resolve(tail);
            } catch (IOException e) {
                Path link = linkTarget(p);
                if (link != null) {
                    p = link;
                    continue;
                }
                Path name = p.getFileName();
                if (name == null || p.getParent() == null) {
                    break;
                }
                tail = tail == null ? name : name.resolve(tail);
                p = p.getParent();
            }
        }
        return tail == null ? p : p.resolve(tail);
    }

    /**
     * Returns the absolute, normalized target of the symbolic link {@code p}, or {@code null}
     * when {@code p} is not a link or its target cannot be read.
     */
    private static Path linkTarget(Path p) {
        if (!Files.isSymbolicLink(p)) {
            return null;
        }
        try {
            Path target = Files.readSymbolicLink(p);
            Path parent = p.getParent();
            return (parent == null ? target : parent.resolve(target)).normalize();
        } catch (IOException e) {
            return null;
        }
    }

    private Path resolveUnrestricted(String effectiveKey) {
        Path target = Path.of(effectiveKey);
        if (target.isAbsolute()) {
            return target;
        }
        return cwd.resolve(target).normalize();
    }

    private String applyNamespacePrefix(RuntimeContext rc, String key) {
        if (namespaceFactory == null || key == null || key.isBlank()) {
            return key;
        }
        // Absolute paths identify specific host locations and must not be namespace-scoped.
        // Prepending a namespace prefix would turn them into relative paths, causing them to
        // resolve incorrectly under the workspace root (e.g. /abs/path → ns//abs/path).
        // On Windows, absolute paths start with a drive letter ("C:\") or UNC prefix ("\\"),
        // not "/", so we must check for those forms explicitly.
        if (isAbsolutePathString(key)) {
            return key;
        }
        List<String> ns = namespaceFactory.getNamespace(rc);
        if (ns == null || ns.isEmpty()) {
            return key;
        }
        String prefix = String.join("/", ns);
        return prefix + "/" + key;
    }

    /**
     * Returns {@code true} when {@code key} looks like an absolute path on any supported OS:
     * Unix ({@code /...}), Windows drive-letter ({@code C:\} or {@code C:/}), or Windows UNC
     * ({@code \\server\share}).
     */
    private static boolean isAbsolutePathString(String key) {
        if (key.startsWith("/")) {
            return true;
        }
        // Windows drive-letter: "X:\" or "X:/"
        if (key.length() >= 3
                && Character.isLetter(key.charAt(0))
                && key.charAt(1) == ':'
                && (key.charAt(2) == '\\' || key.charAt(2) == '/')) {
            return true;
        }
        // Windows UNC: "\\server\share"
        return key.startsWith("\\\\");
    }

    protected String toVirtualPath(Path path) {
        return "/"
                + path.toAbsolutePath()
                        .normalize()
                        .toString()
                        .substring(cwd.toString().length())
                        .replace('\\', '/')
                        .replaceFirst("^/+", "");
    }

    private boolean hasNamespace(RuntimeContext rc) {
        if (namespaceFactory == null) {
            return false;
        }
        List<String> ns = namespaceFactory.getNamespace(rc);
        return ns != null && !ns.isEmpty();
    }

    private String resolveEntryPath(RuntimeContext rc, Path entry) {
        if (mode == LocalFsMode.SANDBOXED) {
            return toVirtualPath(entry);
        }
        if (hasNamespace(rc)) {
            return stripNamespacePrefix(rc, entry);
        }
        return toCwdRelativePath(entry);
    }

    private String toCwdRelativePath(Path path) {
        return cwd.relativize(path.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    private String stripNamespacePrefix(RuntimeContext rc, Path absolutePath) {
        String relPath = toCwdRelativePath(absolutePath);
        String nsPrefix = String.join("/", namespaceFactory.getNamespace(rc));
        if (relPath.startsWith(nsPrefix + "/")) {
            return relPath.substring(nsPrefix.length() + 1);
        }
        return relPath;
    }

    // ==================== Grep implementations ====================

    /** {@code excluded} relative to {@code base}; {@code null} when it is not a descendant. */
    private static String relativeForGlob(Path base, Path excluded) {
        try {
            Path relative = base.toAbsolutePath().normalize().relativize(excluded);
            String value = relative.toString().replace('\\', '/');
            // First name, not the string: a directory literally named "..cache" is a descendant.
            return value.isEmpty() || relative.getName(0).toString().equals("..") ? null : value;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Excludes {@code root} from a ripgrep walk rooted at {@code base}, when it is below it. */
    private static void addGlobExclusion(List<String> cmd, Path base, Path root) {
        String relative = relativeForGlob(base, root);
        if (relative != null) {
            cmd.add("--glob");
            cmd.add("!" + escapeGlob(relative) + "/**");
        }
    }

    /** Escapes glob syntax so a directory name matches itself instead of a pattern. */
    private static String escapeGlob(String relativePath) {
        StringBuilder escaped = new StringBuilder(relativePath.length());
        for (char ch : relativePath.toCharArray()) {
            if (ch == '*' || ch == '?' || ch == '[' || ch == ']' || ch == '{' || ch == '}') {
                escaped.append('[').append(ch).append(']');
            } else {
                escaped.append(ch);
            }
        }
        return escaped.toString();
    }

    private List<GrepMatch> ripgrepSearch(
            RuntimeContext rc, String pattern, Path basePath, String includeGlob) {
        List<String> cmd = new ArrayList<>();
        cmd.add("rg");
        cmd.add("--json");
        cmd.add("-F");
        if (includeGlob != null && !includeGlob.isBlank()) {
            cmd.add("--glob");
            cmd.add(includeGlob);
        }
        // rg matches --glob against the working directory, not the search root, so both the
        // exclusions and the process directory are derived from the glob base.
        Path globBase = Files.isDirectory(basePath) ? basePath : basePath.getParent();
        if (globBase != null) {
            for (GuardedSubtree root : guardedSubtrees) {
                addGlobExclusion(cmd, globBase, root.path());
            }
            // A refused root can be reached through an alias, so it is excluded under its
            // physical spelling too while ripgrep still walks the spelled one.
            Path globBaseReal = realPath(globBase);
            if (globBaseReal != null) {
                for (GuardedSubtree root : guardedSubtrees) {
                    if (root.bound() == Bound.REFUSED) {
                        addGlobExclusion(cmd, globBaseReal, root.realPath());
                    }
                }
            }
        }
        cmd.add("--");
        cmd.add(pattern);
        cmd.add(basePath.toString());

        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            // Output paths carry the absolute search root, so the working directory cannot skew
            // them.
            pb.directory(globBase == null ? null : globBase.toFile());
            pb.redirectErrorStream(true);
            Process proc = pb.start();

            List<GrepMatch> matches = new ArrayList<>();
            Map<Path, Path> resolvedDirs = new HashMap<>();
            // Physical walk root: the spellings a platform reports for it need not match. Falling
            // back to the spelling keeps a refused root closed when it cannot be resolved.
            Path walkPhysical = realPath(basePath);
            if (walkPhysical == null) {
                walkPhysical = basePath.toAbsolutePath().normalize();
            }
            try (BufferedReader reader =
                    new BufferedReader(
                            new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    GrepMatch match = parseRipgrepJsonLine(rc, line, resolvedDirs, walkPhysical);
                    if (match != null) {
                        matches.add(match);
                    }
                }
            }

            proc.waitFor();
            return matches;

        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return null;
        }
    }

    private GrepMatch parseRipgrepJsonLine(
            RuntimeContext rc, String jsonLine, Map<Path, Path> resolvedDirs, Path walkPhysical) {
        try {
            if (!jsonLine.contains("\"type\":\"match\"")) {
                return null;
            }
            String pathText = extractJsonStringField(jsonLine, "text", "path");
            String lineNumStr = extractJsonField(jsonLine, "line_number");
            String linesText = extractJsonStringField(jsonLine, "text", "lines");

            if (pathText == null || lineNumStr == null) {
                return null;
            }
            Path reported = Path.of(pathText);
            // The exclusion globs are the fast path, not the boundary: a pattern that fails to
            // exclude a subtree must not surface its content.
            if (isHiddenFromCaller(reported, resolvedDirs)
                    || closesRefusedRoot(reported, walkPhysical, resolvedDirs)) {
                return null;
            }
            String filePath = resolveEntryPath(rc, reported);
            int lineNum = Integer.parseInt(lineNumStr.trim());
            String text = linesText != null ? linesText.replaceAll("[\r\n]+$", "") : "";
            return new GrepMatch(filePath, lineNum, text);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * True for a hit inside a refused root while the search started outside it. The exclusion
     * globs are a fast path, not the boundary: ripgrep relativizes them against the process
     * directory, which on macOS is the physical {@code /private/var/...} while the search root is
     * spelled {@code /var/...}, so a hit that slips through must still be dropped here.
     */
    private boolean closesRefusedRoot(
            Path reported, Path walkPhysical, Map<Path, Path> resolvedDirs) {
        if (walkPhysical == null || !hasBound(Bound.REFUSED)) {
            return false;
        }
        Path absolute = reported.toAbsolutePath().normalize();
        Path parent = absolute.getParent();
        Path real =
                parent == null ? realPath(absolute) : resolveCached(resolvedDirs, parent, absolute);
        return real != null
                && guardedSubtrees.stream()
                        .anyMatch(
                                root ->
                                        root.bound() == Bound.REFUSED
                                                && real.startsWith(root.realPath())
                                                && !walkPhysical.startsWith(root.realPath()));
    }

    private static String extractJsonStringField(String json, String field, String parentField) {
        String searchKey = "\"" + parentField + "\":{";
        int parentIdx = json.indexOf(searchKey);
        if (parentIdx < 0) {
            return extractSimpleJsonString(json, field);
        }
        String sub = json.substring(parentIdx + searchKey.length());
        return extractSimpleJsonString(sub, field);
    }

    private static String extractSimpleJsonString(String json, String field) {
        String key = "\"" + field + "\":\"";
        int start = json.indexOf(key);
        if (start < 0) {
            return null;
        }
        start += key.length();
        int end = json.indexOf('"', start);
        if (end < 0) {
            return null;
        }
        return json.substring(start, end);
    }

    private static String extractJsonField(String json, String field) {
        String key = "\"" + field + "\":";
        int start = json.indexOf(key);
        if (start < 0) {
            return null;
        }
        start += key.length();
        int end = start;
        while (end < json.length() && json.charAt(end) != ',' && json.charAt(end) != '}') {
            end++;
        }
        return json.substring(start, end).trim();
    }

    private List<GrepMatch> javaSearch(
            RuntimeContext rc, String pattern, Path basePath, String includeGlob) {
        Pattern compiledPattern = Pattern.compile(Pattern.quote(pattern));
        PathMatcher globMatcher = null;
        if (includeGlob != null && !includeGlob.isBlank()) {
            globMatcher = FileSystems.getDefault().getPathMatcher("glob:" + includeGlob);
        }
        PathMatcher finalGlobMatcher = globMatcher;

        List<GrepMatch> matches = new ArrayList<>();
        Path root = Files.isDirectory(basePath) ? basePath : basePath.getParent();

        WalkScope scope = new WalkScope(rc, root);
        try {
            Files.walkFileTree(
                    root,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(
                                Path dir, BasicFileAttributes attrs) {
                            return scope.skips(dir, attrs.isSymbolicLink())
                                    ? FileVisitResult.SKIP_SUBTREE
                                    : FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (scope.skips(file, attrs.isSymbolicLink())) {
                                return FileVisitResult.CONTINUE;
                            }
                            if (finalGlobMatcher != null
                                    && !finalGlobMatcher.matches(file.getFileName())) {
                                return FileVisitResult.CONTINUE;
                            }
                            if (attrs.size() > maxFileSizeBytes) {
                                return FileVisitResult.CONTINUE;
                            }
                            try {
                                List<String> lines =
                                        Files.readAllLines(file, StandardCharsets.UTF_8);
                                for (int i = 0; i < lines.size(); i++) {
                                    if (compiledPattern.matcher(lines.get(i)).find()) {
                                        String filePath = resolveEntryPath(rc, file);
                                        matches.add(new GrepMatch(filePath, i + 1, lines.get(i)));
                                    }
                                }
                            } catch (IOException e) {
                                // Skip binary/unreadable files
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) {
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException e) {
            log.warn("Java search failed: {}", e.getMessage());
        }

        return matches;
    }
}
