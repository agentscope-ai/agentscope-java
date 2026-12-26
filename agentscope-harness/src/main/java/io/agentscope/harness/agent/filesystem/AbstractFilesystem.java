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
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.filesystem.util.FilesystemUtils;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Abstract filesystem API for agents: list, read, write, edit, grep, glob, upload, download.
 *
 * <p>Implementations may target the local disk, a sandbox, a key-value store, or other storage.
 * Host-rooted types {@link LocalFilesystem} and {@link LocalFilesystemWithShell} also expose
 * constructors that take the workspace root as a {@link String} path (same semantics as
 * {@link java.nio.file.Path}).
 *
 * <p>Every operation accepts a {@link RuntimeContext} so stores can scope work to the current
 * session, user, or sandbox. Callers that are not inside a tool/agent call with a merged context
 * should pass {@link RuntimeContext#empty()}.
 */
public interface AbstractFilesystem {
    /** Whether this filesystem must retain historical cross-route mutation sequences for replay. */
    default boolean requiresLegacyFilesystemReplay() {
        return false;
    }

    /** Run a synchronous set of related reads using one view when the backend supports it. */
    default <T> T readSnapshot(Supplier<T> read) {
        return read.get();
    }

    /** Optional durable atomic storage capability. No silent fallback to local or unversioned writes. */
    default io.agentscope.core.journal.AtomicJournalStorage journalStorage(RuntimeContext context) {
        throw new UnsupportedOperationException(
                "Filesystem does not support durable session storage: " + getClass().getName());
    }

    /**
     * List all files in a directory with metadata.
     *
     * @param runtimeContext per-call agent runtime; {@link RuntimeContext#empty()} when none
     * @param path absolute path to the directory to list (must start with '/')
     * @return LsResult with directory entries or error
     */
    LsResult ls(RuntimeContext runtimeContext, String path);

    /**
     * Read file content with optional line-based pagination.
     *
     * @param runtimeContext per-call agent runtime; {@link RuntimeContext#empty()} when none
     * @param filePath absolute path to the file to read (must start with '/')
     * @param offset line number to start reading from (0-indexed). Default: 0
     * @param limit maximum number of lines to read. Default: 2000
     * @return ReadResult with file data on success or error on failure
     */
    ReadResult read(RuntimeContext runtimeContext, String filePath, int offset, int limit);

    /**
     * Write content to a new file, failing if the path already exists. Atomicity across concurrent
     * calls depends on the backend; callers that require exactly one concurrent create to succeed
     * must use a backend that provides atomic create-if-absent behavior.
     *
     * @param runtimeContext per-call agent runtime; {@link RuntimeContext#empty()} when none
     * @param filePath absolute path where the file should be created
     * @param content string content to write to the file
     * @return WriteResult with path on success, or error if the file already exists or write fails
     */
    WriteResult write(RuntimeContext runtimeContext, String filePath, String content);

    /** Atomically appends UTF-8 text, creating the file if needed, when the backend supports it. */
    default WriteResult appendText(RuntimeContext runtimeContext, String filePath, String content) {
        return WriteResult.fail("Atomic text append is not supported");
    }

    /**
     * Perform exact string replacements in an existing file.
     *
     * @param runtimeContext per-call agent runtime; {@link RuntimeContext#empty()} when none
     * @param filePath absolute path to the file to edit
     * @param oldString exact string to search for and replace
     * @param newString string to replace oldString with (must be different from oldString)
     * @param replaceAll if true, replace all occurrences; if false, oldString must be unique
     * @return EditResult with path and occurrence count on success, or error on failure
     */
    EditResult edit(
            RuntimeContext runtimeContext,
            String filePath,
            String oldString,
            String newString,
            boolean replaceAll);

    /**
     * Search for a literal text pattern in files.
     *
     * @param runtimeContext per-call agent runtime; {@link RuntimeContext#empty()} when none
     * @param pattern literal string to search for (not regex)
     * @param path optional directory path to search in (null searches current working directory)
     * @param glob optional glob pattern to filter which files to search (e.g., "*.java")
     * @return GrepResult with matches or error
     */
    GrepResult grep(RuntimeContext runtimeContext, String pattern, String path, String glob);

    /**
     * Find files matching a glob pattern.
     *
     * @param runtimeContext per-call agent runtime; {@link RuntimeContext#empty()} when none
     * @param pattern glob pattern with wildcards to match file paths
     * @param path base directory to search from (default: "/")
     * @return GlobResult with matching files or error
     */
    GlobResult glob(RuntimeContext runtimeContext, String pattern, String path);

    /**
     * Upload multiple files.
     *
     * @param runtimeContext per-call agent runtime; {@link RuntimeContext#empty()} when none
     * @param files list of path-to-content mappings to upload
     * @return list of FileUploadResponse objects, one per input file (order matches input order)
     */
    List<FileUploadResponse> uploadFiles(
            RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files);

    /**
     * Uploads a single file from a caller-owned stream, replacing existing content according to
     * the backend's upload semantics. The default implementation buffers the file and delegates
     * to {@link #uploadFiles}; native streaming implementations avoid this full-file buffer.
     *
     * <p>This blocking method consumes {@code content} through EOF without closing it. The input
     * must contain exactly {@code contentLength} bytes. The operation is not guaranteed to be
     * atomic: an I/O or length error may leave a partially written destination.
     *
     * @param runtimeContext per-call agent runtime; {@link RuntimeContext#empty()} when none
     * @param path destination file path
     * @param content file content
     * @param contentLength exact number of bytes, must be nonnegative
     * @return upload result; length mismatches and I/O failures are reported in {@code error}
     */
    default FileUploadResponse uploadFile(
            RuntimeContext runtimeContext, String path, InputStream content, long contentLength) {
        validatePath(path);
        try {
            byte[] bytes = FilesystemUtils.readUpload(content, contentLength);
            return uploadFiles(runtimeContext, List.of(Map.entry(path, bytes))).get(0);
        } catch (IOException e) {
            return FileUploadResponse.fail(path, FilesystemUtils.transferErrorMessage(e));
        }
    }

    /**
     * Download multiple files.
     *
     * @param runtimeContext per-call agent runtime; {@link RuntimeContext#empty()} when none
     * @param paths list of file paths to download
     * @return list of FileDownloadResponse objects, one per input path (order matches input order)
     */
    List<FileDownloadResponse> downloadFiles(RuntimeContext runtimeContext, List<String> paths);

    /**
     * Downloads a single file to a caller-owned stream. The default implementation delegates
     * to {@link #downloadFiles} and buffers the file; native streaming implementations avoid
     * this full-file buffer.
     *
     * <p>This blocking method does not close or flush {@code sink}. A failed download may have
     * already written partial content, so callers must not automatically retry into the same
     * stream.
     *
     * @param runtimeContext per-call agent runtime; {@link RuntimeContext#empty()} when none
     * @param path source file path
     * @param sink destination for file bytes
     * @return download result; bytes are written to {@code sink}, so {@code content} is
     *     {@code null} even on success; I/O failures are reported in {@code error}
     */
    default FileDownloadResponse downloadFile(
            RuntimeContext runtimeContext, String path, OutputStream sink) {
        validatePath(path);
        Objects.requireNonNull(sink, "sink");
        FileDownloadResponse response = downloadFiles(runtimeContext, List.of(path)).get(0);
        if (!response.isSuccess()) {
            return response;
        }
        try {
            sink.write(response.content());
            return FileDownloadResponse.success(path);
        } catch (IOException e) {
            return FileDownloadResponse.fail(path, FilesystemUtils.transferErrorMessage(e));
        }
    }

    /**
     * Delete a file or directory (recursive for directories).
     *
     * <p>Idempotent: deleting a path that does not exist is treated as success.
     *
     * @param runtimeContext per-call agent runtime; {@link RuntimeContext#empty()} when none
     * @param path absolute path to the file or directory to delete
     * @return WriteResult success when deleted (or already absent), failure on I/O error
     */
    WriteResult delete(RuntimeContext runtimeContext, String path);

    /**
     * Move (rename) a file or directory from {@code fromPath} to {@code toPath}.
     *
     * <p>{@link CompositeFilesystem} rejects moves between different routes without modifying
     * source or destination. Historical Durable operations keep their recorded mutation sequence.
     *
     * @param runtimeContext per-call agent runtime; {@link RuntimeContext#empty()} when none
     * @param fromPath absolute source path
     * @param toPath absolute destination path
     * @return WriteResult success on completion, failure on I/O error or missing source
     */
    WriteResult move(RuntimeContext runtimeContext, String fromPath, String toPath);

    /**
     * Check whether a file or directory exists.
     *
     * <p>Implementations may approximate this with a lightweight read probe where a dedicated
     * {@code exists} API is unavailable, but should avoid reading full file content.
     *
     * @param runtimeContext per-call agent runtime; {@link RuntimeContext#empty()} when none
     * @param path absolute path to check
     * @return {@code true} if the path exists, {@code false} otherwise
     */
    boolean exists(RuntimeContext runtimeContext, String path);

    /**
     * Metadata for one existing path: size, directory flag and modification time.
     *
     * <p>Layers that only stream bytes can let the default answer empty, which callers treat as
     * "this layer has no opinion" rather than "the path is absent".
     *
     * @param runtimeContext per-call agent runtime; {@link RuntimeContext#empty()} when none
     * @param path path to describe, in the same spelling {@link #ls} accepts
     * @return metadata, or empty when the layer has no such path or cannot report it
     */
    default Optional<FileInfo> stat(RuntimeContext runtimeContext, String path) {
        return Optional.empty();
    }

    // ==================== Path validation utility ====================

    /**
     * Validates that {@code path} is safe (non-null, non-blank, no {@code ..} traversal).
     *
     * @param path the path to validate
     * @throws IllegalArgumentException if the path is invalid
     */
    static void validatePath(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("Path must not be null or blank");
        }
        String portable = path.replace('\\', '/');
        for (String segment : portable.split("/")) {
            if ("..".equals(segment)) {
                throw new IllegalArgumentException("Path traversal ('..') not allowed: " + path);
            }
        }
    }
}
