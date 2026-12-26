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
package io.agentscope.extensions.sandbox.e2b;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.harness.agent.sandbox.SandboxErrorCode;
import io.agentscope.harness.agent.sandbox.SandboxException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;
import okhttp3.Call;
import okhttp3.Connection;
import okhttp3.EventListener;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class E2bStreamingFileTransferTest {

    private static final long SIZE = 16L * 1024 * 1024;
    private static final String PATH = "/workspace/nested/结果 \"data\".bin";
    private HttpServer server;
    private ExecutorService executor;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor =
                Executors.newCachedThreadPool(
                        task -> {
                            Thread thread = new Thread(task, "e2b-streaming-test-server");
                            thread.setDaemon(true);
                            return thread;
                        });
        server.setExecutor(executor);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
        executor.shutdownNow();
    }

    @Test
    void uploadForwardsFirstBytesBeforeReadingTheWholeInputAndKeepsGatewayIdentity()
            throws Exception {
        CountDownLatch firstPayload = new CountDownLatch(1);
        PatternInput input = new PatternInput(SIZE, firstPayload);
        CountingSink received = new CountingSink(null);
        AtomicReference<Throwable> serverFailure = new AtomicReference<>();
        AtomicBoolean oneShot = new AtomicBoolean();
        serve(
                exchange -> {
                    try {
                        assertEquals("POST", exchange.getRequestMethod());
                        assertEquals("/gateway/files", exchange.getRequestURI().getPath());
                        assertEquals(
                                "path=" + encode(PATH) + "&username=" + encode("custom user"),
                                exchange.getRequestURI().getRawQuery());
                        assertEquals(
                                "sandbox-1",
                                exchange.getRequestHeaders().getFirst("E2b-Sandbox-Id"));
                        assertEquals(
                                "49983", exchange.getRequestHeaders().getFirst("E2b-Sandbox-Port"));
                        assertEquals(
                                "envd-token",
                                exchange.getRequestHeaders().getFirst("X-Access-Token"));
                        assertEquals(
                                "Basic "
                                        + Base64.getEncoder()
                                                .encodeToString(
                                                        "custom user:"
                                                                .getBytes(StandardCharsets.UTF_8)),
                                exchange.getRequestHeaders().getFirst("Authorization"));
                        InputStream body = exchange.getRequestBody();
                        assertTrue(readLine(body).startsWith("--"));
                        String headers = "";
                        String header;
                        while (!(header = readLine(body)).isEmpty()) {
                            headers += header + "\n";
                        }
                        assertTrue(headers.contains("filename=\"结果 %22data%22.bin\""));
                        assertTrue(headers.contains("Content-Type: application/octet-stream"));
                        byte[] buffer = new byte[8192];
                        while (received.count < SIZE) {
                            int read =
                                    body.read(
                                            buffer,
                                            0,
                                            (int) Math.min(buffer.length, SIZE - received.count));
                            if (read < 0) throw new IOException("Incomplete multipart file");
                            received.write(buffer, 0, read);
                            firstPayload.countDown();
                        }
                        body.transferTo(OutputStream.nullOutputStream());
                        exchange.sendResponseHeaders(201, -1);
                    } catch (Throwable failure) {
                        serverFailure.set(failure);
                        exchange.sendResponseHeaders(500, -1);
                    }
                });
        OkHttpClient http =
                http().newBuilder()
                        .addInterceptor(
                                chain -> {
                                    oneShot.set(chain.request().body().isOneShot());
                                    return chain.proceed(chain.request());
                                })
                        .build();

        sandbox(http).uploadFile(PATH, input, SIZE);

        assertNull(serverFailure.get());
        assertTrue(oneShot.get());
        assertEquals(SIZE, received.count);
        assertEquals(input.checksum.getValue(), received.checksum.getValue());
        assertFalse(input.closed);
    }

    @Test
    void downloadWritesFirstBytesBeforeTheWholeResponseAndDoesNotCloseOrFlushSink()
            throws Exception {
        CountDownLatch firstWrite = new CountDownLatch(1);
        PatternInput content = new PatternInput(SIZE, firstWrite);
        CountingSink sink = new CountingSink(firstWrite);
        AtomicReference<Throwable> serverFailure = new AtomicReference<>();
        CountDownLatch finished = new CountDownLatch(1);
        serve(
                exchange -> {
                    try {
                        exchange.sendResponseHeaders(200, SIZE);
                        byte[] buffer = new byte[8192];
                        int read;
                        while ((read = content.read(buffer)) != -1) {
                            exchange.getResponseBody().write(buffer, 0, read);
                            exchange.getResponseBody().flush();
                        }
                    } catch (Throwable failure) {
                        serverFailure.set(failure);
                    } finally {
                        finished.countDown();
                    }
                });

        sandbox(http()).downloadFile(PATH, sink);

        assertTrue(finished.await(2, TimeUnit.SECONDS));
        assertNull(serverFailure.get());
        assertEquals(SIZE, sink.count);
        assertEquals(content.checksum.getValue(), sink.checksum.getValue());
        assertFalse(sink.closed);
        assertEquals(0, sink.flushes);
    }

    @Test
    void uploadRejectsLengthMismatchesAndMultipartOverflowWithoutClosingInput() throws Exception {
        serve(exchange -> exchange.getRequestBody().transferTo(OutputStream.nullOutputStream()));
        E2bSandbox sandbox = sandbox(http());
        for (long length : new long[] {0, 2}) {
            PatternInput input = new PatternInput(1, null);
            assertThrows(IOException.class, () -> sandbox.uploadFile(PATH, input, length));
            assertFalse(input.closed);
        }
        PatternInput input = new PatternInput(1, null);
        assertThrows(
                IllegalArgumentException.class,
                () -> sandbox.uploadFile(PATH, input, Long.MAX_VALUE));
        assertEquals(0, input.position);
        assertFalse(input.closed);
    }

    @ParameterizedTest
    @ValueSource(ints = {307, 503})
    void uploadDoesNotRedirectOrRetryAnAlreadyConsumedStream(int status) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        serve(
                exchange -> {
                    requests.incrementAndGet();
                    exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
                    exchange.getResponseHeaders().add("Retry-After", "0");
                    exchange.getResponseHeaders().add("Location", "/gateway/files");
                    exchange.sendResponseHeaders(status, -1);
                });
        PatternInput input = new PatternInput(32 * 1024, null);

        SandboxException.SandboxRuntimeException failure =
                assertThrows(
                        SandboxException.SandboxRuntimeException.class,
                        () -> sandbox(http()).uploadFile(PATH, input, input.length));

        assertEquals(SandboxErrorCode.WORKSPACE_ARCHIVE_WRITE_ERROR, failure.getErrorCode());
        assertTrue(failure.getMessage().contains("HTTP " + status));
        assertEquals(1, requests.get());
        assertFalse(input.closed);
    }

    @Test
    void sourceAndSinkFailuresPropagateAndTheDownloadResponseIsClosed() throws Exception {
        serve(
                exchange -> {
                    if ("POST".equals(exchange.getRequestMethod())) {
                        try {
                            exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
                        } catch (IOException ignored) {
                            // The client deliberately aborts its failing request body.
                        }
                    } else {
                        exchange.sendResponseHeaders(200, 32 * 1024);
                        exchange.getResponseBody().write(new byte[32 * 1024]);
                    }
                });
        IOException sourceFailure = new IOException("source failed");
        InputStream input =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw sourceFailure;
                    }
                };
        assertSame(
                sourceFailure,
                assertThrows(IOException.class, () -> sandbox(http()).uploadFile(PATH, input, 1)));
        CountDownLatch released = new CountDownLatch(1);
        OkHttpClient http =
                http().newBuilder()
                        .eventListener(
                                new EventListener() {
                                    @Override
                                    public void connectionReleased(
                                            Call call, Connection connection) {
                                        released.countDown();
                                    }
                                })
                        .build();
        IOException sinkFailure = new IOException("sink failed");
        OutputStream sink =
                new OutputStream() {
                    @Override
                    public void write(int value) throws IOException {
                        throw sinkFailure;
                    }
                };

        assertSame(
                sinkFailure,
                assertThrows(IOException.class, () -> sandbox(http).downloadFile(PATH, sink)));
        assertTrue(released.await(2, TimeUnit.SECONDS));
    }

    @Test
    void truncatedDownloadFailsWithoutRetryingOrClosingTheSink() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Future<?> response =
                    respondOnce(
                            listener,
                            "HTTP/1.1 200 OK\r\nContent-Length: 65536\r\n"
                                    + "Connection: close\r\n\r\n01234567890123456");
            CountingSink sink = new CountingSink(null);
            E2bSandboxClientOptions options = options(http());
            options.setEnvdSandboxUrl("http://127.0.0.1:" + listener.getLocalPort());

            IOException failure =
                    assertThrows(
                            IOException.class,
                            () -> new E2bSandbox(state(), options).downloadFile(PATH, sink));

            assertFalse(failure instanceof InterruptedIOException, "must observe EOF, not timeout");
            assertEquals(17, sink.count);
            assertFalse(sink.closed);
            assertEquals(0, sink.flushes);
            response.get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void downloadHonorsTheConfiguredReadTimeout() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        serve(
                exchange -> {
                    exchange.sendResponseHeaders(200, 1);
                    try {
                        release.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
        CountingSink sink = new CountingSink(null);
        OkHttpClient http = http().newBuilder().readTimeout(150, TimeUnit.MILLISECONDS).build();
        try {
            assertThrows(
                    InterruptedIOException.class, () -> sandbox(http).downloadFile(PATH, sink));
            assertFalse(Thread.currentThread().isInterrupted());
            assertFalse(sink.closed);
        } finally {
            release.countDown();
        }
    }

    @Test
    void invalidPathsArgumentsAndInterruptionDoNotConsumeCallerStreams() throws Exception {
        E2bSandbox sandbox = sandbox(http());
        PatternInput input = new PatternInput(1, null);
        CountingSink sink = new CountingSink(null);
        assertThrows(IllegalArgumentException.class, () -> sandbox.uploadFile("/tmp/no", input, 1));
        assertThrows(
                IllegalArgumentException.class,
                () -> sandbox.downloadFile("/workspace/../no", sink));
        assertThrows(NullPointerException.class, () -> sandbox.uploadFile(PATH, null, 0));
        assertThrows(IllegalArgumentException.class, () -> sandbox.uploadFile(PATH, input, -1));
        assertThrows(NullPointerException.class, () -> sandbox.downloadFile(PATH, null));
        try {
            Thread.currentThread().interrupt();
            assertThrows(InterruptedIOException.class, () -> sandbox.uploadFile(PATH, input, 1));
            assertThrows(InterruptedIOException.class, () -> sandbox.downloadFile(PATH, sink));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertEquals(0, input.position);
        assertEquals(0, sink.count);
    }

    @Test
    void httpErrorsReadOnlyABoundedPrefixOfTheResponse() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        serve(
                exchange -> {
                    exchange.sendResponseHeaders(500, 1024L * 1024 * 1024);
                    exchange.getResponseBody().write(new byte[8192]);
                    exchange.getResponseBody().flush();
                    try {
                        release.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
        CountingSink sink = new CountingSink(null);
        try {
            SandboxException.SandboxRuntimeException failure =
                    assertThrows(
                            SandboxException.SandboxRuntimeException.class,
                            () -> sandbox(http()).downloadFile(PATH, sink));
            assertEquals(SandboxErrorCode.WORKSPACE_ARCHIVE_READ_ERROR, failure.getErrorCode());
            assertTrue(failure.getMessage().contains("HTTP 500"));
            assertTrue(failure.getMessage().length() < 9000);
            assertEquals(0, sink.count);
        } finally {
            release.countDown();
        }
    }

    @Test
    void downloadPreservesTheConfiguredRedirectSupport() throws Exception {
        serve(
                exchange -> {
                    exchange.getResponseHeaders().add("Location", "/gateway/redirected");
                    exchange.sendResponseHeaders(302, -1);
                });
        server.createContext(
                "/gateway/redirected",
                exchange -> {
                    try {
                        exchange.sendResponseHeaders(200, 3);
                        exchange.getResponseBody().write(new byte[] {1, 2, 3});
                    } finally {
                        exchange.close();
                    }
                });
        CountingSink sink = new CountingSink(null);

        sandbox(http()).downloadFile(PATH, sink);

        assertEquals(3, sink.count);
        assertFalse(sink.closed);
    }

    @Test
    void earlySuccessWithoutSendingTheRequestBodyIsReportedAsFailure() throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Future<?> response =
                    respondOnce(
                            listener,
                            "HTTP/1.1 201 Created\r\nContent-Length: 0\r\n"
                                    + "Connection: close\r\n\r\n");
            E2bSandboxClientOptions options =
                    options(
                            http().newBuilder()
                                    .addInterceptor(
                                            chain ->
                                                    chain.proceed(
                                                            chain.request()
                                                                    .newBuilder()
                                                                    .header(
                                                                            "Expect",
                                                                            "100-continue")
                                                                    .build()))
                                    .build());
            options.setEnvdSandboxUrl("http://127.0.0.1:" + listener.getLocalPort());
            PatternInput input = new PatternInput(1, null);

            IOException failure =
                    assertThrows(
                            IOException.class,
                            () -> new E2bSandbox(state(), options).uploadFile(PATH, input, 1));

            assertTrue(failure.getMessage().contains("before consuming"));
            assertEquals(0, input.position);
            assertFalse(input.closed);
            response.get(2, TimeUnit.SECONDS);
        }
    }

    private Future<?> respondOnce(ServerSocket listener, String response) {
        return executor.submit(
                () -> {
                    try (Socket socket = listener.accept()) {
                        while (!readLine(socket.getInputStream()).isEmpty()) {
                            // Send a final response without consuming the request body.
                        }
                        socket.getOutputStream()
                                .write(response.getBytes(StandardCharsets.US_ASCII));
                        socket.getOutputStream().flush();
                    }
                    return null;
                });
    }

    private void serve(HttpHandler handler) {
        server.createContext(
                "/gateway/files",
                exchange -> {
                    try {
                        handler.handle(exchange);
                    } finally {
                        exchange.close();
                    }
                });
    }

    private E2bSandbox sandbox(OkHttpClient http) {
        return new E2bSandbox(state(), options(http));
    }

    private E2bSandboxClientOptions options(OkHttpClient http) {
        E2bSandboxClientOptions options = new E2bSandboxClientOptions();
        options.setHttpClient(http);
        options.setRunUser("custom user");
        options.setEnvdSandboxUrl(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/gateway/");
        return options;
    }

    private static E2bSandboxState state() {
        E2bSandboxState state = new E2bSandboxState();
        state.setSandboxId("sandbox-1");
        state.setWorkspaceRoot("/workspace");
        state.setEnvdAccessToken("envd-token");
        return state;
    }

    private static OkHttpClient http() {
        return new OkHttpClient.Builder()
                .readTimeout(1, TimeUnit.SECONDS)
                .writeTimeout(2, TimeUnit.SECONDS)
                .callTimeout(5, TimeUnit.SECONDS)
                .build();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String readLine(InputStream input) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int value;
        while ((value = input.read()) != -1) {
            if (value == '\n') {
                return line.toString(StandardCharsets.UTF_8);
            }
            if (value != '\r') {
                line.write(value);
            }
            if (line.size() > 8192) throw new IOException("Unexpectedly long HTTP header");
        }
        throw new IOException("Unexpected end of HTTP headers");
    }

    private static final class PatternInput extends InputStream {
        private final long length;
        private final CountDownLatch firstPayload;
        private final CRC32 checksum = new CRC32();
        private long position;
        private boolean closed;

        private PatternInput(long length, CountDownLatch firstPayload) {
            this.length = length;
            this.firstPayload = firstPayload;
        }

        @Override
        public int read(byte[] bytes, int offset, int count) throws IOException {
            if (position == length) return -1;
            if (position >= 8192 && firstPayload != null) {
                try {
                    if (!firstPayload.await(3, TimeUnit.SECONDS)) {
                        throw new IOException(
                                "File was buffered before forwarding its first bytes");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("File source interrupted");
                }
            }
            int read = (int) Math.min(count, length - position);
            for (int index = 0; index < read; index++) {
                bytes[offset + index] = (byte) ((position + index) % 251);
            }
            checksum.update(bytes, offset, read);
            position += read;
            return read;
        }

        @Override
        public int read() {
            if (position == length) return -1;
            int value = (int) (position++ % 251);
            checksum.update(value);
            return value;
        }

        @Override
        public byte[] readAllBytes() {
            throw new AssertionError("Full-file buffering is forbidden");
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class CountingSink extends OutputStream {
        private final CountDownLatch firstWrite;
        private final CRC32 checksum = new CRC32();
        private long count;
        private boolean closed;
        private int flushes;

        private CountingSink(CountDownLatch firstWrite) {
            this.firstWrite = firstWrite;
        }

        @Override
        public void write(int value) {
            checksum.update(value);
            count++;
            if (firstWrite != null) firstWrite.countDown();
        }

        @Override
        public void write(byte[] bytes, int offset, int length) {
            checksum.update(bytes, offset, length);
            count += length;
            if (firstWrite != null) firstWrite.countDown();
        }

        @Override
        public void close() {
            closed = true;
        }

        @Override
        public void flush() {
            flushes++;
        }
    }
}
