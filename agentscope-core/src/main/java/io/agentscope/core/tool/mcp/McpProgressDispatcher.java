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

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.ToolEmitter;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.BufferOverflowStrategy;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/** Routes SDK-wide notifications to a single live tool subscription by an opaque token. */
final class McpProgressDispatcher {
    private static final Logger logger = LoggerFactory.getLogger(McpProgressDispatcher.class);
    private static final int BUFFER_SIZE = 1024;
    private final Map<Object, Sinks.Many<McpSchema.ProgressNotification>> active =
            new ConcurrentHashMap<>();

    int activeCount() {
        return active.size();
    }

    void accept(McpSchema.ProgressNotification notification) {
        var sink = active.get(notification.progressToken());
        if (sink != null) {
            // SDK notification callbacks and the response can arrive on different threads.
            synchronized (sink) {
                sink.tryEmitNext(notification);
            }
        }
    }

    Mono<McpSchema.CallToolResult> call(
            Map<String, Object> meta,
            ToolEmitter emitter,
            Function<Map<String, Object>, Mono<McpSchema.CallToolResult>> invoke) {
        return Mono.defer(
                () -> {
                    String token = UUID.randomUUID().toString();
                    Map<String, Object> requestMeta = new HashMap<>(meta);
                    requestMeta.put("progressToken", token);
                    Sinks.Many<McpSchema.ProgressNotification> sink =
                            Sinks.many().multicast().directBestEffort();
                    active.put(token, sink);
                    Mono<Boolean> progress =
                            sink.asFlux()
                                    .onBackpressureBuffer(
                                            BUFFER_SIZE, BufferOverflowStrategy.DROP_OLDEST)
                                    .publishOn(Schedulers.boundedElastic(), 1)
                                    .doOnNext(notification -> emit(emitter, notification))
                                    .then(Mono.just(true));

                    Mono<McpSchema.CallToolResult> response =
                            Mono.defer(() -> invoke.apply(requestMeta))
                                    .doOnSuccess(
                                            result -> {
                                                active.remove(token);
                                                synchronized (sink) {
                                                    sink.tryEmitComplete();
                                                }
                                            });
                    // Subscribe the progress consumer before sending the request. Drain accepted
                    // snapshots before returning the final result; cancellation/error cancels both.
                    return Mono.zip(progress, response, (ignored, result) -> result)
                            .doOnError(error -> active.remove(token))
                            .doOnCancel(() -> active.remove(token))
                            .doFinally(signal -> active.remove(token));
                });
    }

    private static void emit(ToolEmitter emitter, McpSchema.ProgressNotification notification) {
        String text =
                "MCP progress: "
                        + notification.progress()
                        + (notification.total() == null ? "" : " / " + notification.total())
                        + (notification.message() == null ? "" : " - " + notification.message());
        try {
            emitter.emit(ToolResultBlock.text(text));
        } catch (RuntimeException e) {
            // Observability must not abort the remote operation.
            logger.warn("MCP progress emitter failed", e);
        }
    }
}
