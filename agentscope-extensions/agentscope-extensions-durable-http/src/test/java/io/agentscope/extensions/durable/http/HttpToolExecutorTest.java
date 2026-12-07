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

package io.agentscope.extensions.durable.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.ExecutionRecovery;
import io.agentscope.durable.ToolBinding;
import io.agentscope.durable.worker.TransactionalExecutionStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HttpToolExecutorTest {
    private static final Duration LEASE = Duration.ofSeconds(30);
    @TempDir Path directory;

    @Test
    void replaysTheSameRequestAfterLosingTheResponse() throws Exception {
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
                        requests.add(List.of(key, body, headers.getFirst("Authorization")));
                        orders.putIfAbsent(key, "order-1");
                        if (requests.size() == 1) {
                            // The order was created, but the client receives an incomplete
                            // response.
                            exchange.sendResponseHeaders(200, 20);
                            return;
                        }
                        var response = orders.get(key).getBytes(StandardCharsets.UTF_8);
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
            Path db = directory.resolve("hands.db");

            try (var records = JdbcRecordStore.sqlite(db)) {
                var ledger = new TransactionalExecutionStore(records, "hands");
                var executor = executor(records, binding, "Bearer first");
                ledger.admit(first);
                var work = ledger.claim(first, "before", LEASE).orElseThrow();
                executor.prepareStart(work.request());
                work = ledger.begin(work);
                var result =
                        ExecutionRecovery.resolve(
                                executor, work.request(), work.result(), false, false);
                assertEquals(ExecutionState.UNKNOWN, result.state());
                ledger.update(work, result);
                ledger.release(work, Duration.ZERO);
            }

            ExecutionResult completed;
            try (var records = JdbcRecordStore.sqlite(db)) {
                var ledger = new TransactionalExecutionStore(records, "hands");
                var executor = executor(records, binding, "Bearer refreshed");
                var unprepared = request(binding, "second", originalBody);
                assertEquals(ExecutionState.UNKNOWN, executor.startExecution(unprepared).state());
                assertEquals(1, requests.size());

                var work = ledger.claim(first, "after", LEASE).orElseThrow();
                assertTrue(work.attempted());
                var changed = request(binding, "first", "{\"quantity\":2}");
                assertThrows(DurableException.class, () -> executor.prepareStart(changed));
                assertEquals(ExecutionState.UNKNOWN, executor.startExecution(changed).state());
                // A reconstructed JSON object can have a different member order.
                var reordered = request(binding, "first", "{\"product\":\"abc\",\"quantity\":1}");
                completed =
                        ExecutionRecovery.resolve(executor, reordered, work.result(), true, false);
                assertEquals(ExecutionState.SUCCEEDED, completed.state());
                assertEquals("order-1", completed.result().asText());
                ledger.update(work, completed);
                assertEquals(2, requests.size());
                assertEquals(1, orders.size());

                executor.prepareStart(unprepared);
                assertEquals(ExecutionState.SUCCEEDED, executor.startExecution(unprepared).state());
                assertEquals(2, orders.size());
                assertNotEquals(requests.get(0).get(0), requests.get(2).get(0));
                assertEquals(
                        List.of(requests.get(0).get(0), originalBody, "Bearer refreshed"),
                        requests.get(1));
            }

            try (var records = JdbcRecordStore.sqlite(db)) {
                var ledger = new TransactionalExecutionStore(records, "hands");
                var executor = executor(records, binding, "Bearer refreshed");
                var recorded = ledger.query(first);
                assertEquals(ExecutionState.SUCCEEDED, recorded.state());
                assertEquals(completed.result(), recorded.result());
                assertEquals(
                        recorded,
                        ExecutionRecovery.resolve(executor, first, recorded, true, false));
                records.transaction(
                        requests.get(0).get(0),
                        tx -> {
                            var prepared = (ObjectNode) tx.get("request");
                            prepared.put("replayUntil", tx.now());
                            tx.put("request", prepared);
                            return null;
                        });
                assertEquals(ExecutionState.UNKNOWN, executor.startExecution(first).state());
                assertEquals(3, requests.size());
            }
        } finally {
            server.stop(0);
        }
    }

    private static HttpToolExecutor executor(
            JdbcRecordStore records, ToolBinding binding, String authorization) {
        return new HttpToolExecutor(
                records,
                binding,
                Duration.ofSeconds(5),
                Duration.ofHours(1),
                () -> Map.of("Authorization", authorization));
    }

    private static ExecutionRequest request(ToolBinding binding, String id, String body) {
        return new ExecutionRequest(
                id,
                new ThreadKey(new SessionKey("tenant", "session"), "thread"),
                "turn",
                binding.call(id, DurableJson.parse(body)));
    }
}
