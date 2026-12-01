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

import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Distributed {@link CancelIntentStore} over a {@link BaseStore}.
 *
 * <p>This is the piece that makes a stop work when the request is routed to an instance that holds
 * no run: the intent is visible to every node, and the owning node reads it at its next boundary.
 *
 * <p>Writes use {@link BaseStore#putIfVersion} with a bounded retry, so concurrent cancels for the
 * same session converge instead of racing. A store without conditional writes is rejected at
 * construction: silently falling back to last-writer-wins can lose a run-scoped cancellation.
 *
 * <p>Reads and writes run on {@link Schedulers#boundedElastic()} because {@link BaseStore} is
 * blocking and {@link CancelAwareExecutionHost} calls {@link #find(String)} from a reactive
 * boundary.
 */
public final class StoreBackedCancelIntentStore implements CancelIntentStore {

    private static final Logger log = LoggerFactory.getLogger(StoreBackedCancelIntentStore.class);

    private static final List<String> NAMESPACE = List.of("coordination", "cancel");
    private static final int MAX_CAS_RETRIES = 5;
    private static final int PAGE_SIZE = 200;

    private static final String FIELD_RUN_ID = "runId";
    private static final String FIELD_SOURCE = "source";
    private static final String FIELD_REQUESTED_AT = "requestedAt";
    private static final String FIELD_EXPIRES_AT = "expiresAt";
    private static final String FIELD_CONSUMED_AT = "consumedAt";

    private final BaseStore store;

    public StoreBackedCancelIntentStore(BaseStore store) {
        this.store = requireAtomic(store);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Always {@code true}: the whole reason to use this implementation is that another instance
     * can read what this one wrote.
     */
    @Override
    public boolean isDistributed() {
        return true;
    }

    @Override
    public Mono<Void> request(String gateKey, CancelIntent intent) {
        if (gateKey == null || gateKey.isBlank() || intent == null) {
            return Mono.empty();
        }
        return Mono.<Void>fromRunnable(() -> write(gateKey, intent))
                .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Optional<CancelIntent>> find(String gateKey) {
        if (gateKey == null || gateKey.isBlank()) {
            return Mono.just(Optional.empty());
        }
        return Mono.fromCallable(() -> read(gateKey)).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Void> markConsumed(String gateKey, Instant at) {
        if (gateKey == null || gateKey.isBlank() || at == null) {
            return Mono.empty();
        }
        return Mono.<Void>fromRunnable(() -> consume(gateKey, at))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Retires expired intents, at most {@code max} per call.
     *
     * <p>A stale read followed by an unconditional delete can erase a newer cancellation written
     * while the sweep was running. Supported stores therefore delete the exact observed version;
     * other stores leave an expired tombstone through compare-and-set. Both paths preserve a newer
     * intent, and writers overwrite expired tombstones on the next cancel.
     *
     * @return how many entries were removed or fenced as expired tombstones
     */
    public int pruneExpired(int max) {
        int removed = 0;
        int offset = 0;
        while (removed < max) {
            List<StoreItem> page;
            try {
                page = store.search(NAMESPACE, PAGE_SIZE, offset);
            } catch (RuntimeException e) {
                log.warn(
                        "Cancel intent sweep failed to page at offset {}: {}",
                        offset,
                        e.getMessage());
                return removed;
            }
            if (page == null || page.isEmpty()) {
                break;
            }
            for (StoreItem item : page) {
                CancelIntent intent = decode(item.value());
                if (intent != null && !intent.isExpired(Instant.now())) {
                    continue;
                }
                try {
                    if (store.deleteIfVersion(NAMESPACE, item.key(), item.version())
                            || tombstoneExpired(item)) {
                        removed++;
                    }
                } catch (RuntimeException e) {
                    log.debug("Cancel intent delete failed for {}: {}", item.key(), e.getMessage());
                }
                if (removed >= max) {
                    break;
                }
            }
            offset += page.size();
        }
        return removed;
    }

    private boolean tombstoneExpired(StoreItem item) {
        CancelIntent existing = decode(item.value());
        if (existing == null) {
            return false;
        }
        if (item.version() <= 0) {
            throw unsupportedVersion(item.key(), item.version());
        }
        CancelIntent tombstone =
                new CancelIntent(
                        existing.runId(),
                        existing.source(),
                        existing.requestedAt(),
                        existing.requestedAt(),
                        existing.consumedAt());
        if (!store.putIfVersion(NAMESPACE, item.key(), encode(tombstone), item.version())) {
            log.debug("Cancel intent tombstone lost a version race for {}", item.key());
            return false;
        }
        return true;
    }

    @Override
    public Mono<Void> clearBefore(String gateKey, Instant before) {
        if (gateKey == null || gateKey.isBlank()) {
            return Mono.empty();
        }
        return Mono.<Void>fromRunnable(() -> clearBeforeInternal(gateKey, before))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Replaces an intent older than {@code before} with a tombstone rather than deleting it.
     *
     * <p>A tombstone is an intent whose deadline already passed: every reader treats it as absent,
     * and {@link #write} overwrites it on the next request. That avoids depending on a null-value
     * CAS, which {@link BaseStore} does not define, while keeping the compare-and-swap fence that
     * prevents deleting an intent written concurrently by another instance.
     */
    private void clearBeforeInternal(String gateKey, Instant before) {
        String key = keyOf(gateKey);
        // Timestamps round-trip through epoch millis, so the fence is compared at the same
        // precision. With a nanosecond fence, an intent filed microseconds after the turn started
        // would be written as an earlier instant and then erased -- exactly the race this fence
        // exists to prevent. An unbounded fence (Instant.MAX, what clear() passes) stays unbounded:
        // converting it would overflow, and there is nothing to compare against anyway.
        Instant fence =
                before == null || before.equals(Instant.MAX)
                        ? null
                        : Instant.ofEpochMilli(before.toEpochMilli());
        for (int attempt = 0; attempt < MAX_CAS_RETRIES; attempt++) {
            StoreItem current = store.get(NAMESPACE, key);
            if (current == null) {
                return;
            }
            CancelIntent existing = decode(current.value());
            if (existing == null) {
                return;
            }
            if (fence != null && !existing.requestedAt().isBefore(fence)) {
                // Filed by the turn that is starting, not by an earlier one: keep it.
                return;
            }
            Map<String, Object> tombstone =
                    encode(
                            new CancelIntent(
                                    existing.runId(),
                                    existing.source(),
                                    existing.requestedAt(),
                                    existing.requestedAt(),
                                    existing.consumedAt()));
            if (current.version() <= 0) {
                throw unsupportedVersion(key, current.version());
            }
            if (store.putIfVersion(NAMESPACE, key, tombstone, current.version())) {
                return;
            }
        }
        log.warn("Cancel intent clear retries exhausted for {}; leaving it to expire", gateKey);
    }

    private void write(String gateKey, CancelIntent intent) {
        String key = keyOf(gateKey);
        for (int attempt = 0; attempt < MAX_CAS_RETRIES; attempt++) {
            StoreItem current = store.get(NAMESPACE, key);
            if (current != null) {
                CancelIntent existing = decode(current.value());
                if (existing != null
                        && !existing.isExpired(Instant.now())
                        && Objects.equals(existing.runId(), intent.runId())) {
                    // Same decision already recorded; keep the earlier timestamp so observers see
                    // the first request rather than the latest retry.
                    return;
                }
                if (current.version() <= 0) {
                    throw unsupportedVersion(key, current.version());
                }
                if (store.putIfVersion(NAMESPACE, key, encode(intent), current.version())) {
                    return;
                }
                continue;
            }
            if (store.putIfVersion(NAMESPACE, key, encode(intent), 0L)) {
                return;
            }
        }
        throw new IllegalStateException(
                "cancel intent changed repeatedly while being recorded; retry gate key " + gateKey);
    }

    private void consume(String gateKey, Instant at) {
        String key = keyOf(gateKey);
        for (int attempt = 0; attempt < MAX_CAS_RETRIES; attempt++) {
            StoreItem current = store.get(NAMESPACE, key);
            if (current == null) {
                return;
            }
            CancelIntent existing = decode(current.value());
            if (existing == null || existing.isConsumed()) {
                return;
            }
            Map<String, Object> value = encode(existing.consumedAt(at));
            if (current.version() <= 0) {
                throw unsupportedVersion(key, current.version());
            }
            if (store.putIfVersion(NAMESPACE, key, value, current.version())) {
                return;
            }
        }
        throw new IllegalStateException(
                "cancel intent changed repeatedly while being consumed; retry gate key " + gateKey);
    }

    private Optional<CancelIntent> read(String gateKey) {
        StoreItem item = store.get(NAMESPACE, keyOf(gateKey));
        if (item == null) {
            return Optional.empty();
        }
        CancelIntent intent = decode(item.value());
        if (intent == null || intent.isExpired(Instant.now())) {
            return Optional.empty();
        }
        return Optional.of(intent);
    }

    private static BaseStore requireAtomic(BaseStore store) {
        Objects.requireNonNull(store, "store");
        if (!store.supportsAtomicJournalStorage()) {
            throw new IllegalArgumentException(
                    "StoreBackedCancelIntentStore requires compare-and-set; "
                            + store.getClass().getName()
                            + " cannot fence concurrent cancellation intents");
        }
        return store;
    }

    private static IllegalStateException unsupportedVersion(String key, long version) {
        return new IllegalStateException(
                "cancel intent store returned version "
                        + version
                        + " for key "
                        + key
                        + "; a positive version is required for compare-and-set");
    }

    private static Map<String, Object> encode(CancelIntent intent) {
        Map<String, Object> value = new HashMap<>();
        if (intent.runId() != null) {
            value.put(FIELD_RUN_ID, intent.runId());
        }
        value.put(FIELD_SOURCE, intent.source());
        value.put(FIELD_REQUESTED_AT, intent.requestedAt().toEpochMilli());
        value.put(FIELD_EXPIRES_AT, intent.expiresAt().toEpochMilli());
        if (intent.consumedAt() != null) {
            value.put(FIELD_CONSUMED_AT, intent.consumedAt().toEpochMilli());
        }
        return value;
    }

    private static CancelIntent decode(Map<String, Object> value) {
        if (value == null) {
            return null;
        }
        Object requestedAt = value.get(FIELD_REQUESTED_AT);
        Object expiresAt = value.get(FIELD_EXPIRES_AT);
        if (!(requestedAt instanceof Number requested) || !(expiresAt instanceof Number expires)) {
            return null;
        }
        Object runId = value.get(FIELD_RUN_ID);
        Object source = value.get(FIELD_SOURCE);
        Object consumedAt = value.get(FIELD_CONSUMED_AT);
        return new CancelIntent(
                runId == null ? null : String.valueOf(runId),
                source == null ? "unknown" : String.valueOf(source),
                Instant.ofEpochMilli(requested.longValue()),
                Instant.ofEpochMilli(expires.longValue()),
                consumedAt instanceof Number consumed
                        ? Instant.ofEpochMilli(consumed.longValue())
                        : null);
    }

    /**
     * Gate keys are session ids and may contain separators a store treats specially; encoding keeps
     * the key opaque without changing which session it belongs to.
     */
    static String keyOf(String gateKey) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(gateKey.getBytes(StandardCharsets.UTF_8));
    }
}
