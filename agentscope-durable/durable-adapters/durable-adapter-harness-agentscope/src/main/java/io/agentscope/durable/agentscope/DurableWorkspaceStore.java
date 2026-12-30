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
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** Session-private Harness workspace, including atomic IO receipts and checkpoint/fork data. */
public final class DurableWorkspaceStore implements BaseStore {
    private final HarnessContext context;
    private final Supplier<String> identities;
    private final Supplier<String> timestamp;
    private final BackendThreadJournal log;
    private final Runnable beforeMutation;
    private final ThreadLocal<ReadView> reads = new ThreadLocal<>();
    private volatile SessionResources.Version currentVersion;
    private SessionResources.Version finalizationVersion;
    private ReadView finalization;

    private record Key(List<String> namespace, String name) {}

    private static final class ReadView {
        // Directory mutations use this order to assign finalization receipt IDs.
        private static final Comparator<String> SEARCH_KEY_ORDER =
                Comparator.comparing(DurableJson::hash);

        private final Map<Key, SessionResources.Value> values = new LinkedHashMap<>();

        private final long basePosition;
        private final Map<Key, Long> applied = new HashMap<>();

        ReadView(SessionResources.Snapshot snapshot) {
            basePosition = snapshot.version().position();
            for (var item : snapshot.values())
                values.put(new Key(item.namespace(), item.key()), item);
        }

        synchronized SessionResources.Value get(List<String> namespace, String key) {
            return values.get(new Key(namespace, key));
        }

        synchronized List<SessionResources.Value> getMany(
                List<String> namespace, List<String> keys) {
            return keys.stream()
                    .map(key -> values.get(new Key(namespace, key)))
                    .filter(Objects::nonNull)
                    .toList();
        }

        synchronized List<String> listKeys(
                List<String> namespace, String prefix, int limit, int offset) {
            return values.keySet().stream()
                    .filter(
                            key ->
                                    key.namespace().equals(namespace)
                                            && key.name().startsWith(prefix))
                    .map(Key::name)
                    .sorted(SEARCH_KEY_ORDER)
                    .skip(offset)
                    .limit(limit)
                    .toList();
        }

        synchronized List<SessionResources.Value> search(
                List<String> namespace, int limit, int offset) {
            return values.values().stream()
                    .filter(value -> value.namespace().equals(namespace))
                    .sorted(Comparator.comparing(SessionResources.Value::key, SEARCH_KEY_ORDER))
                    .skip(offset)
                    .limit(limit)
                    .toList();
        }

        synchronized void apply(List<String> namespace, String name, JsonNode value, long version) {
            var key = new Key(List.copyOf(namespace), name);
            // A receipt may describe an earlier write to a path that has since changed or
            // been deleted. Never roll the overlay back past that later mutation.
            if (version <= applied.getOrDefault(key, basePosition)) return;
            applied.put(key, version);
            if (value.isNull()) values.remove(key);
            else values.put(key, new SessionResources.Value(namespace, name, value, version));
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
        if (view() != null) return read.get();
        var pinned = log == null ? null : log.workspaceVersion();
        SessionResources.Snapshot snapshot;
        try (var timing = PreparationTiming.start("workspace.snapshot", context.lease().turnId())) {
            snapshot = context.resourceSnapshot(pinned == null ? currentVersion : pinned);
        }
        reads.set(new ReadView(snapshot));
        try {
            return read.get();
        } finally {
            reads.remove();
        }
    }

    synchronized SessionResources.Version beginFinalization(SessionResources.Version version) {
        finalizationVersion = version == null ? currentVersion : version;
        return finalizationVersion;
    }

    synchronized void endFinalization() {
        finalizationVersion = null;
        finalization = null;
    }

    private ReadView view() {
        var snapshot = reads.get();
        return snapshot == null ? finalizationView() : snapshot;
    }

    private synchronized ReadView finalizationView() {
        if (finalization == null && finalizationVersion != null)
            finalization = new ReadView(context.resourceSnapshot(finalizationVersion));
        return finalization;
    }

    private synchronized void observeMutation(
            List<String> namespace, String key, JsonNode data, long position) {
        if (position > currentVersion.position())
            currentVersion = new SessionResources.Version(currentVersion.branch(), position);
        var view = view();
        if (view != null) view.apply(namespace, key, data, position);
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
        var view = view();
        return view == null
                ? item(call(Operation.GET, namespace, key, null, 0, 0, 0))
                : item(view.get(namespace, key));
    }

    @Override
    public List<StoreItem> getMany(List<String> namespace, List<String> keys) {
        if (keys == null || keys.isEmpty()) return List.of();
        var view = view();
        // The resource protocol only has point GETs outside an active versioned view.
        return view == null
                ? BaseStore.super.getMany(namespace, keys)
                : view.getMany(namespace, keys).stream().map(this::item).toList();
    }

    @Override
    public List<String> listKeys(List<String> namespace, String prefix, int limit, int offset) {
        if (limit <= 0) return List.of();
        var view = view();
        // Live SEARCH is hash-ordered; retain its early stop instead of scanning to sort it.
        return view == null
                ? BaseStore.super.listKeys(namespace, prefix, limit, offset)
                : view.listKeys(
                        namespace, prefix == null ? "" : prefix, limit, Math.max(offset, 0));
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
     * conflict. Positions are local to the workspace branch. After restore, read the key on the
     * restored branch instead of using a pre-restore position as the expected version. Retrying
     * the same logical operation within a Turn returns its original result, even after a different
     * write. The operation ID and payload must be stable across attempts.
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
        var view = view();
        if (view != null)
            return view.search(namespace, limit, offset).stream().map(this::item).toList();
        var items = new ArrayList<StoreItem>();
        for (var value : call(Operation.SEARCH, namespace, null, null, 0, limit, offset))
            items.add(item(value));
        return List.copyOf(items);
    }
}
