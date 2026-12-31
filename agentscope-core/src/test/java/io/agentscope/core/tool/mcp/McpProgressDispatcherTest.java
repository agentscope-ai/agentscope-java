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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class McpProgressDispatcherTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final McpSchema.CallToolResult RESULT =
            new McpSchema.CallToolResult(
                    List.of(new McpSchema.TextContent("done")), false, null, null);

    @Test
    void slowConsumerDropsOldestPendingSnapshotsAndDrainsBeforeResult() throws Exception {
        McpProgressDispatcher dispatcher = new McpProgressDispatcher();
        AtomicReference<Object> token = new AtomicReference<>();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> received = new CopyOnWriteArrayList<>();
        Sinks.One<McpSchema.CallToolResult> response = Sinks.one();
        var finalResult =
                dispatcher
                        .call(
                                Map.of(),
                                chunk -> {
                                    received.add(text(chunk));
                                    if (received.size() == 1) {
                                        started.countDown();
                                        try {
                                            assertTrue(release.await(5, TimeUnit.SECONDS));
                                        } catch (InterruptedException e) {
                                            Thread.currentThread().interrupt();
                                            throw new AssertionError(e);
                                        }
                                    }
                                },
                                meta -> {
                                    token.set(meta.get("progressToken"));
                                    return response.asMono();
                                })
                        .toFuture();
        try {
            dispatcher.accept(progress(token.get(), 0));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            for (int i = 1; i <= 1100; i++) {
                dispatcher.accept(progress(token.get(), i));
            }
            response.tryEmitValue(RESULT);
            assertEquals(1, received.size());
        } finally {
            release.countDown();
        }
        assertEquals(RESULT, finalResult.get(10, TimeUnit.SECONDS));
        assertEquals(1025, received.size());
        assertEquals("MCP progress: 0.0", received.get(0));
        assertEquals("MCP progress: 77.0", received.get(1));
        assertEquals("MCP progress: 1100.0", received.get(received.size() - 1));
    }

    @Test
    void concurrentSubscriptionsGetDistinctTokensAndCancellationRemovesOnlyTheirRoute()
            throws Exception {
        McpProgressDispatcher dispatcher = new McpProgressDispatcher();
        AtomicReference<Object> aToken = new AtomicReference<>();
        AtomicReference<Object> bToken = new AtomicReference<>();
        List<String> a = new CopyOnWriteArrayList<>();
        List<String> b = new CopyOnWriteArrayList<>();
        Sinks.One<McpSchema.CallToolResult> response = Sinks.one();
        Map<String, Object> supplied = Map.of("progressToken", "caller-token", "trace", "value");
        var first =
                dispatcher
                        .call(
                                supplied,
                                chunk -> a.add(text(chunk)),
                                meta -> {
                                    aToken.set(meta.get("progressToken"));
                                    assertEquals("value", meta.get("trace"));
                                    return Mono.never();
                                })
                        .subscribe();
        var second =
                dispatcher
                        .call(
                                supplied,
                                chunk -> b.add(text(chunk)),
                                meta -> {
                                    bToken.set(meta.get("progressToken"));
                                    assertEquals("value", meta.get("trace"));
                                    return response.asMono();
                                })
                        .toFuture();
        try {
            assertNotEquals(aToken.get(), bToken.get());
            assertNotEquals("caller-token", aToken.get());
            first.dispose();
            dispatcher.accept(progress(aToken.get(), 1));
            dispatcher.accept(progress("caller-token", 2));
            dispatcher.accept(progress(bToken.get(), 3));
            response.tryEmitValue(RESULT);
            assertEquals(RESULT, second.get(10, TimeUnit.SECONDS));
            assertTrue(a.isEmpty());
            assertEquals(List.of("MCP progress: 3.0"), b);
            dispatcher.accept(progress(bToken.get(), 4));
            assertEquals(0, dispatcher.activeCount());
            assertEquals("caller-token", supplied.get("progressToken"));
        } finally {
            first.dispose();
            second.cancel(true);
        }
    }

    @Test
    void failedCallRemovesNotificationRoute() {
        McpProgressDispatcher dispatcher = new McpProgressDispatcher();
        var error = new IllegalStateException("remote failure");
        reactor.test.StepVerifier.create(
                        dispatcher.call(Map.of(), chunk -> {}, meta -> Mono.error(error)))
                .expectErrorMatches(e -> e == error)
                .verify(TIMEOUT);
        assertEquals(0, dispatcher.activeCount());
    }

    private static McpSchema.ProgressNotification progress(Object token, int progress) {
        return McpSchema.ProgressNotification.builder(token, progress).build();
    }

    private static String text(ToolResultBlock block) {
        return ((TextBlock) block.getOutput().get(0)).getText();
    }
}
