
/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.agentscope.durable.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.ToolBinding;
import io.agentscope.durable.store.RecordStore;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class HttpToolExecutorTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REPLAY_WINDOW = Duration.ofHours(1);

    @Test
    void replaysTheSameRequestAfterLosingTheResponse() throws Exception {
        var records = new InMemoryRecordStore();
        var requests = new CopyOnWriteArrayList<List<String>>();
        var orders = new ConcurrentHashMap<String, String>();

        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/orders",
                exchange -> {
                    try (exchange) {
                        var headers = exchange.getRequestHeaders();
                        String key = headers.getFirst("Idempotency-Key");
                        var body =
                                new String(
                                        exchange.getRequestBody().readAllBytes(),
                                        StandardCharsets.UTF_8);

                        requests.add(
                                List.of(
                                        key,
                                        body,
                                        headers.getFirst("Authorization")));

                        orders.putIfAbsent(key, "order-1");

                        if (requests.size() == 1) {
                            // The order was created, but the client receives an incomplete
                            // response.
                            exchange.sendResponseHeaders(200, 20);
                            return;
                        }

                        var response =
                                orders.get(key).getBytes(StandardCharsets.UTF_8);

                        exchange.sendResponseHeaders(200, response.length);
                        exchange.getResponseBody().write(response);
                    }
                });

        server.start();

        try {
            var binding =
                    new ToolBinding(
                            "create_order",
                            "1",
                            "orders",
                            DurableJson.value(
                                    Map.of(
                                            "name",
                                            "create_order",
                                            "parameters",
                                            Map.of("type", "object"))),
                            DurableJson.value(
                                    Map.of(
                                            "method",
                                            "POST",
                                            "uri",
                                            "http://127.0.0.1:"
                                                    + server.getAddress().getPort()
                                                    + "/orders")));

            String originalBody = "{\"quantity\":1,\"product\":\"abc\"}";

            var first = request(binding, "first", originalBody);
            var executor = executor(records, binding, "Bearer first");

            // Prepare and execute the original request.
            executor.prepareStart(first);

            ExecutionResult result = executor.startExecution(first);

            // The server created the order, but the response was lost.
            assertEquals(ExecutionState.UNKNOWN, result.state());
            assertEquals(1, requests.size());
            assertEquals(1, orders.size());

            // A new execution ID has no prepared request.
            var unprepared = request(binding, "second", originalBody);

            assertEquals(
                    ExecutionState.UNKNOWN,
                    executor.startExecution(unprepared).state());

            assertEquals(1, requests.size());

            // A different request body must not reuse the original idempotency key.
            var changed = request(binding, "first", "{\"quantity\":2}");

            assertThrows(
                    DurableException.class,
                    () -> executor.prepareStart(changed));

            assertEquals(
                    ExecutionState.UNKNOWN,
                    executor.startExecution(changed).state());

            assertEquals(1, requests.size());

            // A reconstructed JSON object can have a different member order.
            // It must still be recognized as the original request.
            var reordered =
                    request(
                            binding,
                            "first",
                            "{\"product\":\"abc\",\"quantity\":1}");

            var refreshedExecutor =
                    executor(records, binding, "Bearer refreshed");

            result = refreshedExecutor.startExecution(reordered);

            assertEquals(ExecutionState.SUCCEEDED, result.state());
            assertEquals("order-1", result.result().asText());

            // The retry must reuse the original idempotency key.
            assertEquals(2, requests.size());
            assertEquals(1, orders.size());

            assertEquals(
                    requests.get(0).get(0),
                    requests.get(1).get(0));

            assertEquals(
                    List.of(
                            requests.get(0).get(0),
                            originalBody,
                            "Bearer refreshed"),
                    requests.get(1));

            // A new execution ID can prepare and execute a separate request.
            refreshedExecutor.prepareStart(unprepared);

            result = refreshedExecutor.startExecution(unprepared);

            assertEquals(ExecutionState.SUCCEEDED, result.state());
            assertEquals(3, requests.size());
            assertEquals(2, orders.size());

            assertNotEquals(
                    requests.get(0).get(0),
                    requests.get(2).get(0));

            // Expired replay windows must prevent further HTTP requests.
            String originalKey = requests.get(0).get(0);

            records.transaction(
                    originalKey,
                    tx -> {
                        var prepared = (ObjectNode) tx.get("request");
                        prepared.put("replayUntil", tx.now());
                        tx.put("request", prepared);
                        return null;
                    });

            assertEquals(
                    ExecutionState.UNKNOWN,
                    refreshedExecutor.startExecution(first).state());

            assertEquals(3, requests.size());

        } finally {
            server.stop(0);
            records.close();
        }
    }

    private static HttpToolExecutor executor(
            RecordStore records,
            ToolBinding binding,
            String authorization) {

        return new HttpToolExecutor(
                records,
                binding,
                TIMEOUT,
                REPLAY_WINDOW,
                () -> Map.of("Authorization", authorization));
    }

    private static ExecutionRequest request(
            ToolBinding binding,
            String id,
            String body) {

        return new ExecutionRequest(
                id,
                new ThreadKey(
                        new SessionKey("tenant", "session"),
                        "thread"),
                "turn",
                binding.call(id, DurableJson.parse(body)));
    }

    /**
     * Minimal in-memory RecordStore for testing HTTP request preparation and replay.
     */
    private static final class InMemoryRecordStore implements RecordStore {

        private final Map<String, Map<String, JsonNode>> scopes =
                new ConcurrentHashMap<>();

        @Override
        public Capabilities capabilities() {
            return new Capabilities("in-memory-test", true, true);
        }

        @Override
        public <T> T transaction(
                String scope,
                java.util.function.Function<Transaction, T> action) {

            var records =
                    scopes.computeIfAbsent(scope, ignored -> new HashMap<>());

            synchronized (records) {
                return action.apply(new Transaction() {

                    @Override
                    public long now() {
                        return System.currentTimeMillis();
                    }

                    @Override
                    public JsonNode get(String part) {
                        return records.get(part);
                    }

                    @Override
                    public void put(String part, JsonNode value) {
                        records.put(part, value.deepCopy());
                    }

                    @Override
                    public List<String> keys(
                            String prefix,
                            String after,
                            int limit) {

                        return records.keySet().stream()
                                .filter(key -> key.startsWith(prefix))
                                .filter(key -> after == null || key.compareTo(after) > 0)
                                .sorted(Comparator.naturalOrder())
                                .limit(limit)
                                .toList();
                    }

                    @Override
                    public void schedule(
                            String queue,
                            String workId,
                            long readyAt,
                            JsonNode value) {
                        // Not required by HttpToolExecutor tests.
                    }
                });
            }
        }

        @Override
        public List<Work> ready(String queue, int limit) {
            return List.of();
        }

        @Override
        public List<String> keys(
                String prefix,
                String after,
                int limit) {

            return List.of();
        }

        @Override
        public void close() {
            scopes.clear();
        }
    }
}
