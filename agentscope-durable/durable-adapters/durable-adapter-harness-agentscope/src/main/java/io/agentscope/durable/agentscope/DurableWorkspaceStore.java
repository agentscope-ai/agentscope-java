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

package io.agentscope.durable.agentscope;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.SessionResources;
import io.agentscope.durable.SessionResources.Operation;
import io.agentscope.durable.SessionResources.Request;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/** Session-private Harness workspace, including atomic IO receipts and checkpoint/fork data. */
public final class DurableWorkspaceStore implements BaseStore {
    private final HarnessContext context;
    private final Supplier<String> identities;
    private final Supplier<String> timestamp;
    private final BackendThreadJournal log;
    private final Runnable beforeMutation;
    private final ThreadLocal<Function<List<String>, ReadView>> reads = new ThreadLocal<>();
    private volatile SessionResources.Version currentVersion;
    private volatile Function<List<String>, ReadView> finalization;

    private record Key(List<String> namespace, String name) {}

    private final class ReadView {
        private final Map<Key, SessionResources.Value> values = new LinkedHashMap<>();

        private record Listing(String prefix, List<String> keys) {}

        // Retain only the most recent prefix in each namespace while paging that directory.
        private final Map<List<String>, Listing> listings = new HashMap<>();
        private final SessionResources.Version base;
        private final Supplier<SessionResources.Snapshot> snapshot;
        private final Map<Key, Long> applied = new HashMap<>();
        private boolean baseLoaded;

        ReadView(SessionResources.Version base, Supplier<SessionResources.Snapshot> snapshot) {
            this.base = base;
            this.snapshot = snapshot;
        }

        private void loadBase() {
            if (baseLoaded) return;
            try (var timing =
                    PreparationTiming.start("workspace.snapshot", context.lease().turnId())) {
                for (var item : snapshot.get().values()) {
                    var key = new Key(item.namespace(), item.key());
                    // Earlier writes and deletions in this view take precedence over the base.
                    if (!applied.containsKey(key)) values.put(key, item);
                }
                baseLoaded = true;
            }
        }

        synchronized SessionResources.Value get(List<String> namespace, String key) {
            var point = new Key(namespace, DurableJson.text(key, "resource key"));
            if (!baseLoaded && !applied.containsKey(point)) loadBase();
            return values.get(point);
        }

        synchronized List<SessionResources.Value> getMany(
                List<String> namespace, List<String> keys) {
            return keys.stream().map(key -> get(namespace, key)).filter(Objects::nonNull).toList();
        }

        synchronized List<String> listKeys(
                List<String> namespace, String prefix, int limit, int offset) {
            return page(namespace, prefix, limit, offset);
        }

        synchronized List<SessionResources.Value> search(
                List<String> namespace, int limit, int offset) {
            return page(namespace, "", limit, offset).stream()
                    .map(name -> values.get(new Key(namespace, name)))
                    .toList();
        }

        private List<String> page(List<String> namespace, String prefix, int limit, int offset) {
            loadBase();
            var listing = listings.get(namespace);
            if (listing == null || !listing.prefix().equals(prefix)) {
                var names =
                        values.keySet().stream()
                                .filter(
                                        key ->
                                                key.namespace().equals(namespace)
                                                        && key.name().startsWith(prefix))
                                .map(Key::name)
                                // Keep live search order: replay assigns receipt IDs in this order.
                                .map(name -> Map.entry(name, DurableJson.hash(name)))
                                .sorted(Map.Entry.comparingByValue())
                                .map(Map.Entry::getKey)
                                .toList();
                listing = new Listing(prefix, names);
                listings.put(List.copyOf(namespace), listing);
            }
            var names = listing.keys();
            int start = Math.min(offset, names.size());
            return List.copyOf(names.subList(start, start + Math.min(limit, names.size() - start)));
        }

        synchronized void apply(List<String> namespace, String name, JsonNode value, long version) {
            var key = new Key(List.copyOf(namespace), name);
            // A receipt may describe an earlier write to a path that has since changed or
            // been deleted. Never roll the overlay back past that later mutation.
            if (version <= applied.getOrDefault(key, base.position())) return;
            applied.put(key, version);
            if (value.isNull()) {
                if (values.remove(key) != null) listings.remove(namespace);
            } else {
                var item = new SessionResources.Value(namespace, name, value, version);
                if (values.put(key, item) == null) listings.remove(namespace);
            }
        }
    }

    public DurableWorkspaceStore(HarnessContext context) {
        this(context, () -> UUID.randomUUID().toString(), () -> null, () -> {}, null);
    }

    DurableWorkspaceStore(
            HarnessContext context,
            Supplier<String> identities,
            Supplier<String> timestamp,
            Runnable beforeMutation,
            BackendThreadJournal log) {
        this.context = context;
        this.identities = identities;
        this.timestamp = timestamp;
        this.beforeMutation = beforeMutation;
        this.log = log;
        this.currentVersion = context.initialFrame().resourceVersion();
    }

    /** Branch that scopes workspace versions for this invocation. */
    public String workspaceBranch() {
        return currentVersion.branch();
    }

    public boolean supportsAtomicJournalStorage() {
        return true;
    }

    @Override
    public boolean requiresLegacyFilesystemReplay() {
        // Finalization reuses the same receipt ID for each mutation slot, including on recovery.
        return true;
    }

    boolean pinInvocationWorkspace() {
        if (log.workspaceVersion() == null) log.pinWorkspace(currentVersion);
        // Bootstrap writes during construction require the newly chosen version to be
        // checkpointed before the prompt may use it.
        return log.workspaceVersion().equals(context.initialFrame().invocationWorkspaceVersion());
    }

    @Override
    public <T> T readSnapshot(Supplier<T> read) {
        return readSnapshot(read, false);
    }

    @Override
    public <T> T readSnapshotByNamespace(Supplier<T> read) {
        return readSnapshot(read, true);
    }

    private <T> T readSnapshot(Supplier<T> read, boolean byNamespace) {
        if (reads.get() != null) return read.get();
        var snapshot = finalization;
        if (snapshot == null) {
            var pinned = log == null ? null : log.workspaceVersion();
            var version = pinned == null ? currentVersion : pinned;
            snapshot = snapshotViews(version, byNamespace);
        }
        reads.set(snapshot);
        try {
            return read.get();
        } finally {
            reads.remove();
        }
    }

    private Function<List<String>, ReadView> snapshotViews(
            SessionResources.Version version, boolean byNamespace) {
        if (!byNamespace) {
            var full = new ReadView(version, () -> context.resourceSnapshot(version));
            return ns -> full;
        }
        // Finalization hooks may share this pinned view across worker threads.
        var views = new ConcurrentHashMap<List<String>, ReadView>();
        Function<List<String>, SessionResources.Snapshot> snapshots =
                version == null
                        ? ns -> context.resourceSnapshot(null, ns)
                        : context.pinnedResourceSnapshots(version);
        return ns ->
                views.computeIfAbsent(
                        List.copyOf(ns), key -> new ReadView(version, () -> snapshots.apply(key)));
    }

    SessionResources.Version beginFinalization(SessionResources.Version version) {
        var base = version == null ? currentVersion : version;
        finalization = snapshotViews(base, true);
        return base;
    }

    void endFinalization() {
        finalization = null;
    }

    private Function<List<String>, ReadView> pinnedViews() {
        var snapshot = reads.get();
        return snapshot == null ? finalization : snapshot;
    }

    private void observeMutation(List<String> namespace, String key, JsonNode data, long position) {
        synchronized (this) {
            if (position > currentVersion.position())
                currentVersion = new SessionResources.Version(currentVersion.branch(), position);
        }
        var views = pinnedViews();
        if (views != null) views.apply(namespace).apply(namespace, key, data, position);
    }

    private JsonNode call(
            Operation operation,
            List<String> namespace,
            String key,
            Map<String, Object> value,
            long version,
            int limit,
            int offset) {
        if (!operation.readOnly()) beforeMutation.run();
        String time = timestamp.get();
        // Harness FileData currently stamps Instant.now(). Freeze its generated metadata during
        // finalization, so the same logical write retains its receipt after process recovery.
        if (time != null
                && value != null
                && value.containsKey("content")
                && value.containsKey("encoding")
                && value.containsKey("modified_at")) {
            var stable = new LinkedHashMap<>(value);
            if (Objects.equals(value.get("created_at"), value.get("modified_at")))
                stable.put("created_at", time);
            stable.put("modified_at", time);
            value = stable;
        }
        return submit(
                new SessionResources.Request(
                        operation.readOnly() ? null : identities.get(),
                        operation,
                        namespace,
                        key,
                        DurableJson.value(value),
                        version,
                        limit,
                        offset));
    }

    private JsonNode submit(SessionResources.Request request) {
        var result = context.resource(request);
        if (!request.operation().readOnly()) {
            long position = result.required("position").asLong();
            if (position > 0)
                observeMutation(request.namespace(), request.key(), request.value(), position);
        }
        return result;
    }

    private StoreItem item(JsonNode node) {
        if (node == null || node.isNull()) return null;
        return item(DurableJson.convert(node, SessionResources.Value.class));
    }

    @SuppressWarnings("unchecked")
    private StoreItem item(SessionResources.Value value) {
        if (value == null) return null;
        return new StoreItem(
                value.key(), DurableJson.convert(value.value(), Map.class), value.version());
    }

    public StoreItem get(List<String> namespace, String key) {
        var views = pinnedViews();
        if (views == null) return item(call(Operation.GET, namespace, key, null, 0, 0, 0));
        var scope = Request.checkedNamespace(namespace);
        return item(views.apply(scope).get(scope, key));
    }

    @Override
    public List<StoreItem> getMany(List<String> namespace, List<String> keys) {
        if (keys == null || keys.isEmpty()) return List.of();
        var views = pinnedViews();
        // The resource protocol only has point GETs outside an active versioned view.
        if (views == null) return BaseStore.super.getMany(namespace, keys);
        if (keys.stream().anyMatch(Objects::isNull))
            throw new IllegalArgumentException("key must not be null");
        var scope = Request.checkedNamespace(namespace);
        return views.apply(scope).getMany(scope, keys).stream().map(this::item).toList();
    }

    @Override
    public List<String> listKeys(List<String> namespace, String prefix, int limit, int offset) {
        if (limit <= 0) return List.of();
        var views = pinnedViews();
        // Live SEARCH is hash-ordered; retain its early stop instead of scanning to sort it.
        if (views == null) return BaseStore.super.listKeys(namespace, prefix, limit, offset);
        var scope = Request.checkedNamespace(namespace);
        return views.apply(scope)
                .listKeys(scope, prefix == null ? "" : prefix, limit, Math.max(offset, 0));
    }

    public void put(List<String> namespace, String key, Map<String, Object> value) {
        call(Operation.PUT, namespace, key, value, 0, 0, 0);
    }

    public boolean putIfVersion(
            List<String> namespace, String key, Map<String, Object> value, long expectedVersion) {
        return call(Operation.CAS, namespace, key, value, expectedVersion, 0, 0)
                        .path("position")
                        .asLong()
                > 0;
    }

    /**
     * Conditionally write a caller-supplied value and return its committed version, or zero on
     * conflict. Retrying the same logical operation within a Turn returns its original result,
     * even after a different write. The operation ID and payload must be stable across attempts.
     *
     * @param requestId nonblank operation ID of at most 256 UTF-16 code units
     */
    public long putIfVersion(
            String requestId,
            List<String> namespace,
            String key,
            Map<String, Object> value,
            long expectedVersion) {
        String receipt =
                "workspace-cas:"
                        + DurableJson.hash(DurableJson.text(requestId, "Workspace mutation ID"));
        var request =
                new SessionResources.Request(
                        receipt,
                        Operation.CAS,
                        namespace,
                        key,
                        DurableJson.value(value),
                        expectedVersion,
                        0,
                        0);
        beforeMutation.run();
        return submit(request).required("position").asLong();
    }

    public void delete(List<String> namespace, String key) {
        call(Operation.DELETE, namespace, key, null, 0, 0, 0);
    }

    public List<StoreItem> search(List<String> namespace, int limit, int offset) {
        var request = new Request(null, Operation.SEARCH, namespace, null, null, 0, limit, offset);
        var views = pinnedViews();
        if (views != null) {
            if (limit == 0) return List.of();
            var scope = request.namespace();
            return views.apply(scope).search(scope, limit, offset).stream()
                    .map(this::item)
                    .toList();
        }
        var items = new ArrayList<StoreItem>();
        for (var value : submit(request)) items.add(item(value));
        return List.copyOf(items);
    }
}
