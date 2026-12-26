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
package io.agentscope.extensions.sandbox.kubernetes.client.internal.strategy;

import io.fabric8.kubernetes.client.http.AsyncBody;
import io.fabric8.kubernetes.client.http.HttpClient;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;
import io.fabric8.kubernetes.client.http.WebSocket;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Adds upstream backpressure to Fabric8's port-forward WebSockets. */
final class BoundedPortForwardHttpClient implements HttpClient {

    private final HttpClient delegate;

    BoundedPortForwardHttpClient(HttpClient delegate) {
        this.delegate = delegate;
    }

    @Override
    public WebSocket.Builder newWebSocketBuilder() {
        WebSocket.Builder builder = delegate.newWebSocketBuilder();
        return new WebSocket.Builder() {
            @Override
            public CompletableFuture<WebSocket> buildAsync(WebSocket.Listener listener) {
                AtomicReference<BoundedWebSocket> socket = new AtomicReference<>();
                CompletableFuture<WebSocket> result = new CompletableFuture<>();
                CompletableFuture<WebSocket> handshake =
                        builder.buildAsync(
                                new WebSocket.Listener() {
                                    @Override
                                    public void onOpen(WebSocket webSocket) {
                                        BoundedWebSocket bounded =
                                                new BoundedWebSocket(webSocket, listener);
                                        socket.set(bounded);
                                        if (result.isCancelled()) {
                                            bounded.sendClose(1001, "Port-forward cancelled");
                                        } else {
                                            listener.onOpen(bounded);
                                        }
                                    }

                                    @Override
                                    public void onMessage(WebSocket webSocket, String text) {
                                        listener.onMessage(socket.get(), text);
                                    }

                                    @Override
                                    public void onMessage(WebSocket webSocket, ByteBuffer bytes) {
                                        listener.onMessage(socket.get(), bytes);
                                    }

                                    @Override
                                    public void onClose(
                                            WebSocket webSocket, int code, String reason) {
                                        BoundedWebSocket bounded = socket.get();
                                        if (bounded != null) {
                                            bounded.markClosed();
                                        }
                                        listener.onClose(
                                                bounded != null ? bounded : webSocket,
                                                code,
                                                reason);
                                    }

                                    @Override
                                    public void onError(WebSocket webSocket, Throwable error) {
                                        BoundedWebSocket bounded = socket.get();
                                        if (bounded != null) {
                                            bounded.markClosed();
                                        }
                                        listener.onError(
                                                bounded != null ? bounded : webSocket, error);
                                    }
                                });
                handshake.whenComplete(
                        (webSocket, error) -> {
                            if (error != null) {
                                result.completeExceptionally(error);
                            } else if (!result.complete(socket.get())) {
                                socket.get().sendClose(1001, "Port-forward cancelled");
                            }
                        });
                result.whenComplete(
                        (webSocket, error) -> {
                            if (result.isCancelled()) {
                                handshake.cancel(true);
                                BoundedWebSocket bounded = socket.get();
                                if (bounded != null) {
                                    bounded.sendClose(1001, "Port-forward cancelled");
                                }
                            }
                        });
                return result;
            }

            @Override
            public WebSocket.Builder subprotocol(String protocol) {
                builder.subprotocol(protocol);
                return this;
            }

            @Override
            public WebSocket.Builder header(String name, String value) {
                builder.header(name, value);
                return this;
            }

            @Override
            public WebSocket.Builder setHeader(String name, String value) {
                builder.setHeader(name, value);
                return this;
            }

            @Override
            public WebSocket.Builder uri(URI uri) {
                builder.uri(uri);
                return this;
            }

            @Override
            public WebSocket.Builder connectTimeout(long timeout, TimeUnit unit) {
                builder.connectTimeout(timeout, unit);
                return this;
            }
        };
    }

    static final class BoundedWebSocket implements WebSocket {
        static final long MAX_PENDING_BYTES = 1024 * 1024;
        private final WebSocket delegate;
        private final Listener listener;
        private final Object monitor = new Object();
        private boolean closed;

        BoundedWebSocket(WebSocket delegate, Listener listener) {
            this.delegate = delegate;
            this.listener = listener;
        }

        @Override
        public boolean send(ByteBuffer buffer) {
            // Fabric8's pumper has a single writer and sends frames of at most 4096 bytes.
            // Waiting here backpressures its local socket instead of growing the HTTP queue.
            boolean interrupted = false;
            synchronized (monitor) {
                try {
                    while (!closed
                            && delegate.queueSize() > MAX_PENDING_BYTES - buffer.remaining()) {
                        monitor.wait(5);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    closed = true;
                    interrupted = true;
                }
                if (closed && !interrupted) {
                    return false;
                }
            }
            if (interrupted) {
                delegate.sendClose(1001, "Port-forward interrupted");
                listener.onError(this, new InterruptedIOException("Port-forward interrupted"));
                return false;
            }
            if (!delegate.send(buffer)) {
                markClosed();
                delegate.sendClose(1011, "Port-forward WebSocket send failed");
                listener.onError(this, new IOException("Port-forward WebSocket send failed"));
                return false;
            }
            return true;
        }

        void markClosed() {
            synchronized (monitor) {
                closed = true;
                monitor.notifyAll();
            }
        }

        @Override
        public boolean sendClose(int code, String reason) {
            markClosed();
            return delegate.sendClose(code, reason);
        }

        @Override
        public long queueSize() {
            return delegate.queueSize();
        }

        @Override
        public void request() {
            delegate.request();
        }
    }

    @Override
    public DerivedClientBuilder newBuilder() {
        return delegate.newBuilder();
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, Class<T> type) {
        return delegate.sendAsync(request, type);
    }

    @Override
    public CompletableFuture<HttpResponse<AsyncBody>> consumeBytes(
            HttpRequest request, AsyncBody.Consumer<List<ByteBuffer>> consumer) {
        return delegate.consumeBytes(request, consumer);
    }

    @Override
    public HttpRequest.Builder newHttpRequestBuilder() {
        return delegate.newHttpRequestBuilder();
    }

    @Override
    public boolean isClosed() {
        return delegate.isClosed();
    }

    @Override
    public void close() {
        // This adapter only borrows the caller-owned Kubernetes client's transport.
    }
}
