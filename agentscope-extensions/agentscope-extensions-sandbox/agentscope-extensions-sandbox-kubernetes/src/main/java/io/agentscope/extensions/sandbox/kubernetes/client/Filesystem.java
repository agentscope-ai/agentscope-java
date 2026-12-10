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
package io.agentscope.extensions.sandbox.kubernetes.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.extensions.sandbox.kubernetes.client.exceptions.SandboxRequestException;
import io.agentscope.extensions.sandbox.kubernetes.client.internal.SandboxConnector;
import io.agentscope.extensions.sandbox.kubernetes.client.model.FileEntry;
import io.agentscope.harness.agent.filesystem.util.FilesystemUtils;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** File operations inside a sandbox via the runtime HTTP API. */
public class Filesystem {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);

    /** Exchange budget for byte-carrying endpoints (upload/download); payloads can be large. */
    private static final Duration TRANSFER_TIMEOUT = Duration.ofMinutes(10);

    private final SandboxConnector connector;

    public Filesystem(SandboxConnector connector) {
        this.connector = connector;
    }

    /**
     * Writes content to a file in the sandbox.
     *
     * @param path relative destination path
     * @param content file bytes
     */
    public void write(String path, byte[] content) {
        write(path, content, TRANSFER_TIMEOUT, false);
    }

    /**
     * Writes content to a file in the sandbox.
     *
     * @param path destination path
     * @param content file bytes
     * @param timeout exchange budget covering the full upload
     * @param allowUnsafePaths when false, rejects absolute paths and {@code ..}
     */
    public void write(String path, byte[] content, Duration timeout, boolean allowUnsafePaths) {
        String safePath = allowUnsafePaths ? path : safeUploadPath(path);
        Duration budget = timeout != null ? timeout : TRANSFER_TIMEOUT;
        try {
            String boundary = "----AgentScopeSandbox" + System.nanoTime();
            byte[] body = buildMultipartBody(safePath, content, boundary);
            HttpResponse<String> resp =
                    connector.sendRequest(
                            "POST",
                            "upload",
                            HttpRequest.BodyPublishers.ofByteArray(body),
                            "multipart/form-data; boundary=" + boundary,
                            3,
                            budget);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new SandboxRequestException(
                        "Upload failed (status="
                                + resp.statusCode()
                                + "): "
                                + truncate(resp.body(), 256),
                        resp.statusCode());
            }
        } catch (SandboxRequestException e) {
            throw e;
        } catch (Exception e) {
            throw new SandboxRequestException("Failed to upload file: " + e.getMessage(), null, e);
        }
    }

    /** Writes an exact-length, caller-owned stream without buffering or replaying it. */
    public void write(String path, InputStream content, long contentLength) {
        write(path, content, contentLength, TRANSFER_TIMEOUT, false);
    }

    /**
     * Writes a single file using a multipart stream. The timeout covers the whole exchange, and
     * failures may leave a partial destination. The caller's stream is never closed.
     */
    public void write(
            String path,
            InputStream content,
            long contentLength,
            Duration timeout,
            boolean allowUnsafePaths) {
        FilesystemUtils.validateUpload(content, contentLength);
        String safePath = allowUnsafePaths ? path : safeUploadPath(path);
        Duration budget = timeout != null ? timeout : TRANSFER_TIMEOUT;
        UploadInputStream upload = new UploadInputStream(content, contentLength);
        try {
            String boundary = "----AgentScopeSandbox" + System.nanoTime();
            String filename = safePath.replace("\\", "\\\\").replace("\"", "\\\"");
            HttpRequest.BodyPublisher body =
                    HttpRequest.BodyPublishers.concat(
                            HttpRequest.BodyPublishers.ofByteArray(
                                    multipartPrefix(filename, boundary)),
                            HttpRequest.BodyPublishers.ofInputStream(upload::open),
                            HttpRequest.BodyPublishers.ofByteArray(multipartSuffix(boundary)));
            HttpResponse<Void> response =
                    connector.sendStreamingRequest(
                            "POST",
                            "upload",
                            body,
                            "multipart/form-data; boundary=" + boundary,
                            OutputStream.nullOutputStream(),
                            budget);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new SandboxRequestException(
                        "Upload failed (status=" + response.statusCode() + ")",
                        response.statusCode());
            }
            if (!upload.verified) {
                throw new IOException(
                        "Upload completed without consuming the declared file content");
            }
        } catch (SandboxRequestException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SandboxRequestException("File upload interrupted", null, e);
        } catch (Exception e) {
            throw new SandboxRequestException("Failed to upload file: " + e.getMessage(), null, e);
        } finally {
            upload.close();
        }
    }

    /**
     * Writes string content (UTF-8) to a file in the sandbox.
     *
     * @param path relative destination path
     * @param content text content
     */
    public void write(String path, String content) {
        write(path, content != null ? content.getBytes(StandardCharsets.UTF_8) : new byte[0]);
    }

    /**
     * Reads a file from the sandbox.
     *
     * @param path file path
     * @return file bytes
     */
    public byte[] read(String path) {
        return read(path, TRANSFER_TIMEOUT, false);
    }

    /**
     * Reads a file from the sandbox.
     *
     * @param path file path
     * @param timeout exchange budget covering the full download
     * @param allowUnsafePaths when false, rejects absolute paths and {@code ..}
     * @return file bytes
     */
    public byte[] read(String path, Duration timeout, boolean allowUnsafePaths) {
        String safePath = allowUnsafePaths ? path : safeUploadPath(path);
        Duration budget = timeout != null ? timeout : TRANSFER_TIMEOUT;
        try {
            String encoded = percentEncode(safePath);
            HttpResponse<byte[]> resp =
                    connector.sendRequestForBytes("GET", "download/" + encoded, null, null, budget);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new SandboxRequestException(
                        "Download failed (status=" + resp.statusCode() + ") for path: " + path,
                        resp.statusCode());
            }
            return resp.body();
        } catch (SandboxRequestException e) {
            throw e;
        } catch (Exception e) {
            throw new SandboxRequestException(
                    "Failed to download file: " + e.getMessage(), null, e);
        }
    }

    /** Reads a single file into a caller-owned stream without closing or flushing it. */
    public void read(String path, OutputStream sink) {
        read(path, sink, TRANSFER_TIMEOUT, false);
    }

    /**
     * Reads a file with a deadline covering the full body and sink writes. A failed download may
     * leave partial bytes in the sink and is never retried.
     */
    public void read(String path, OutputStream sink, Duration timeout, boolean allowUnsafePaths) {
        Objects.requireNonNull(sink, "sink");
        String safePath = allowUnsafePaths ? path : safeUploadPath(path);
        Duration budget = timeout != null ? timeout : TRANSFER_TIMEOUT;
        try {
            HttpResponse<Void> response =
                    connector.sendStreamingRequest(
                            "GET", "download/" + percentEncode(safePath), null, null, sink, budget);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new SandboxRequestException(
                        "Download failed (status=" + response.statusCode() + ") for path: " + path,
                        response.statusCode());
            }
        } catch (SandboxRequestException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SandboxRequestException("File download interrupted", null, e);
        } catch (Exception e) {
            throw new SandboxRequestException(
                    "Failed to download file: " + e.getMessage(), null, e);
        }
    }

    /**
     * Lists entries in a directory.
     *
     * @param path directory path
     * @return file entries
     */
    public List<FileEntry> list(String path) {
        return list(path, DEFAULT_TIMEOUT);
    }

    /**
     * Lists entries in a directory.
     *
     * @param path directory path
     * @param timeout exchange budget
     * @return file entries
     */
    public List<FileEntry> list(String path, Duration timeout) {
        Duration budget = timeout != null ? timeout : DEFAULT_TIMEOUT;
        try {
            String encoded = percentEncode(path);
            HttpResponse<String> resp =
                    connector.sendRequest("GET", "list/" + encoded, null, null, 3, budget);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new SandboxRequestException(
                        "List failed (status=" + resp.statusCode() + ") for path: " + path,
                        resp.statusCode());
            }
            String body = resp.body();
            if (body == null || body.isBlank() || "null".equals(body.trim())) {
                return Collections.emptyList();
            }
            return MAPPER.readValue(body, new TypeReference<List<FileEntry>>() {});
        } catch (SandboxRequestException e) {
            throw e;
        } catch (Exception e) {
            throw new SandboxRequestException(
                    "Failed to list directory: " + e.getMessage(), null, e);
        }
    }

    /**
     * Checks whether a path exists in the sandbox.
     *
     * @param path path to check
     * @return true if exists
     */
    public boolean exists(String path) {
        return exists(path, DEFAULT_TIMEOUT);
    }

    /**
     * Checks whether a path exists in the sandbox.
     *
     * @param path path to check
     * @param timeout exchange budget
     * @return true if exists
     */
    public boolean exists(String path, Duration timeout) {
        Duration budget = timeout != null ? timeout : DEFAULT_TIMEOUT;
        try {
            String encoded = percentEncode(path);
            HttpResponse<String> resp =
                    connector.sendRequest("GET", "exists/" + encoded, null, null, 3, budget);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new SandboxRequestException(
                        "Exists check failed (status=" + resp.statusCode() + ") for path: " + path,
                        resp.statusCode());
            }
            ExistsResult result = MAPPER.readValue(resp.body(), ExistsResult.class);
            return result.exists;
        } catch (SandboxRequestException e) {
            throw e;
        } catch (Exception e) {
            throw new SandboxRequestException(
                    "Failed to check path existence: " + e.getMessage(), null, e);
        }
    }

    /**
     * Returns a relative, {@code ..}-free filename safe to send as multipart filename.
     *
     * @param path upload path
     * @return sanitized relative path
     */
    static String safeUploadPath(String path) {
        if (path == null) {
            throw new IllegalArgumentException("Upload path cannot be empty.");
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException(
                        "Upload path contains ASCII control characters: " + path);
            }
        }
        String stripped = path.strip();
        if (stripped.isEmpty()) {
            throw new IllegalArgumentException("Upload path cannot be empty.");
        }
        String normalized = normalizePosix(stripped);
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        if (normalized.isEmpty() || ".".equals(normalized)) {
            throw new IllegalArgumentException("Upload path '" + path + "' does not name a file.");
        }
        for (String part : normalized.split("/")) {
            if ("..".equals(part)) {
                throw new IllegalArgumentException(
                        "Upload path '" + path + "' escapes the sandbox root.");
            }
        }
        return normalized;
    }

    private static String normalizePosix(String path) {
        // Simplified posixpath.normpath for relative/absolute paths
        String[] parts = path.split("/");
        java.util.ArrayDeque<String> stack = new java.util.ArrayDeque<>();
        boolean absolute = path.startsWith("/");
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                if (!stack.isEmpty() && !"..".equals(stack.peekLast())) {
                    stack.removeLast();
                } else if (!absolute) {
                    stack.addLast("..");
                }
            } else {
                stack.addLast(part);
            }
        }
        if (stack.isEmpty()) {
            return absolute ? "/" : ".";
        }
        String joined = String.join("/", stack);
        return absolute ? "/" + joined : joined;
    }

    private static byte[] multipartPrefix(String filename, String boundary) {
        String prefix =
                "--"
                        + boundary
                        + "\r\n"
                        + "Content-Disposition: form-data; name=\"file\"; filename=\""
                        + filename
                        + "\"\r\n"
                        + "Content-Type: application/octet-stream\r\n"
                        + "\r\n";
        return prefix.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] multipartSuffix(String boundary) {
        return ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] buildMultipartBody(String filename, byte[] content, String boundary) {
        byte[] prefixBytes = multipartPrefix(filename, boundary);
        byte[] suffixBytes = multipartSuffix(boundary);
        byte[] data = content != null ? content : new byte[0];
        byte[] result = new byte[prefixBytes.length + data.length + suffixBytes.length];
        System.arraycopy(prefixBytes, 0, result, 0, prefixBytes.length);
        System.arraycopy(data, 0, result, prefixBytes.length, data.length);
        System.arraycopy(
                suffixBytes, 0, result, prefixBytes.length + data.length, suffixBytes.length);
        return result;
    }

    /** The HTTP publisher may close its stream or ask to replay it; neither owns the caller's input. */
    private static final class UploadInputStream extends InputStream {
        private final InputStream content;
        private final AtomicBoolean opened = new AtomicBoolean();
        private long remaining;
        private volatile boolean verified;
        private volatile boolean closed;

        private UploadInputStream(InputStream content, long contentLength) {
            this.content = content;
            this.remaining = contentLength;
        }

        private InputStream open() {
            if (closed) {
                throw new IllegalStateException("File upload has been cancelled");
            }
            if (!opened.compareAndSet(false, true)) {
                throw new IllegalStateException("File upload streams cannot be replayed");
            }
            return this;
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            return read(single, 0, 1) == -1 ? -1 : single[0] & 0xff;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (length == 0) {
                return 0;
            }
            if (closed) {
                throw new IOException("File upload has been cancelled");
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedIOException("File upload interrupted");
            }
            if (remaining == 0) {
                if (!verified && content.read() != -1) {
                    throw new IOException("File content exceeds the declared length");
                }
                verified = true;
                return -1;
            }
            int count = content.read(bytes, offset, (int) Math.min(length, remaining));
            if (closed) {
                throw new IOException("File upload has been cancelled");
            }
            if (count < 0) {
                throw new EOFException("File content is shorter than the declared length");
            }
            remaining -= count;
            return count;
        }

        @Override
        public void close() {
            // Caller-owned; cancellation closes only the HTTP exchange.
            closed = true;
        }
    }

    private static String percentEncode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() > maxLen ? s.substring(0, maxLen) + "..." : s;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class ExistsResult {
        @JsonProperty("exists")
        boolean exists;
    }
}
