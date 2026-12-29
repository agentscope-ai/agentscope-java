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
package io.agentscope.harness.agent.sandbox;

import io.agentscope.harness.agent.filesystem.util.FilesystemUtils;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;

/**
 * Optional capability for {@link Sandbox} backends that support native (non-exec) file
 * transfer, e.g. a dedicated HTTP upload/download API exposed by the sandbox runtime.
 *
 * <p>When a sandbox implements this interface, {@link
 * io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem} prefers it over the
 * default transfer strategy of embedding base64 payloads in shell commands sent through
 * {@link Sandbox#exec}. Native transfer avoids base64 inflation and per-argument command-line
 * length limits (about 128 KiB per argument on Linux), which the exec strategy hits for large
 * files.
 *
 * <p>Backends typically support native transfer only for a subtree of the sandbox filesystem
 * (e.g. paths under the runtime file API base directory); {@link #supportsFileTransfer} lets
 * the backend accept or decline each path, with declined paths handled by the exec strategy.
 */
public interface SandboxFileTransfer {

    /**
     * Whether this sandbox can natively transfer the given path.
     *
     * @param path path to probe — absolute inside the sandbox; implementations may also
     *     accept forms they can resolve themselves (e.g. workspace-relative paths)
     * @return true if {@link #uploadFile} / {@link #downloadFile} accept this path
     */
    boolean supportsFileTransfer(String path);

    /**
     * Writes a file inside the sandbox, creating parent directories if needed.
     *
     * @param path destination path inside the sandbox — absolute, or a form the
     *     implementation resolves
     * @param content file bytes
     * @throws Exception when the transfer fails; unlike a declined path, a failed transfer
     *     is not retried through the exec strategy
     */
    void uploadFile(String path, byte[] content) throws Exception;

    /**
     * Uploads a file from a caller-owned stream. The default implementation buffers the file and
     * delegates to the legacy byte-array method. Backends can override it for bounded-memory
     * transfer.
     *
     * <p>The method completes synchronously and does not close {@code content}. Its length must
     * match {@code contentLength} exactly. Failure may leave a partially written destination;
     * uploads are not guaranteed to be atomic.
     *
     * @param path destination path accepted by {@link #supportsFileTransfer}
     * @param content file content, consumed through EOF
     * @param contentLength exact number of bytes, must be nonnegative
     * @throws Exception when length validation or the transfer fails
     */
    default void uploadFile(String path, InputStream content, long contentLength) throws Exception {
        uploadFile(path, FilesystemUtils.readUpload(content, contentLength));
    }

    /**
     * Reads a file from the sandbox.
     *
     * @param path path inside the sandbox — absolute, or a form the implementation resolves
     * @return file bytes
     * @throws Exception when the transfer fails; unlike a declined path, a failed transfer
     *     is not retried through the exec strategy
     */
    byte[] downloadFile(String path) throws Exception;

    /**
     * Downloads a file to a caller-owned stream. The default implementation delegates to the
     * legacy byte-array method and buffers the entire file. Backends can override it for
     * bounded-memory transfer.
     *
     * <p>The method completes synchronously and does not close or flush {@code sink}. Failure
     * may leave partial content in the sink; callers must not automatically retry into the same
     * stream.
     *
     * @param path source path accepted by {@link #supportsFileTransfer}
     * @param sink destination for file bytes
     * @throws Exception when reading the file or writing the sink fails
     */
    default void downloadFile(String path, OutputStream sink) throws Exception {
        Objects.requireNonNull(sink, "sink");
        sink.write(downloadFile(path));
    }
}
