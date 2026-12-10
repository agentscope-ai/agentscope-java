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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.fabric8.kubernetes.client.http.HttpClient;
import io.fabric8.kubernetes.client.http.WebSocket;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class BoundedPortForwardHttpClientTest {

    @Test
    void boundsQueuedFramesUntilDownstreamDrains() throws Exception {
        WebSocket delegate = mock(WebSocket.class);
        AtomicLong queued = new AtomicLong();
        CountDownLatch full = new CountDownLatch(1);
        when(delegate.queueSize()).thenAnswer(ignored -> queued.get());
        when(delegate.send(any()))
                .thenAnswer(
                        call -> {
                            long pending =
                                    queued.addAndGet(
                                            ((ByteBuffer) call.getArgument(0)).remaining());
                            assertTrue(
                                    pending
                                            <= BoundedPortForwardHttpClient.BoundedWebSocket
                                                    .MAX_PENDING_BYTES);
                            if (pending
                                    == BoundedPortForwardHttpClient.BoundedWebSocket
                                            .MAX_PENDING_BYTES) {
                                full.countDown();
                            }
                            return true;
                        });
        var bounded =
                new BoundedPortForwardHttpClient.BoundedWebSocket(
                        delegate, new WebSocket.Listener() {});
        ExecutorService worker = Executors.newSingleThreadExecutor();
        int framesPerBatch =
                (int) (BoundedPortForwardHttpClient.BoundedWebSocket.MAX_PENDING_BYTES / 4096);
        try {
            var sender =
                    worker.submit(
                            () -> {
                                for (int frame = 0; frame < 2 * framesPerBatch; frame++) {
                                    assertTrue(bounded.send(ByteBuffer.allocate(4096)));
                                }
                            });
            assertTrue(full.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> sender.get(100, TimeUnit.MILLISECONDS));
            verify(delegate, times(framesPerBatch)).send(any());
            queued.set(0);
            sender.get(5, TimeUnit.SECONDS);
            verify(delegate, times(2 * framesPerBatch)).send(any());
        } finally {
            bounded.sendClose(1000, "test complete");
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void closeUnblocksAWaitingProducerWithoutSendingAnotherFrame() throws Exception {
        WebSocket delegate = mock(WebSocket.class);
        when(delegate.queueSize())
                .thenReturn(BoundedPortForwardHttpClient.BoundedWebSocket.MAX_PENDING_BYTES);
        var bounded =
                new BoundedPortForwardHttpClient.BoundedWebSocket(
                        delegate, new WebSocket.Listener() {});
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        try {
            var sender =
                    worker.submit(
                            () -> {
                                started.countDown();
                                return bounded.send(ByteBuffer.allocate(4096));
                            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> sender.get(100, TimeUnit.MILLISECONDS));
            bounded.sendClose(1000, "cancelled");
            assertFalse(sender.get(5, TimeUnit.SECONDS));
            verify(delegate, never()).send(any());
            verify(delegate).sendClose(1000, "cancelled");
        } finally {
            bounded.markClosed();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void interruptionPreservesTheFlagAndSignalsForwarderCleanup() throws Exception {
        WebSocket delegate = mock(WebSocket.class);
        WebSocket.Listener listener = mock(WebSocket.Listener.class);
        when(delegate.queueSize())
                .thenReturn(BoundedPortForwardHttpClient.BoundedWebSocket.MAX_PENDING_BYTES);
        var bounded = new BoundedPortForwardHttpClient.BoundedWebSocket(delegate, listener);
        AtomicBoolean interrupted = new AtomicBoolean();
        CountDownLatch started = new CountDownLatch(1);
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        Thread producer =
                new Thread(
                        () -> {
                            started.countDown();
                            result.complete(bounded.send(ByteBuffer.allocate(4096)));
                            interrupted.set(Thread.currentThread().isInterrupted());
                        });
        try {
            producer.start();
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> result.get(100, TimeUnit.MILLISECONDS));
            producer.interrupt();
            producer.join(5000);
            assertFalse(producer.isAlive());
            assertFalse(result.get(1, TimeUnit.SECONDS));
            assertTrue(interrupted.get());
            verify(listener).onError(same(bounded), isA(InterruptedIOException.class));
            verify(delegate, never()).send(any());
            verify(delegate).sendClose(1001, "Port-forward interrupted");
        } finally {
            bounded.markClosed();
            producer.interrupt();
            producer.join(5000);
        }
    }

    @Test
    void failedEnqueueSignalsAnErrorInsteadOfDroppingTheFrame() {
        WebSocket delegate = mock(WebSocket.class);
        WebSocket.Listener listener = mock(WebSocket.Listener.class);
        var bounded = new BoundedPortForwardHttpClient.BoundedWebSocket(delegate, listener);
        assertFalse(bounded.send(ByteBuffer.allocate(4096)));
        verify(listener).onError(same(bounded), isA(IOException.class));
        verify(delegate).sendClose(1011, "Port-forward WebSocket send failed");
        assertFalse(bounded.send(ByteBuffer.allocate(4096)));
        verify(delegate, times(1)).send(any());
    }

    @Test
    void preservesBuilderSettingsDemandAndTerminalEventsWithoutClosingTheOwner() {
        HttpClient owner = mock(HttpClient.class);
        WebSocket.Builder builder = mock(WebSocket.Builder.class, RETURNS_SELF);
        WebSocket delegate = mock(WebSocket.class);
        WebSocket.Listener listener = mock(WebSocket.Listener.class);
        AtomicReference<WebSocket.Listener> upstream = new AtomicReference<>();
        when(owner.newWebSocketBuilder()).thenReturn(builder);
        when(builder.buildAsync(any()))
                .thenAnswer(
                        call -> {
                            WebSocket.Listener adapter = call.getArgument(0);
                            upstream.set(adapter);
                            adapter.onOpen(delegate);
                            return CompletableFuture.completedFuture(delegate);
                        });
        var client = new BoundedPortForwardHttpClient(owner);
        URI uri =
                URI.create(
                        "https://localhost/api/v1/namespaces/test/pods/router/portforward?ports=8080");
        WebSocket bounded =
                client.newWebSocketBuilder()
                        .uri(uri)
                        .header("Authorization", "test-only")
                        .setHeader("X-Test", "value")
                        .subprotocol("v4.channel.k8s.io")
                        .connectTimeout(5, TimeUnit.SECONDS)
                        .buildAsync(listener)
                        .join();
        verify(builder).uri(uri);
        verify(builder).header("Authorization", "test-only");
        verify(builder).setHeader("X-Test", "value");
        verify(builder).subprotocol("v4.channel.k8s.io");
        verify(builder).connectTimeout(5, TimeUnit.SECONDS);
        verify(listener).onOpen(bounded);
        ByteBuffer chunk = ByteBuffer.wrap(new byte[] {0, 1});
        upstream.get().onMessage(delegate, chunk);
        verify(listener).onMessage(bounded, chunk);
        bounded.request();
        verify(delegate).request();
        IOException failure = new IOException("connection lost");
        upstream.get().onError(delegate, failure);
        verify(listener).onError(bounded, failure);
        assertFalse(bounded.send(ByteBuffer.allocate(4096)));
        verify(delegate, never()).send(any());
        client.close();
        verify(owner, never()).close();
    }

    @Test
    void cancellationCancelsTheHandshakeAndClosesALateConnection() {
        HttpClient owner = mock(HttpClient.class);
        WebSocket.Builder builder = mock(WebSocket.Builder.class);
        WebSocket delegate = mock(WebSocket.class);
        WebSocket.Listener listener = mock(WebSocket.Listener.class);
        AtomicReference<WebSocket.Listener> upstream = new AtomicReference<>();
        CompletableFuture<WebSocket> handshake = new CompletableFuture<>();
        when(owner.newWebSocketBuilder()).thenReturn(builder);
        when(builder.buildAsync(any()))
                .thenAnswer(
                        call -> {
                            upstream.set(call.getArgument(0));
                            return handshake;
                        });
        var result =
                new BoundedPortForwardHttpClient(owner).newWebSocketBuilder().buildAsync(listener);
        assertTrue(result.cancel(true));
        assertTrue(handshake.isCancelled());
        upstream.get().onOpen(delegate);
        verify(delegate).sendClose(1001, "Port-forward cancelled");
        verify(listener, never()).onOpen(any());
        verify(owner, never()).close();
    }

    @Test
    void preservesAHandshakeFailureBeforeOnOpen() {
        HttpClient owner = mock(HttpClient.class);
        WebSocket.Builder builder = mock(WebSocket.Builder.class);
        WebSocket.Listener listener = mock(WebSocket.Listener.class);
        IOException failure = new IOException("handshake rejected");
        when(owner.newWebSocketBuilder()).thenReturn(builder);
        when(builder.buildAsync(any()))
                .thenAnswer(
                        call -> {
                            ((WebSocket.Listener) call.getArgument(0)).onError(null, failure);
                            return CompletableFuture.failedFuture(failure);
                        });
        var result =
                new BoundedPortForwardHttpClient(owner).newWebSocketBuilder().buildAsync(listener);
        assertSame(failure, assertThrows(CompletionException.class, result::join).getCause());
        verify(listener).onError(null, failure);
    }
}
