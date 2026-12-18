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
package io.agentscope.durable.store;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableTypes.PublicEvent;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.SessionEventPush;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Atomic record transactions. Implementations serialize updates across processes and supply
 * authoritative storage time. The callback is short, has no I/O, and may be retried.
 */
public interface RecordStore extends AutoCloseable {
    record Capabilities(String implementation, boolean durable, boolean sharedAcrossHosts) {}

    /** Custom stores must explicitly declare their persistence and sharing guarantees. */
    default Capabilities capabilities() {
        return new Capabilities("custom", false, false);
    }

    /** Bound abandoned idle transactions by the shortest lease served by this store. */
    default void boundIdleTransactionTime(java.time.Duration leaseDuration) {}

    default SessionEventPush sessionEventPush() {
        return null;
    }

    record Record(JsonNode value, long now) {}

    record Update<T>(JsonNode value, T result) {}

    record Part(String key, JsonNode value) {}

    /** Scope-local records and work entries commit together. Coordination may enlist more scopes. */
    interface Transaction {
        /**
         * Enlists another scope in this same transaction or snapshot. Writers acquire a shared
         * catalogue scope before enlisting execution scopes. Execution-only operations use one scope.
         */
        default Transaction scope(String key) {
            throw new UnsupportedOperationException(
                    "This store does not support scoped coordination");
        }

        /** Collects a public event for optional storage-side commit delivery. */
        default void appendSessionEvent(String stream, PublicEvent event) {}

        default void pruneSessionEvents(SessionKey session, String stream, long through) {}

        long now();

        JsonNode get(String part);

        /** Optionally load known point reads together within the current transaction. */
        default void prefetch(List<String> parts) {}

        void put(String part, JsonNode value);

        List<String> keys(String prefix, String after, int limit);

        default List<Part> parts(String prefix, String after, int limit) {
            return keys(prefix, after, limit).stream().map(key -> new Part(key, get(key))).toList();
        }

        /**
         * At most {@code limit} matching part keys in descending UTF-8 byte order. Start at the
         * greatest matching key for a null cursor, or strictly below {@code before} otherwise.
         * Custom stores without bounded reverse scans may leave this operation unsupported.
         */
        default List<String> keysBefore(String prefix, String before, int limit) {
            throw new UnsupportedOperationException("This store does not support reverse scans");
        }

        /** Parts in the same order and with the same exclusive cursor as {@link #keysBefore}. */
        default List<Part> partsBefore(String prefix, String before, int limit) {
            return keysBefore(prefix, before, limit).stream()
                    .map(key -> new Part(key, get(key)))
                    .toList();
        }

        /** Latest part within a prefix at or before the inclusive key. */
        default JsonNode floor(String prefix, String through) {
            String after = null;
            JsonNode latest = null;
            while (true) {
                var page = parts(prefix, after, 100);
                for (var part : page) {
                    if (part.key().compareTo(through) > 0) return latest;
                    after = part.key();
                    latest = part.value();
                }
                if (page.size() < 100) return latest;
            }
        }

        /**
         * Atomically schedules one item within this transaction's scope. Different items in the
         * same scope and queue remain independent. A negative time removes only this item.
         */
        void schedule(String queue, String workId, long readyAt, JsonNode value);
    }

    record Work(String scope, String workId, long readyAt, JsonNode value) {}

    <T> T transaction(String scope, Function<Transaction, T> action);

    /** Optional operation context for storage diagnostics. The identity contains no payload. */
    default <T> T transaction(
            String scope, String operation, String identity, Function<Transaction, T> action) {
        return transaction(scope, action);
    }

    /** Reads a single committed version of a scope without changing any of its records. */
    default <T> T snapshot(String scope, Function<Transaction, T> action) {
        return transaction(scope, action);
    }

    /** One committed page of parts, without loading the scope root. */
    default List<Part> readParts(String scope, String prefix, String after, int limit) {
        return snapshot(scope, tx -> tx.parts(prefix, after, limit));
    }

    /** One committed page in descending part-key order, as in {@link Transaction#partsBefore}. */
    default List<Part> readPartsBefore(String scope, String prefix, String before, int limit) {
        return snapshot(scope, tx -> tx.partsBefore(prefix, before, limit));
    }

    default <T> T transact(String key, Function<Record, Update<T>> action) {
        return transaction(
                key,
                tx -> {
                    var update = action.apply(new Record(tx.get(""), tx.now()));
                    tx.put("", update.value());
                    return update.result();
                });
    }

    record InitialWork(String queue, String workId, long readyAt, JsonNode value) {}

    record InitialScope(JsonNode root, List<Part> parts, List<InitialWork> work) {}

    record ScopeSeed(String scope, Function<Long, InitialScope> initialize) {}

    /**
     * Create each absent scope together with its initial parts and work. Return the existing roots
     * for conflicting scopes. An individual scope is atomic even on stores that commit separately.
     */
    default Map<String, JsonNode> createScopes(List<ScopeSeed> seeds, String operation) {
        var existing = new LinkedHashMap<String, JsonNode>();
        for (var seed : seeds) {
            var prior =
                    transaction(
                            seed.scope(),
                            operation,
                            seed.scope(),
                            tx -> {
                                var old = tx.get("");
                                if (old != null && !old.isNull()) return old;
                                var initial = seed.initialize().apply(tx.now());
                                tx.put("", initial.root());
                                for (var part : initial.parts()) tx.put(part.key(), part.value());
                                for (var item : initial.work())
                                    tx.schedule(
                                            item.queue(),
                                            item.workId(),
                                            item.readyAt(),
                                            item.value());
                                return null;
                            });
            if (prior != null) existing.put(seed.scope(), prior);
        }
        return existing;
    }

    /** Claim selected ready work while the corresponding scope is locked. */
    default <T> List<T> claimReady(
            String queue, int limit, BiFunction<Work, Transaction, T> claim) {
        var claimed = new ArrayList<T>();
        for (var work : ready(queue, limit)) {
            var result =
                    transaction(
                            work.scope(),
                            "work.claim-ready",
                            work.workId(),
                            tx -> claim.apply(work, tx));
            if (result != null) claimed.add(result);
        }
        return claimed;
    }

    /**
     * Claim ready scopes and optionally prefetch the immutable parts needed by the callback.
     * The selector only observes the locked root. Each callback must remain correct without a cache.
     */
    default <T> List<T> claimReady(
            String queue,
            int limit,
            Function<JsonNode, List<String>> parts,
            BiFunction<Work, Transaction, T> claim) {
        return claimReady(queue, limit, claim);
    }

    /** Apply independent scope mutations, acquiring scopes in the supplied order. */
    default <T> List<T> mutateScopes(
            List<String> scopes, String operation, BiFunction<String, Transaction, T> change) {
        var results = new ArrayList<T>();
        for (var scope : scopes)
            results.add(transaction(scope, operation, scope, tx -> change.apply(scope, tx)));
        return results;
    }

    /** Includes deferred work. Empty means the store has no queue inspection index. */
    default Optional<Boolean> hasScheduledWork(String queue) {
        return Optional.empty();
    }

    /** Indexed, bounded discovery using authoritative store time; does not grant ownership. */
    List<Work> ready(String queue, int limit);

    /** Optional scoped discovery for change hints. Periodic discovery still uses the global index. */
    default List<Work> ready(String queue, String scope, int limit) {
        return List.of();
    }

    /** Stable key pagination; discovery never claims execution ownership. */
    List<String> keys(String prefix, String after, int limit);

    /**
     * At most {@code limit} matching scope keys in descending UTF-8 byte order. A null cursor
     * starts at the greatest match; otherwise {@code before} is exclusive. Custom stores without
     * bounded reverse scans may leave this operation unsupported.
     */
    default List<String> keysBefore(String prefix, String before, int limit) {
        throw new UnsupportedOperationException("This store does not support reverse scans");
    }

    @Override
    default void close() {}
}
