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
package io.agentscope.harness.agent.coordination;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import reactor.core.publisher.Mono;

/**
 * Process-local {@link CancelIntentStore}: the default when no shared store is configured.
 *
 * <p>It fixes every in-process case — cancellation recorded before the task exists, and a stop that
 * arrives while the run is blocked in a tool — but a request routed by a load balancer to another
 * instance is invisible here. Deploy {@link StoreBackedCancelIntentStore} for that.
 *
 * <p>Capacity is bounded. When full, expired and consumed intents are removed first; if every entry
 * is still pending, only the oldest request is evicted. A capacity event therefore never drops the
 * live requests wholesale.
 */
public final class InMemoryCancelIntentStore implements CancelIntentStore {

    static final int MAX_ENTRIES = 10_000;

    private final ConcurrentHashMap<String, CancelIntent> intents = new ConcurrentHashMap<>();
    private final int maxEntries;
    private final Object capacityLock = new Object();

    public InMemoryCancelIntentStore() {
        this(MAX_ENTRIES);
    }

    InMemoryCancelIntentStore(int maxEntries) {
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        this.maxEntries = maxEntries;
    }

    @Override
    public Mono<Void> request(String gateKey, CancelIntent intent) {
        return Mono.fromRunnable(
                () -> {
                    if (gateKey == null || gateKey.isBlank() || intent == null) {
                        return;
                    }
                    synchronized (capacityLock) {
                        if (!intents.containsKey(gateKey) && intents.size() >= maxEntries) {
                            makeRoom();
                        }
                        intents.put(gateKey, intent);
                    }
                });
    }

    @Override
    public Mono<Optional<CancelIntent>> find(String gateKey) {
        return Mono.fromCallable(
                () -> {
                    if (gateKey == null || gateKey.isBlank()) {
                        return Optional.<CancelIntent>empty();
                    }
                    CancelIntent intent = intents.get(gateKey);
                    if (intent == null) {
                        return Optional.<CancelIntent>empty();
                    }
                    if (intent.isExpired(Instant.now())) {
                        intents.remove(gateKey, intent);
                        return Optional.<CancelIntent>empty();
                    }
                    return Optional.of(intent);
                });
    }

    @Override
    public Mono<Void> markConsumed(String gateKey, Instant at) {
        return Mono.fromRunnable(
                () -> {
                    if (gateKey == null || gateKey.isBlank() || at == null) {
                        return;
                    }
                    intents.computeIfPresent(gateKey, (key, intent) -> intent.consumedAt(at));
                });
    }

    @Override
    public Mono<Void> clearBefore(String gateKey, Instant before) {
        return Mono.fromRunnable(
                () -> {
                    if (gateKey == null) {
                        return;
                    }
                    if (before == null) {
                        intents.remove(gateKey);
                        return;
                    }
                    // Only drop an intent older than the caller's fence: a request that arrived
                    // after the turn started is aimed at that turn and must survive.
                    intents.computeIfPresent(
                            gateKey,
                            (key, intent) -> intent.requestedAt().isBefore(before) ? null : intent);
                });
    }

    private void makeRoom() {
        Instant now = Instant.now();
        intents.entrySet().removeIf(entry -> entry.getValue().isExpired(now));
        if (intents.size() < maxEntries) {
            return;
        }
        intents.entrySet().removeIf(entry -> entry.getValue().isConsumed());
        if (intents.size() < maxEntries) {
            return;
        }

        Map.Entry<String, CancelIntent> oldest = null;
        for (Map.Entry<String, CancelIntent> entry : intents.entrySet()) {
            if (oldest == null
                    || entry.getValue().requestedAt().isBefore(oldest.getValue().requestedAt())) {
                oldest = entry;
            }
        }
        if (oldest != null) {
            intents.remove(oldest.getKey(), oldest.getValue());
        }
    }
}
