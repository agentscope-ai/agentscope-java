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

import io.agentscope.core.model.ModelSchedulers;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http2.Http2FrameCodec;
import io.netty.handler.codec.http2.Http2StreamChannel;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import io.netty.util.ByteProcessor;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.ByteBufFlux;
import reactor.netty.ByteBufMono;
import reactor.netty.http.Http11SslContextSpec;
import reactor.netty.http.Http2ConnectionLiveness;
import reactor.netty.http.Http2SslContextSpec;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.HttpClientResponse;
import reactor.netty.resources.ConnectionProvider;
import reactor.netty.tcp.SslProvider;
import reactor.netty.transport.ProxyProvider;

/**
 * HTTP transport with demand-driven, non-blocking SSE and NDJSON reads. Share an instance across
 * model calls and close it when its owner shuts down.
 *
 * <p>Connections are reused and expired by idle time. A zero idle connection count disables
 * reuse. This transport verifies TLS by default and can probe quiet HTTP/2 connections with PING.
 */
public final class ReactorNettyHttpTransport implements HttpTransport {

    private static final int MAX_LINE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_REUSED_LINE_BYTES = 64 * 1024;
    private static final int MAX_ERROR_BYTES = 64 * 1024;
    private static final String SSE_DATA = "data:";
    private static final String SSE_DONE = "[DONE]";
    private static final String HTTP2_IDLE = "agentscope-http2-read-idle";
    private static final String HTTP2_PING = "agentscope-http2-ping";

    private final ConnectionProvider connections;
    private final HttpClient client;
    private final HttpClient httpsClient;
    private final HttpTransportConfig config;
    private final Sinks.Empty<Void> closed = Sinks.empty();

    /** Creates a transport using shared Reactor Netty I/O loops and an owned connection pool. */
    public ReactorNettyHttpTransport(HttpTransportConfig config) {
        this.config = Objects.requireNonNull(config, "config");
        var keepAlive = config.getKeepAliveDuration();
        connections =
                config.getMaxIdleConnections() == 0
                        ? ConnectionProvider.newConnection()
                        : ConnectionProvider.builder("agentscope-model-http")
                                .maxConnections(Integer.MAX_VALUE)
                                .pendingAcquireMaxCount(1)
                                .maxIdleTime(keepAlive)
                                .evictInBackground(keepAlive)
                                .lifo()
                                .build();
        var http =
                HttpClient.create(connections)
                        .option(
                                ChannelOption.CONNECT_TIMEOUT_MILLIS,
                                Math.toIntExact(config.getConnectTimeout().toMillis()))
                        .disableRetry(!config.isRetryOnConnectionFailure())
                        .compress(true)
                        .responseTimeout(config.getReadTimeout());
        var writeTimeout = config.getWriteTimeout();
        if (writeTimeout != null && !writeTimeout.isZero()) {
            http =
                    http.doOnConnected(
                            connection ->
                                    connection.addHandlerLast(
                                            new WriteTimeoutHandler(
                                                    writeTimeout.toMillis(),
                                                    TimeUnit.MILLISECONDS)));
        }
        var pingInterval = config.getHttp2PingInterval();
        if (!pingInterval.isZero()) {
            http =
                    http.doOnRequest(
                            (request, connection) -> {
                                if (connection.channel() instanceof Http2StreamChannel stream) {
                                    enableHttp2Ping(stream, pingInterval);
                                }
                            });
        }
        http = configureProxy(http, config.getProxyConfig());
        client =
                config.getHttpVersion() == HttpVersion.HTTP_2
                        ? http.protocol(HttpProtocol.HTTP11, HttpProtocol.H2C)
                        : http;
        httpsClient = configureHttps(http, config);
    }

    private static HttpClient configureHttps(HttpClient client, HttpTransportConfig config) {
        boolean allowHttp2 = config.getHttpVersion() != HttpVersion.HTTP_1_1;
        HttpClient https =
                allowHttp2 ? client.protocol(HttpProtocol.H2, HttpProtocol.HTTP11) : client;
        if (!config.isIgnoreSsl()) {
            return https;
        }
        SslProvider.ProtocolSslContextSpec context =
                allowHttp2
                        ? Http2SslContextSpec.forClient()
                                .configure(
                                        builder ->
                                                builder.trustManager(
                                                        InsecureTrustManagerFactory.INSTANCE))
                        : Http11SslContextSpec.forClient()
                                .configure(
                                        builder ->
                                                builder.trustManager(
                                                        InsecureTrustManagerFactory.INSTANCE));
        // The provider overload leaves hostname verification disabled for this explicit setting.
        return https.secure(SslProvider.builder().sslContext(context).build());
    }

    private static void enableHttp2Ping(Http2StreamChannel stream, Duration interval) {
        // HTTP/2 stream channels and their parent share one event loop.
        var pipeline = stream.parent().pipeline();
        var codec = pipeline.context(Http2FrameCodec.class);
        if (codec == null || pipeline.get(HTTP2_PING) != null) {
            return;
        }
        long intervalNanos = interval.toNanos();
        var liveness =
                new Http2ConnectionLiveness((Http2FrameCodec) codec.handler(), 1, intervalNanos);
        pipeline.addAfter(
                codec.name(),
                HTTP2_IDLE,
                new IdleStateHandler(intervalNanos, 0, 0, TimeUnit.NANOSECONDS));
        pipeline.addAfter(
                HTTP2_IDLE,
                HTTP2_PING,
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext context, Object message) {
                        liveness.receive(message);
                        context.fireChannelRead(message);
                    }

                    @Override
                    public void userEventTriggered(ChannelHandlerContext context, Object event) {
                        if (event instanceof IdleStateEvent idle
                                && idle.state() == IdleState.READER_IDLE) {
                            liveness.check(context);
                        }
                        context.fireUserEventTriggered(event);
                    }

                    @Override
                    public void handlerRemoved(ChannelHandlerContext context) {
                        liveness.cancel();
                    }
                });
    }

    private static HttpClient configureProxy(HttpClient client, ProxyConfig proxy) {
        if (proxy == null) {
            return client.proxyWithSystemProperties();
        }
        var type = ProxyProvider.Proxy.valueOf(proxy.getType().name());
        return client.proxy(
                spec -> {
                    var address =
                            spec.type(type)
                                    .host(proxy.getHost())
                                    .port(proxy.getPort())
                                    .nonProxyHostsPredicate(
                                            socket ->
                                                    socket instanceof InetSocketAddress inet
                                                            && proxy.shouldBypass(
                                                                    inet.getHostString()));
                    if (proxy.hasAuthentication()) {
                        address.username(proxy.getUsername()).password(user -> proxy.getPassword());
                    }
                });
    }

    @Override
    public HttpResponse execute(HttpRequest request) {
        return Mono.defer(
                        () -> send(request).responseSingle(ReactorNettyHttpTransport::readResponse))
                .takeUntilOther(closed.asMono())
                .onErrorMap(error -> transportError("HTTP request failed", error))
                .block();
    }

    private static Mono<HttpResponse> readResponse(HttpClientResponse response, ByteBufMono body) {
        return body.asString()
                .defaultIfEmpty("")
                .map(
                        text -> {
                            var result =
                                    HttpResponse.builder()
                                            .statusCode(response.status().code())
                                            .body(text);
                            response.responseHeaders()
                                    .forEach(
                                            header ->
                                                    result.header(
                                                            header.getKey(), header.getValue()));
                            return result.build();
                        });
    }

    @Override
    public Flux<String> stream(HttpRequest request) {
        var first =
                Objects.requireNonNullElse(
                        config.getResponseTimeout(), HttpTransportConfig.DEFAULT_RESPONSE_TIMEOUT);
        var idle =
                Objects.requireNonNullElse(
                        config.getStreamIdleTimeout(),
                        HttpTransportConfig.DEFAULT_STREAM_IDLE_TIMEOUT);
        return Flux.defer(
                        () -> {
                            var failedStatus = new AtomicInteger();
                            return send(request)
                                    .response(
                                            (response, body) -> {
                                                int status = response.status().code();
                                                if (status < 200 || status >= 300) {
                                                    failedStatus.set(status);
                                                    return errorResponse(status, body);
                                                }
                                                return decode(body, request);
                                            })
                                    .timeout(Mono.delay(first), data -> Mono.delay(idle))
                                    .onErrorMap(
                                            TimeoutException.class,
                                            error -> {
                                                int status = failedStatus.get();
                                                return status == 0
                                                        ? error
                                                        : new HttpTransportException(
                                                                "HTTP request failed with status "
                                                                        + status,
                                                                status,
                                                                null,
                                                                error);
                                            });
                        })
                .takeUntilOther(closed.asMono())
                .onErrorMap(error -> transportError("SSE/NDJSON stream failed", error))
                .publishOn(ModelSchedulers.responses(), config.getResponsePrefetch());
    }

    private HttpClient.ResponseReceiver<?> send(HttpRequest request) {
        URI uri = URI.create(request.getUrl());
        boolean tls = "https".equalsIgnoreCase(uri.getScheme());
        HttpClient http = tls ? httpsClient : client;
        var method = HttpMethod.valueOf(request.getMethod().toUpperCase(Locale.ROOT));
        var content = request.getBody();
        byte[] bytes = content == null ? null : content.getBytes(StandardCharsets.UTF_8);
        var sender =
                http.headers(
                                headers -> {
                                    request.getHeaders().forEach(headers::set);
                                    if (bytes != null) {
                                        headers.set(HttpHeaderNames.CONTENT_LENGTH, bytes.length);
                                        if (!headers.contains(HttpHeaderNames.CONTENT_TYPE)) {
                                            headers.set(
                                                    HttpHeaderNames.CONTENT_TYPE,
                                                    "application/json; charset=utf-8");
                                        }
                                    }
                                })
                        .request(method)
                        .uri(uri.toString());
        return bytes == null
                ? sender
                : sender.send(Mono.fromSupplier(() -> Unpooled.wrappedBuffer(bytes)));
    }

    private static Flux<String> errorResponse(int status, ByteBufFlux body) {
        var error = new byte[MAX_ERROR_BYTES];
        var offset = new int[1];
        return body.map(
                        buffer -> {
                            int size = Math.min(buffer.readableBytes(), error.length - offset[0]);
                            buffer.getBytes(buffer.readerIndex(), error, offset[0], size);
                            offset[0] += size;
                            return offset[0];
                        })
                .takeUntil(size -> size >= error.length)
                .onErrorComplete()
                .thenMany(
                        Flux.defer(
                                () ->
                                        Flux.error(
                                                new HttpTransportException(
                                                        "HTTP request failed with status " + status,
                                                        status,
                                                        new String(
                                                                error,
                                                                0,
                                                                offset[0],
                                                                StandardCharsets.UTF_8)))));
    }

    private static Flux<String> decode(ByteBufFlux body, HttpRequest request) {
        boolean ndjson =
                TransportConstants.STREAM_FORMAT_NDJSON.equals(
                        request.getHeaders().get(TransportConstants.STREAM_FORMAT_HEADER));
        var lines = new Lines(ndjson);
        // Decode before queueing. The inbound ByteBuf is valid only within this synchronous map.
        Flux<String> records =
                body.map(lines::accept)
                        .concatMapIterable(Function.identity(), 1)
                        .concatWith(Mono.fromSupplier(lines::finish));
        return ndjson
                ? records
                : records.takeUntil(SSE_DONE::equals)
                        .filter(data -> request.includesSseDoneMarker() || !SSE_DONE.equals(data));
    }

    private static HttpTransportException transportError(String message, Throwable error) {
        return error instanceof HttpTransportException transport
                ? transport
                : new HttpTransportException(message + ": " + error.getMessage(), error);
    }

    @Override
    public void close() {
        if (closed.tryEmitError(new HttpTransportException("Transport has been closed"))
                .isSuccess()) {
            connections.dispose();
        }
    }

    private static final class Lines {
        private final boolean ndjson;
        private byte[] partial = new byte[0];
        private int size;
        private boolean done;

        private Lines(boolean ndjson) {
            this.ndjson = ndjson;
        }

        private List<String> accept(ByteBuf buffer) {
            List<String> records = new ArrayList<>();
            int end = buffer.writerIndex();
            int start = buffer.readerIndex();
            while (start < end && !done) {
                int delimiter = buffer.forEachByte(start, end - start, ByteProcessor.FIND_CRLF);
                if (delimiter < 0) {
                    append(buffer, start, end - start);
                    break;
                }
                append(buffer, start, delimiter - start);
                String record = finish();
                if (record != null) {
                    records.add(record);
                    done = !ndjson && SSE_DONE.equals(record);
                }
                start = delimiter + 1;
            }
            return records;
        }

        private void append(ByteBuf buffer, int index, int length) {
            if (length > MAX_LINE_BYTES - size) {
                throw new HttpTransportException(
                        "Streaming response line exceeds " + MAX_LINE_BYTES + " bytes");
            }
            if (length > partial.length - size) {
                int capacity = Math.max(size + length, Math.max(256, partial.length * 2));
                partial = Arrays.copyOf(partial, Math.min(capacity, MAX_LINE_BYTES));
            }
            buffer.getBytes(index, partial, size, length);
            size += length;
        }

        private String finish() {
            if (size == 0) {
                return null;
            }
            String line = new String(partial, 0, size, StandardCharsets.UTF_8);
            size = 0;
            if (partial.length > MAX_REUSED_LINE_BYTES) {
                partial = new byte[0];
            }
            if (ndjson) {
                return line;
            }
            if (!line.startsWith(SSE_DATA)) {
                return null;
            }
            String data = line.substring(SSE_DATA.length()).trim();
            return data.isEmpty() ? null : data;
        }
    }
}
