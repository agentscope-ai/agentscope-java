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
package io.agentscope.extensions.sandbox.kubernetes.client.internal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.extensions.sandbox.kubernetes.client.Filesystem;
import io.agentscope.extensions.sandbox.kubernetes.client.exceptions.SandboxRequestException;
import io.agentscope.extensions.sandbox.kubernetes.client.internal.strategy.ConnectionStrategy;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FilesystemStreamingTest {

    private HttpServer server;
    private ExecutorService executor;
    private SandboxConnector connector;
    private Filesystem files;
    private final List<CountDownLatch> waits = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        ConnectionStrategy strategy = mock(ConnectionStrategy.class);
        when(strategy.connect()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
        when(strategy.shouldInjectRouterHeaders()).thenReturn(true);
        connector = new SandboxConnector(strategy, "sandbox-1", "test-ns", 8888);
        connector.connect();
        files = new Filesystem(connector);
    }

    @AfterEach
    void tearDown() throws Exception {
        waits.forEach(CountDownLatch::countDown);
        connector.close();
        server.stop(0);
        executor.shutdownNow();
        assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS));
    }

    @Test
    void uploadStreamsMultipartBeforeReadingTheWholeInputAndPreservesHeaders() {
        CountDownLatch receivedPayload = new CountDownLatch(1);
        GeneratedInput source = new GeneratedInput(2 * 1024 * 1024, receivedPayload);
        AtomicInteger inputPositionAtFirstPayload = new AtomicInteger(-1);
        AtomicReference<byte[]> received = new AtomicReference<>();
        AtomicReference<String> contentType = new AtomicReference<>();
        AtomicReference<List<String>> headers = new AtomicReference<>();
        start(
                exchange -> {
                    contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
                    headers.set(
                            Arrays.asList(
                                    exchange.getRequestMethod(),
                                    exchange.getRequestHeaders().getFirst("X-Sandbox-ID"),
                                    exchange.getRequestHeaders().getFirst("X-Sandbox-Namespace"),
                                    exchange.getRequestHeaders().getFirst("X-Sandbox-Port")));
                    ByteArrayOutputStream body = new ByteArrayOutputStream();
                    byte[] chunk = new byte[4096];
                    int count;
                    while ((count = exchange.getRequestBody().read(chunk)) != -1) {
                        body.write(chunk, 0, count);
                        if (body.size() > 1024 && receivedPayload.getCount() != 0) {
                            inputPositionAtFirstPayload.set(source.position);
                            receivedPayload.countDown();
                        }
                    }
                    received.set(body.toByteArray());
                    reply(exchange, 200, "ok");
                });
        files.write("reports/结果 \"data\".bin", source, source.length);

        assertFalse(source.closed);
        assertTrue(inputPositionAtFirstPayload.get() >= 0);
        assertTrue(inputPositionAtFirstPayload.get() < source.length);
        assertEquals(List.of("POST", "sandbox-1", "test-ns", "8888"), headers.get());
        String boundary = contentType.get().substring(contentType.get().indexOf("boundary=") + 9);
        byte[] prefix =
                ("--"
                                + boundary
                                + "\r\n"
                                + "Content-Disposition: form-data; name=\"file\";"
                                + " filename=\"reports/结果 \\\"data\\\".bin\"\r\n"
                                + "Content-Type: application/octet-stream\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8);
        byte[] suffix = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(prefix, Arrays.copyOf(received.get(), prefix.length));
        assertArrayEquals(
                suffix,
                Arrays.copyOfRange(
                        received.get(),
                        received.get().length - suffix.length,
                        received.get().length));
        byte[] expected = generatedBytes(source.length);
        assertArrayEquals(
                expected,
                Arrays.copyOfRange(
                        received.get(), prefix.length, received.get().length - suffix.length));
    }

    @Test
    void downloadDeliversTheFirstBytesBeforeTheServerFinishesAndKeepsTheSinkOpen() {
        CountDownLatch firstWrite = latch();
        byte[] expected = generatedBytes(2 * 1024 * 1024);
        AtomicReference<String> rawPath = new AtomicReference<>();
        TrackingOutput sink = new TrackingOutput(firstWrite);
        start(
                exchange -> {
                    rawPath.set(exchange.getRequestURI().getRawPath());
                    exchange.sendResponseHeaders(200, expected.length);
                    try (OutputStream output = exchange.getResponseBody()) {
                        output.write(expected, 0, 8192);
                        output.flush();
                        await(firstWrite);
                        output.write(expected, 8192, expected.length - 8192);
                    }
                });

        files.read("reports/结果 data.bin", sink);

        assertEquals("/download/reports%2F%E7%BB%93%E6%9E%9C%20data.bin", rawPath.get());
        assertArrayEquals(expected, sink.toByteArray());
        assertFalse(sink.closed);
        assertEquals(0, sink.flushes);
    }

    @Test
    void httpErrorsDoNotRetryOrWriteErrorBodiesToTheSink() {
        AtomicInteger requests = new AtomicInteger();
        start(
                exchange -> {
                    requests.incrementAndGet();
                    exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
                    reply(exchange, 503, "server error");
                });
        TrackingInput source = new TrackingInput(new byte[] {1, 2, 3});
        TrackingOutput sink = new TrackingOutput(null);

        assertEquals(
                503,
                assertThrows(
                                SandboxRequestException.class,
                                () -> files.write("data.bin", source, 3))
                        .getStatusCode());
        assertEquals(
                503,
                assertThrows(SandboxRequestException.class, () -> files.read("data.bin", sink))
                        .getStatusCode());
        assertEquals(2, requests.get());
        assertEquals(0, sink.size());
        assertFalse(source.closed);
        assertFalse(sink.closed);
    }

    @Test
    void downloadsFollowGatewayNormalizationButUploadsNeverFollowRedirects() {
        AtomicInteger redirected = new AtomicInteger();
        start(
                exchange -> {
                    String path = exchange.getRequestURI().getRawPath();
                    exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
                    if (path.endsWith("%2Fdata.bin") || path.equals("/upload")) {
                        exchange.getResponseHeaders().add("Location", "/download/target/data.bin");
                        reply(exchange, path.contains("302") ? 302 : 307, "redirect body");
                    } else {
                        redirected.incrementAndGet();
                        reply(exchange, 200, "file bytes");
                    }
                });
        for (String path : List.of("302/data.bin", "307/data.bin")) {
            TrackingOutput sink = new TrackingOutput(null);
            files.read(path, sink);
            assertEquals("file bytes", sink.toString(StandardCharsets.UTF_8));
            assertFalse(sink.closed);
        }
        assertEquals(
                307,
                assertThrows(
                                SandboxRequestException.class,
                                () ->
                                        files.write(
                                                "data.bin",
                                                new ByteArrayInputStream(new byte[] {1}),
                                                1))
                        .getStatusCode());
        assertEquals(2, redirected.get());
    }

    @Test
    void uploadRejectsMismatchedLengthsAndDoesNotCloseTheSource() {
        AtomicInteger requests = new AtomicInteger();
        start(
                exchange -> {
                    requests.incrementAndGet();
                    try {
                        exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
                        reply(exchange, 200, "ok");
                    } catch (IOException expected) {
                        exchange.close();
                    }
                });
        for (long length : new long[] {0, 2}) {
            TrackingInput source = new TrackingInput(new byte[] {1});
            assertThrows(
                    SandboxRequestException.class, () -> files.write("data.bin", source, length));
            assertFalse(source.closed);
        }
        assertTrue(requests.get() <= 2);
        assertThrows(
                IllegalArgumentException.class,
                () -> files.write("data.bin", InputStream.nullInputStream(), -1));
        assertThrows(
                NullPointerException.class, () -> files.write("data.bin", (InputStream) null, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> files.write("../data.bin", InputStream.nullInputStream(), 0));
    }

    @Test
    void emptyUploadsAreValidAndAnEarlySuccessCannotHideUnreadContent() {
        AtomicInteger requests = new AtomicInteger();
        start(
                exchange -> {
                    if (requests.getAndIncrement() == 0) {
                        exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
                    }
                    reply(exchange, 200, "ok");
                });
        TrackingInput empty = new TrackingInput(new byte[0]);
        files.write("empty.bin", empty, 0);
        assertFalse(empty.closed);
        // The runtime may respond without reading the request. Such a response must not be
        // mistaken for a completed upload if publication is still waiting on caller input.
        CountDownLatch release = latch();
        InputStream blocked =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        await(release);
                        return -1;
                    }
                };
        try {
            assertThrows(
                    SandboxRequestException.class,
                    () -> files.write("data.bin", blocked, 1, Duration.ofMillis(500), false));
        } finally {
            release.countDown();
        }
    }

    @Test
    void downloadReportsTruncationAndSinkFailuresWithoutRetry() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        try (ServerSocket rawServer = new ServerSocket()) {
            rawServer.bind(new InetSocketAddress("127.0.0.1", 0));
            rawServer.setSoTimeout(3000);
            Future<?> serving =
                    executor.submit(
                            () -> {
                                for (int response = 0; response < 2; response++) {
                                    try (Socket connection = rawServer.accept()) {
                                        connection.setSoTimeout(3000);
                                        BufferedReader input =
                                                new BufferedReader(
                                                        new InputStreamReader(
                                                                connection.getInputStream(),
                                                                StandardCharsets.US_ASCII));
                                        String line;
                                        while ((line = input.readLine()) != null
                                                && !line.isEmpty()) {}
                                        requests.incrementAndGet();
                                        OutputStream output = connection.getOutputStream();
                                        output.write(
                                                ("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n"
                                                                + "Connection: close\r\n\r\n")
                                                        .getBytes(StandardCharsets.US_ASCII));
                                        output.write(
                                                response == 0
                                                        ? new byte[] {1}
                                                        : new byte[] {1, 2, 3, 4});
                                        output.flush();
                                        // A real socket EOF is required: HttpServer can keep its
                                        // connection alive
                                        // when its fixed-length response stream rejects a short
                                        // body on close.
                                        connection.shutdownOutput();
                                    }
                                }
                                return null;
                            });
            ConnectionStrategy strategy = mock(ConnectionStrategy.class);
            when(strategy.connect()).thenReturn("http://127.0.0.1:" + rawServer.getLocalPort());
            connector.close();
            connector = new SandboxConnector(strategy, "sandbox-1", "test-ns", 8888);
            connector.connect();
            files = new Filesystem(connector);
            TrackingOutput partial = new TrackingOutput(null);
            SandboxRequestException truncated =
                    assertThrows(
                            SandboxRequestException.class,
                            () ->
                                    files.read(
                                            "truncated.bin",
                                            partial,
                                            Duration.ofSeconds(3),
                                            false));
            assertTrue(truncated.getCause() instanceof IOException);
            assertFalse(truncated.getCause() instanceof HttpTimeoutException);
            assertArrayEquals(new byte[] {1}, partial.toByteArray());
            IOException failure = new IOException("sink failed");
            OutputStream failedSink =
                    new OutputStream() {
                        @Override
                        public void write(int value) throws IOException {
                            throw failure;
                        }
                    };
            SandboxRequestException result =
                    assertThrows(
                            SandboxRequestException.class,
                            () ->
                                    files.read(
                                            "failed.bin",
                                            failedSink,
                                            Duration.ofSeconds(3),
                                            false));
            assertTrue(hasCause(result, failure));
            serving.get(3, TimeUnit.SECONDS);
            assertEquals(2, requests.get());
            assertFalse(partial.closed);
            assertEquals(0, partial.flushes);
        }
    }

    @Test
    void deadlineStillAppliesAfterResponseHeadersAndPartialBody() {
        CountDownLatch release = latch();
        AtomicInteger requests = new AtomicInteger();
        start(
                exchange -> {
                    requests.incrementAndGet();
                    exchange.sendResponseHeaders(200, 0);
                    try (OutputStream output = exchange.getResponseBody()) {
                        output.write(1);
                        output.flush();
                        await(release);
                    }
                });
        TrackingOutput sink = new TrackingOutput(null);
        long start = System.nanoTime();
        SandboxRequestException error =
                assertThrows(
                        SandboxRequestException.class,
                        () -> files.read("stalled.bin", sink, Duration.ofMillis(800), false));
        assertTrue(error.getCause() instanceof HttpTimeoutException);
        assertTrue(
                Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(4)) < 0);
        assertEquals(1, requests.get());
        assertEquals(1, sink.size());
        assertFalse(sink.closed);
        assertEquals(0, sink.flushes);
    }

    @Test
    void uploadDeadlineCancelsAStalledSourceWithoutClosingIt() {
        CountDownLatch release = latch();
        AtomicBoolean closed = new AtomicBoolean();
        start(
                exchange -> {
                    try {
                        exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
                        reply(exchange, 200, "ok");
                    } catch (IOException expected) {
                        exchange.close();
                    }
                });
        InputStream source =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        await(release);
                        return -1;
                    }

                    @Override
                    public void close() {
                        closed.set(true);
                    }
                };
        long start = System.nanoTime();
        try {
            SandboxRequestException error =
                    assertThrows(
                            SandboxRequestException.class,
                            () ->
                                    files.write(
                                            "data.bin", source, 1, Duration.ofMillis(800), false));
            assertTrue(error.getCause() instanceof HttpTimeoutException);
            assertTrue(
                    Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(4))
                            < 0);
            assertFalse(closed.get());
        } finally {
            release.countDown();
        }
    }

    @Test
    void deadlineIncludesBlockedSinkWritesWithoutTakingOwnershipOfTheSink() {
        CountDownLatch release = latch();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch returned = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        AtomicBoolean closed = new AtomicBoolean();
        start(exchange -> reply(exchange, 200, "payload"));
        OutputStream sink =
                new OutputStream() {
                    @Override
                    public void write(int value) throws IOException {
                        throw new AssertionError("The transfer should write chunks");
                    }

                    @Override
                    public void write(byte[] bytes, int offset, int length) throws IOException {
                        writes.incrementAndGet();
                        entered.countDown();
                        try {
                            await(release);
                        } finally {
                            returned.countDown();
                        }
                    }

                    @Override
                    public void close() {
                        closed.set(true);
                    }
                };
        long start = System.nanoTime();
        try {
            SandboxRequestException error =
                    assertThrows(
                            SandboxRequestException.class,
                            () -> files.read("slow-sink.bin", sink, Duration.ofMillis(800), false));
            assertTrue(error.getCause() instanceof HttpTimeoutException);
            assertEquals(0, entered.getCount());
            assertTrue(
                    Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(4))
                            < 0);
            assertFalse(closed.get());
        } finally {
            release.countDown();
            try {
                assertTrue(returned.await(3, TimeUnit.SECONDS));
                assertEquals(1, writes.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    @Test
    void interruptionCancelsTheBodyExchangeAndPreservesTheCallerInterruptFlag() throws Exception {
        CountDownLatch release = latch();
        CountDownLatch firstWrite = new CountDownLatch(1);
        start(
                exchange -> {
                    exchange.sendResponseHeaders(200, 0);
                    try (OutputStream output = exchange.getResponseBody()) {
                        output.write(1);
                        output.flush();
                        await(release);
                    }
                });
        TrackingOutput sink = new TrackingOutput(firstWrite);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread caller =
                new Thread(
                        () -> {
                            try {
                                files.read("data.bin", sink);
                            } catch (Throwable error) {
                                failure.set(error);
                                interrupted.set(Thread.currentThread().isInterrupted());
                            }
                        });
        caller.start();
        try {
            assertTrue(firstWrite.await(3, TimeUnit.SECONDS));
            caller.interrupt();
            caller.join(3000);
            assertFalse(caller.isAlive());
            assertNotNull(failure.get());
            assertTrue(failure.get() instanceof SandboxRequestException);
            assertTrue(interrupted.get());
            assertFalse(sink.closed);
        } finally {
            release.countDown();
            caller.interrupt();
            caller.join(3000);
        }
    }

    private void start(HttpHandler handler) {
        server.createContext("/", handler);
        server.start();
    }

    private CountDownLatch latch() {
        CountDownLatch latch = new CountDownLatch(1);
        waits.add(latch);
        return latch;
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IOException("Timed out waiting for test peer");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    private static boolean hasCause(Throwable error, Throwable expected) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause == expected) {
                return true;
            }
        }
        return false;
    }

    private static byte[] generatedBytes(int length) {
        byte[] bytes = new byte[length];
        for (int index = 0; index < length; index++) {
            bytes[index] = (byte) (index % 251);
        }
        return bytes;
    }

    private static final class GeneratedInput extends InputStream {
        private final int length;
        private final CountDownLatch receivedPayload;
        private volatile int position;
        private boolean closed;

        private GeneratedInput(int length, CountDownLatch receivedPayload) {
            this.length = length;
            this.receivedPayload = receivedPayload;
        }

        @Override
        public int read(byte[] bytes, int offset, int requested) throws IOException {
            if (position == length) {
                return -1;
            }
            // JDK 17's publisher reads ahead in 16 KiB buffers on its sequential scheduler.
            // Gate beyond that window while half the source is still unread; a complete-file
            // buffer cannot pass this handshake.
            if (position >= length / 2) {
                await(receivedPayload);
            }
            int count = Math.min(requested, length - position);
            for (int index = 0; index < count; index++) {
                bytes[offset + index] = (byte) ((position + index) % 251);
            }
            position += count;
            return count;
        }

        @Override
        public int read() {
            return position == length ? -1 : position++ % 251;
        }

        @Override
        public byte[] readAllBytes() {
            throw new AssertionError("The streaming upload must not buffer the complete file");
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class TrackingInput extends ByteArrayInputStream {
        private boolean closed;

        private TrackingInput(byte[] content) {
            super(content);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class TrackingOutput extends ByteArrayOutputStream {
        private final CountDownLatch firstWrite;
        private boolean closed;
        private int flushes;

        private TrackingOutput(CountDownLatch firstWrite) {
            this.firstWrite = firstWrite;
        }

        @Override
        public synchronized void write(byte[] bytes, int offset, int length) {
            super.write(bytes, offset, length);
            if (firstWrite != null) {
                firstWrite.countDown();
            }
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
