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
package io.agentscope.extensions.channel.discord;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Deterministic connection lifecycle tests without external networking. */
@Timeout(15)
class DiscordGatewayClientTest {
    @Test
    @SuppressWarnings("unchecked")
    void stopClosesCompletedTransportBeforeControlTaskProcessesOpen() throws Exception {
        HttpClient http = mock(HttpClient.class);
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn("{\"url\":\"ws://127.0.0.1:1/gateway\",\"shards\":1}");
        when(http.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(response));
        WebSocket.Builder builder = mock(WebSocket.Builder.class);
        WebSocket socket = mock(WebSocket.class);
        AtomicBoolean closed = new AtomicBoolean();
        when(socket.sendClose(anyInt(), anyString()))
                .thenAnswer(
                        call -> {
                            closed.set(true);
                            return CompletableFuture.completedFuture(socket);
                        });
        doAnswer(
                        call -> {
                            closed.set(true);
                            return null;
                        })
                .when(socket)
                .abort();
        PausedHandshake handshake = new PausedHandshake();
        when(http.newWebSocketBuilder()).thenReturn(builder);
        when(builder.connectTimeout(any(Duration.class))).thenReturn(builder);
        when(builder.buildAsync(any(URI.class), any(WebSocket.Listener.class)))
                .thenAnswer(
                        call -> {
                            WebSocket.Listener listener = call.getArgument(1);
                            listener.onOpen(socket);
                            handshake.complete(socket);
                            return handshake;
                        });

        DiscordChannelProperties properties =
                new DiscordChannelProperties(
                        "fixture-token", "901", true, "http://127.0.0.1:1/api/v10");
        DiscordRestClient rest = new DiscordRestClient(properties, () -> "fixture-token", http);
        DiscordGatewayClient client = new DiscordGatewayClient(rest, () -> "fixture-token");
        try {
            client.start((event, botId) -> {});
            assertTrue(handshake.completionDelivered.await(5, TimeUnit.SECONDS));
            assertTrue(handshake.isDone());
            client.stop();
            assertTrue(closed.get(), "A completed transport must not outlive stop");
        } finally {
            handshake.release.countDown();
            client.stop();
            socket.abort();
        }
    }

    /** Holds the control scheduler until completion was delivered but the open task is queued. */
    private static final class PausedHandshake extends CompletableFuture<WebSocket> {
        final CountDownLatch completionDelivered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public CompletableFuture<WebSocket> whenComplete(
                BiConsumer<? super WebSocket, ? super Throwable> callback) {
            CompletableFuture<WebSocket> result = super.whenComplete(callback);
            completionDelivered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return result;
        }
    }
}
