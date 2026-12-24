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
package io.agentscope.core.tool.mcp;

import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.PushPromiseHandler;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

/**
 * Bridges the SDK 2.2 builder-only API to a wrapper-owned connection pool.
 * The SDK calls connectTimeout(...).build() for each transport. Configuration has
 * already been applied to the shared client, so fail fast if it tries to change it.
 */
record SharedHttpClientBuilder(HttpClient client) implements HttpClient.Builder {
    @Override
    public HttpClient.Builder connectTimeout(Duration duration) {
        if (!client.connectTimeout().orElseThrow().equals(duration)) {
            throw new UnsupportedOperationException("Shared client timeout is fixed");
        }
        return this;
    }

    @Override
    public HttpClient build() {
        return new View(client);
    }

    @Override
    public HttpClient.Builder cookieHandler(CookieHandler value) {
        throw new UnsupportedOperationException();
    }

    @Override
    public HttpClient.Builder sslContext(SSLContext value) {
        throw new UnsupportedOperationException();
    }

    @Override
    public HttpClient.Builder sslParameters(SSLParameters value) {
        throw new UnsupportedOperationException();
    }

    @Override
    public HttpClient.Builder executor(Executor value) {
        throw new UnsupportedOperationException();
    }

    @Override
    public HttpClient.Builder followRedirects(HttpClient.Redirect value) {
        throw new UnsupportedOperationException();
    }

    @Override
    public HttpClient.Builder version(HttpClient.Version value) {
        throw new UnsupportedOperationException();
    }

    @Override
    public HttpClient.Builder priority(int value) {
        throw new UnsupportedOperationException();
    }

    @Override
    public HttpClient.Builder proxy(ProxySelector value) {
        throw new UnsupportedOperationException();
    }

    @Override
    public HttpClient.Builder authenticator(Authenticator value) {
        throw new UnsupportedOperationException();
    }

    /** A new non-owning client for each SDK transport, with no executor or pool of its own. */
    private static final class View extends HttpClient {
        private final HttpClient client;

        View(HttpClient client) {
            this.client = client;
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return client.cookieHandler();
        }

        @Override
        public SSLContext sslContext() {
            return client.sslContext();
        }

        @Override
        public SSLParameters sslParameters() {
            return client.sslParameters();
        }

        @Override
        public Optional<Executor> executor() {
            return client.executor();
        }

        @Override
        public HttpClient.Redirect followRedirects() {
            return client.followRedirects();
        }

        @Override
        public HttpClient.Version version() {
            return client.version();
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return client.proxy();
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return client.authenticator();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return client.connectTimeout();
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, BodyHandler<T> handler)
                throws IOException, InterruptedException {
            return client.send(request, handler);
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request, BodyHandler<T> handler) {
            return client.sendAsync(request, handler);
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request, BodyHandler<T> handler, PushPromiseHandler<T> pushHandler) {
            return client.sendAsync(request, handler, pushHandler);
        }
    }
}
