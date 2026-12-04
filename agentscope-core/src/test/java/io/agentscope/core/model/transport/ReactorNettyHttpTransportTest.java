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
package io.agentscope.core.model.transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2PingFrame;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.ByteBufFlux;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.server.HttpServer;
import reactor.netty.http.server.HttpServerResponse;
import reactor.test.StepVerifier;

@Timeout(20)
class ReactorNettyHttpTransportTest {
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(10);

    @Test
    void decodesSplitUtf8CrLfAndDoneWithDownstreamDemand() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            String body =
                    ": comment\r\ndata: 😀\r\n\r\ndata: second\r\n"
                            + "data: [DONE]\r\ndata: ignored\r\n";
            server.enqueue(new MockResponse().setChunkedBody(body, 1));
            server.enqueue(new MockResponse().setChunkedBody(body, 2));
            server.enqueue(new MockResponse().setChunkedBody("{\"n\":1}\r\n{\"n\":2}", 1));
            var transport =
                    new ReactorNettyHttpTransport(
                            HttpTransportConfig.builder().responsePrefetch(1).build());
            try {
                var request =
                        HttpRequest.builder()
                                .url(server.url("/").toString())
                                .includeSseDoneMarker(true)
                                .build();
                StepVerifier.create(transport.stream(request), 0)
                        .thenRequest(1)
                        .expectNext("😀")
                        .expectNoEvent(Duration.ofMillis(100))
                        .thenRequest(2)
                        .expectNext("second", "[DONE]")
                        .expectComplete()
                        .verify(VERIFY_TIMEOUT);
                StepVerifier.create(transport.stream(request(server.url("/").toString())))
                        .expectNext("😀", "second")
                        .expectComplete()
                        .verify(VERIFY_TIMEOUT);
                StepVerifier.create(
                                transport.stream(
                                        HttpRequest.builder()
                                                .url(server.url("/").toString())
                                                .header(
                                                        TransportConstants.STREAM_FORMAT_HEADER,
                                                        TransportConstants.STREAM_FORMAT_NDJSON)
                                                .build()))
                        .expectNext("{\"n\":1}", "{\"n\":2}")
                        .expectComplete()
                        .verify(VERIFY_TIMEOUT);
            } finally {
                transport.close();
            }
        }
    }

    @Test
    void preservesHttpStatusAndDoesNotReplayAPostOnDisconnect() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(new MockResponse().setResponseCode(429).setBody("rate limited"));
            server.enqueue(
                    new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
            var transport =
                    new ReactorNettyHttpTransport(
                            HttpTransportConfig.builder().retryOnConnectionFailure(false).build());
            try {
                var request =
                        HttpRequest.builder()
                                .url(server.url("/").toString())
                                .method("POST")
                                .body("{\"input\":\"😀\"}")
                                .build();
                StepVerifier.create(transport.stream(request))
                        .expectErrorSatisfies(
                                error -> {
                                    var http =
                                            assertInstanceOf(HttpTransportException.class, error);
                                    assertEquals(429, http.getStatusCode());
                                    assertEquals("rate limited", http.getResponseBody());
                                })
                        .verify(VERIFY_TIMEOUT);
                assertEquals(
                        "{\"input\":\"😀\"}",
                        server.takeRequest(2, TimeUnit.SECONDS).getBody().readUtf8());
                StepVerifier.create(transport.stream(request))
                        .expectError(HttpTransportException.class)
                        .verify(VERIFY_TIMEOUT);
                assertEquals(2, server.getRequestCount());
            } finally {
                transport.close();
            }
        }
    }

    @Test
    void boundsStreamingLinesAndHttpErrorBodies() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(
                    new MockResponse()
                            .setChunkedBody("data: " + "x".repeat(4 * 1024 * 1024), 4096));
            server.enqueue(
                    new MockResponse()
                            .setResponseCode(503)
                            .setChunkedBody("x".repeat(128 * 1024), 4096));
            var transport = new ReactorNettyHttpTransport(HttpTransportConfig.defaults());
            try {
                var request = request(server.url("/").toString());
                StepVerifier.create(transport.stream(request))
                        .expectErrorMessage("Streaming response line exceeds 4194304 bytes")
                        .verify(VERIFY_TIMEOUT);
                StepVerifier.create(transport.stream(request))
                        .expectErrorSatisfies(
                                error -> {
                                    var http =
                                            assertInstanceOf(HttpTransportException.class, error);
                                    assertEquals(503, http.getStatusCode());
                                    assertEquals(64 * 1024, http.getResponseBody().length());
                                })
                        .verify(VERIFY_TIMEOUT);
            } finally {
                transport.close();
            }
        }
    }

    @Test
    void cancelsConnectionsBeforeHeadersAndWhileReadingBody() throws Exception {
        var accepted = new CountDownLatch(1);
        var beforeClosed = new CountDownLatch(1);
        var bodyClosed = new CountDownLatch(1);
        var server =
                HttpServer.create()
                        .host("127.0.0.1")
                        .handle(
                                (request, response) -> {
                                    if (request.uri().equals("/headers")) {
                                        request.withConnection(
                                                connection ->
                                                        connection.onDispose(
                                                                beforeClosed::countDown));
                                        accepted.countDown();
                                        return Mono.never();
                                    }
                                    return send(
                                                    response,
                                                    Flux.concat(
                                                            Mono.just("data: ready\n\n"),
                                                            Flux.never()))
                                            .doOnCancel(bodyClosed::countDown);
                                })
                        .bindNow();
        var transport = new ReactorNettyHttpTransport(HttpTransportConfig.defaults());
        try {
            var request = transport.stream(request(url(server.port(), "/headers"))).subscribe();
            try {
                assertTrue(accepted.await(5, TimeUnit.SECONDS));
            } finally {
                request.dispose();
            }
            assertTrue(beforeClosed.await(5, TimeUnit.SECONDS));
            StepVerifier.create(transport.stream(request(url(server.port(), "/body"))))
                    .expectNext("ready")
                    .thenCancel()
                    .verify(VERIFY_TIMEOUT);
            assertTrue(bodyClosed.await(5, TimeUnit.SECONDS));
        } finally {
            transport.close();
            server.disposeNow();
        }
    }

    @Test
    void timesOutWaitingForFirstChunkAndForNextChunk() throws InterruptedException {
        var closed = new CountDownLatch(2);
        var server =
                HttpServer.create()
                        .host("127.0.0.1")
                        .handle(
                                (request, response) -> {
                                    Flux<String> chunks =
                                            request.uri().equals("/first")
                                                    ? Flux.never()
                                                    : Flux.concat(
                                                            Mono.just("data: ready\n\n"),
                                                            Flux.never());
                                    return response.sendHeaders()
                                            .then(
                                                    send(response, chunks)
                                                            .doOnCancel(closed::countDown));
                                })
                        .bindNow();
        var transport =
                new ReactorNettyHttpTransport(
                        HttpTransportConfig.builder()
                                .responseTimeout(Duration.ofSeconds(1))
                                .streamIdleTimeout(Duration.ofMillis(300))
                                .build());
        try {
            StepVerifier.create(transport.stream(request(url(server.port(), "/first"))))
                    .expectErrorSatisfies(ReactorNettyHttpTransportTest::assertTimeout)
                    .verify(VERIFY_TIMEOUT);
            StepVerifier.create(transport.stream(request(url(server.port(), "/next"))))
                    .expectNext("ready")
                    .expectErrorSatisfies(ReactorNettyHttpTransportTest::assertTimeout)
                    .verify(VERIFY_TIMEOUT);
            assertTrue(closed.await(5, TimeUnit.SECONDS));
        } finally {
            transport.close();
            server.disposeNow();
        }
    }

    @Test
    void reads128LongResponsesConcurrentlyAndClosesActiveStreams() {
        int concurrency = 128;
        var requests = new AtomicInteger();
        var ready = Sinks.<Void>empty();
        var server =
                HttpServer.create()
                        .host("127.0.0.1")
                        .handle(
                                (request, response) -> {
                                    if (requests.incrementAndGet() == concurrency)
                                        ready.tryEmitEmpty();
                                    return send(
                                            response,
                                            ready.asMono()
                                                    .thenMany(
                                                            Flux.concat(
                                                                    Mono.just("data: ready\n\n"),
                                                                    Flux.never())));
                                })
                        .bindNow();
        var transport = new ReactorNettyHttpTransport(HttpTransportConfig.defaults());
        try {
            var received = new AtomicInteger();
            var closed = new AtomicInteger();
            var streams =
                    Flux.range(0, concurrency)
                            .flatMap(
                                    index ->
                                            transport.stream(request(url(server.port(), "/")))
                                                    .onErrorResume(
                                                            error -> {
                                                                assertInstanceOf(
                                                                        HttpTransportException
                                                                                .class,
                                                                        error);
                                                                assertEquals(
                                                                        "Transport has been closed",
                                                                        error.getMessage());
                                                                closed.incrementAndGet();
                                                                return Flux.empty();
                                                            }),
                                    concurrency);
            StepVerifier.create(streams.doOnNext(data -> received.incrementAndGet()))
                    .expectNextCount(concurrency)
                    .then(transport::close)
                    .expectComplete()
                    .verify(VERIFY_TIMEOUT);
            assertEquals(concurrency, received.get());
            assertEquals(concurrency, requests.get());
            assertEquals(concurrency, closed.get());
        } finally {
            transport.close();
            server.disposeNow();
        }
    }

    @Test
    void supportsExplicitCleartextHttp2Upgrade() {
        var server =
                HttpServer.create()
                        .host("127.0.0.1")
                        .protocol(HttpProtocol.H2C, HttpProtocol.HTTP11)
                        .handle(
                                (request, response) ->
                                        send(
                                                response,
                                                Flux.just(
                                                        "data: "
                                                                + request.version().text()
                                                                + "\n\ndata: [DONE]\n\n")))
                        .bindNow();
        var transport =
                new ReactorNettyHttpTransport(
                        HttpTransportConfig.builder().httpVersion(HttpVersion.HTTP_2).build());
        try {
            StepVerifier.create(transport.stream(request(url(server.port(), "/"))))
                    .expectNext("HTTP/2.0")
                    .expectComplete()
                    .verify(VERIFY_TIMEOUT);
        } finally {
            transport.close();
            server.disposeNow();
        }
    }

    @Test
    void keepsAQuietHttp2StreamAliveWithAcknowledgedPings() {
        var pings = new AtomicInteger();
        var finished = Sinks.<Void>empty();
        var server =
                HttpServer.create()
                        .host("127.0.0.1")
                        .protocol(HttpProtocol.H2C, HttpProtocol.HTTP11)
                        .handle(
                                (request, response) -> {
                                    if (request.uri().equals("/warmup")) {
                                        // Reading to EOF keeps the upgraded connection available
                                        // for the next request.
                                        return response.sendString(Mono.just("data: warmup\n\n"));
                                    }
                                    request.withConnection(
                                            connection -> {
                                                var pipeline =
                                                        connection.channel().parent().pipeline();
                                                var codec = pipeline.context(Http2FrameCodec.class);
                                                pipeline.addAfter(
                                                        codec.name(),
                                                        "observe-pings",
                                                        new ChannelInboundHandlerAdapter() {
                                                            @Override
                                                            public void channelRead(
                                                                    ChannelHandlerContext context,
                                                                    Object message) {
                                                                if (message
                                                                                instanceof
                                                                                Http2PingFrame ping
                                                                        && !ping.ack()
                                                                        && pings.incrementAndGet()
                                                                                == 3) {
                                                                    finished.tryEmitEmpty();
                                                                }
                                                                context.fireChannelRead(message);
                                                            }
                                                        });
                                            });
                                    return send(
                                            response,
                                            Mono.just("data: ready\n\n")
                                                    .concatWith(
                                                            finished.asMono()
                                                                    .thenReturn(
                                                                            "data: [DONE]\n\n")));
                                })
                        .bindNow();
        var transport =
                new ReactorNettyHttpTransport(
                        HttpTransportConfig.builder()
                                .httpVersion(HttpVersion.HTTP_2)
                                .http2PingInterval(Duration.ofMillis(150))
                                .build());
        try {
            StepVerifier.create(transport.stream(request(url(server.port(), "/warmup"))))
                    .expectNext("warmup")
                    .expectComplete()
                    .verify(VERIFY_TIMEOUT);
            StepVerifier.create(transport.stream(request(url(server.port(), "/"))))
                    .expectNext("ready")
                    .expectComplete()
                    .verify(VERIFY_TIMEOUT);
            assertEquals(3, pings.get());
        } finally {
            transport.close();
            server.disposeNow();
        }
    }

    private static void assertTimeout(Throwable error) {
        assertInstanceOf(
                TimeoutException.class,
                assertInstanceOf(HttpTransportException.class, error).getCause());
    }

    private static Mono<Void> send(HttpServerResponse response, Flux<String> chunks) {
        return response.send(ByteBufFlux.fromString(chunks), buffer -> true).then();
    }

    private static HttpRequest request(String url) {
        return HttpRequest.builder().url(url).build();
    }

    private static String url(int port, String path) {
        return "http://127.0.0.1:" + port + path;
    }
}
