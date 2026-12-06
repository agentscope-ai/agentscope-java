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

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.ExecutionMessages.Command;
import io.agentscope.durable.ExecutionMessages.ExecuteBatch;
import io.agentscope.durable.ExecutionMessages.Kind;
import io.agentscope.durable.store.RecordStore;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

final class HandsMailbox {
    record Message(ExecuteBatch batch, Command control) {
        String id() {
            return batch == null ? control.commandId() : batch.batchId();
        }

        SessionKey session() {
            return batch == null ? control.request().session() : batch.requests().get(0).session();
        }

        void validate(String route) {
            if ((batch == null) == (control == null))
                throw new IllegalArgumentException("Exactly one Hands command required");
            if (batch != null) {
                ExecutionMessages.validate(batch);
                if (route.equals(batch.requests().get(0).call().executor())) return;
            } else {
                ExecutionMessages.validate(control);
                if (control.kind() != Kind.EXECUTE
                        && route.equals(control.request().call().executor())) return;
            }
            throw new IllegalArgumentException("Invalid command for Hands route");
        }
    }

    record Delivery(Message message, String token) {}

    record Receipt(String id, String token, SessionKey session) {
        Receipt {
            DurableJson.text(id, "command id");
            DurableJson.text(token, "delivery token");
            Objects.requireNonNull(session);
        }
    }

    record Pending(Message message, String token, long expiresAt) {}

    private final RecordStore records;
    private final String route;
    private final String queue;
    private final long leaseMillis;
    private long generation;

    HandsMailbox(RecordStore records, String route, Duration deliveryLease) {
        this.records = records;
        this.route = route;
        queue = "durable-hands-sse:v1:" + DurableJson.hash(route);
        leaseMillis = deliveryLease.toMillis();
    }

    // Batch hashes and lease tokens have fixed serialized widths. Each extra array element
    // adds exactly its UTF-8 JSON and, after the first element, one comma.
    private static final int EMPTY_BATCH_BYTES =
            deliveryBytes(new Message(ExecutionMessages.batch(List.of()), null));

    private static int deliveryBytes(Message message) {
        return DurableJson.value(new Delivery(message, new UUID(0, 0).toString()))
                .toString()
                .getBytes(StandardCharsets.UTF_8)
                .length;
    }

    static int checkedRequestSize(ExecutionRequest request) {
        int bytes = DurableJson.value(request).toString().getBytes(StandardCharsets.UTF_8).length;
        if ((long) EMPTY_BATCH_BYTES + bytes > DurableHttp.MAX_REQUEST_BYTES)
            throw new DurableException(DurableException.Code.INVALID, "Hands command is too large");
        return bytes;
    }

    private static List<List<ExecutionRequest>> batches(List<ExecutionRequest> requests) {
        var batches = new ArrayList<List<ExecutionRequest>>();
        int start = 0;
        long bytes = EMPTY_BATCH_BYTES;
        for (int i = 0; i < requests.size(); i++) {
            int size = checkedRequestSize(requests.get(i));
            if (i > start && bytes + 1 + size > DurableHttp.MAX_REQUEST_BYTES) {
                batches.add(requests.subList(start, i));
                start = i;
                bytes = EMPTY_BATCH_BYTES;
            }
            bytes += (i > start ? 1L : 0L) + size;
        }
        batches.add(requests.subList(start, requests.size()));
        return batches;
    }

    void publish(Message message) {
        message.validate(route);
        if (message.batch() != null) {
            var requests = message.batch().requests();
            for (var group : batches(requests)) {
                enqueue(
                        group.size() == requests.size()
                                ? message
                                : new Message(ExecutionMessages.batch(group), null));
            }
        } else {
            if (deliveryBytes(message) > DurableHttp.MAX_REQUEST_BYTES)
                throw new DurableException(
                        DurableException.Code.INVALID, "Hands command is too large");
            enqueue(message);
        }
    }

    private void enqueue(Message message) {
        var pending = new Pending(message, null, 0);
        boolean inserted =
                records.transaction(
                        scope(message.id()),
                        tx -> {
                            if (tx.get("") != null) return false;
                            tx.put("", DurableJson.value(pending));
                            tx.schedule(queue(message), message.id(), 0, DurableJson.value(null));
                            return true;
                        });
        if (inserted) signal();
    }

    Delivery claim() {
        var control = claim(queue + ":control");
        return control != null ? control : claim(queue);
    }

    private Delivery claim(String index) {
        for (var work : records.ready(index, 16)) {
            var delivery =
                    records.transaction(
                            work.scope(),
                            tx -> {
                                var pending = read(tx);
                                if (pending == null || pending.expiresAt() > tx.now()) return null;
                                String token = UUID.randomUUID().toString();
                                long expiresAt = Math.addExact(tx.now(), leaseMillis);
                                tx.put(
                                        "",
                                        DurableJson.value(
                                                new Pending(pending.message(), token, expiresAt)));
                                tx.schedule(
                                        index, work.workId(), expiresAt, DurableJson.value(null));
                                return new Delivery(pending.message(), token);
                            });
            if (delivery != null) return delivery;
        }
        return null;
    }

    boolean pending(Delivery delivery) {
        return records.snapshot(
                scope(delivery.message().id()),
                tx -> {
                    var pending = read(tx);
                    return pending != null
                            && pending.expiresAt() > tx.now()
                            && delivery.token().equals(pending.token());
                });
    }

    boolean acknowledge(Receipt receipt) {
        boolean acknowledged =
                records.transaction(
                        scope(receipt.id()),
                        tx -> {
                            var pending = read(tx);
                            // A late receipt can settle its own claim, including after a
                            // disconnect.
                            // It cannot remove a replacement claim or a later replay of the same
                            // command.
                            if (pending == null || !receipt.token().equals(pending.token()))
                                return false;
                            if (!receipt.session().equals(pending.message().session()))
                                throw new SecurityException("Hands receipt session differs");
                            tx.put("", null);
                            tx.schedule(queue(pending.message()), receipt.id(), -1, null);
                            return true;
                        });
        if (acknowledged) signal();
        return acknowledged;
    }

    synchronized long generation() {
        return generation;
    }

    synchronized void awaitChange(long observed, Duration interval) throws InterruptedException {
        if (observed == generation) wait(interval.toMillis());
    }

    private synchronized void signal() {
        generation++;
        notifyAll();
    }

    private Pending read(RecordStore.Transaction tx) {
        var data = tx.get("");
        return data == null ? null : DurableJson.convert(data, Pending.class);
    }

    private String scope(String id) {
        return queue + ":" + id;
    }

    private String queue(Message message) {
        return message.batch() == null ? queue + ":control" : queue;
    }
}
