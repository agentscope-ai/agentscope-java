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

package io.agentscope.extensions.durable.jdbc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.jna.Platform;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.store.RecordStore;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

/** Local filesystem records. One atomic snapshot commits all enlisted scopes. */
final class FileRecordStore implements RecordStore {
    private final Path root;
    private final Path snapshot;
    private volatile boolean closed;

    public void close() {
        closed = true;
    }

    private void ensureOpen() {
        if (closed) throw new IllegalStateException("Local record store is closed");
    }

    // FileChannel locks overlap rather than block within one JVM.
    private static final Object[] locks = Stream.generate(Object::new).limit(64).toArray();

    FileRecordStore(Path directory) {
        try {
            root = Files.createDirectories(directory).toRealPath();
            snapshot = root.resolve("state.json");
        } catch (IOException failure) {
            throw unavailable(failure);
        }
    }

    public Capabilities capabilities() {
        return new Capabilities("files", true, false);
    }

    @Override
    public <T> T transaction(String scope, Function<Transaction, T> action) {
        return locked(
                () -> {
                    var state = load();
                    var batch = new Batch(state, true);
                    T result = action.apply(batch.scope(scope));
                    if (batch.apply()) publish(snapshot, state);
                    return result;
                });
    }

    @Override
    public <T> T snapshot(String scope, Function<Transaction, T> action) {
        return scan(state -> action.apply(new Batch(state, false).scope(scope)));
    }

    private static final class Batch {
        final ObjectNode state;
        final boolean writable;
        final long now = System.currentTimeMillis();
        final Map<String, Tx> opened = new LinkedHashMap<>();

        Batch(ObjectNode state, boolean writable) {
            this.state = state;
            this.writable = writable;
        }

        Tx scope(String scope) {
            return opened.computeIfAbsent(
                    scope,
                    key -> {
                        var record = (ObjectNode) state.get(key);
                        if (record == null) {
                            record = (ObjectNode) DurableJson.value(Map.of());
                            record.putObject("parts");
                            record.putObject("queues");
                        }
                        return new Tx(this, record);
                    });
        }

        boolean apply() {
            boolean changed = false;
            for (var entry : opened.entrySet()) {
                if (entry.getValue().changed) {
                    state.set(entry.getKey(), entry.getValue().record);
                    changed = true;
                }
            }
            return changed;
        }
    }

    @FunctionalInterface
    private interface LockedOperation<T> {
        T run() throws IOException;
    }

    private <T> T locked(LockedOperation<T> operation) {
        ensureOpen();
        synchronized (locks[Math.floorMod(snapshot.hashCode(), locks.length)]) {
            try (var channel =
                            FileChannel.open(
                                    root.resolve("state.lock"),
                                    StandardOpenOption.CREATE,
                                    StandardOpenOption.WRITE);
                    var lock = channel.lock()) {
                return operation.run();
            } catch (IOException failure) {
                throw unavailable(failure);
            }
        }
    }

    private static final class Tx implements Transaction {
        final Batch batch;
        final ObjectNode record;
        final ObjectNode parts;
        final ObjectNode queues;
        boolean changed;

        Tx(Batch batch, ObjectNode record) {
            this.batch = batch;
            this.record = record;
            parts = (ObjectNode) record.required("parts");
            queues = (ObjectNode) record.required("queues");
        }

        @Override
        public Transaction scope(String scope) {
            return batch.scope(scope);
        }

        public long now() {
            return batch.now;
        }

        public JsonNode get(String part) {
            var value = parts.get(part);
            return value == null ? null : value.deepCopy();
        }

        public void put(String part, JsonNode value) {
            if (!batch.writable) throw new IllegalStateException("Snapshot is read-only");
            if (value == null || value.isNull()) changed |= parts.remove(part) != null;
            else if (!value.equals(parts.get(part))) {
                parts.set(part, value.deepCopy());
                changed = true;
            }
        }

        public List<String> keys(String prefix, String after, int limit) {
            return page(
                    parts.properties().stream().map(Map.Entry::getKey).filter(k -> !k.isEmpty()),
                    prefix,
                    after,
                    limit);
        }

        public void schedule(String queue, String id, long at, JsonNode value) {
            if (!batch.writable) throw new IllegalStateException("Snapshot is read-only");
            if (at < 0) {
                if (queues.get(queue) instanceof ObjectNode items) {
                    changed |= items.remove(id) != null;
                    if (items.isEmpty()) queues.remove(queue);
                }
            } else {
                queues.withObjectProperty(queue)
                        .set(id, DurableJson.value(Map.of("at", at, "value", value)));
                changed = true;
            }
        }
    }

    private ObjectNode load() throws IOException {
        if (!Files.exists(snapshot)) return (ObjectNode) DurableJson.value(Map.of());
        return (ObjectNode) DurableJson.parse(Files.readString(snapshot));
    }

    private void publish(Path path, JsonNode state) throws IOException {
        var stage = path.resolveSibling(path.getFileName() + ".tmp");
        try (var out =
                FileChannel.open(
                        stage,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE)) {
            var bytes =
                    ByteBuffer.wrap(
                            state.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) out.write(bytes);
            out.force(true);
        }
        if (Platform.isWindows()) FileObjectStore.moveWindows(stage, path, true);
        else {
            Files.move(
                    stage,
                    path,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            try (var directory = FileChannel.open(root, StandardOpenOption.READ)) {
                directory.force(true);
            }
        }
    }

    private <T> T scan(Function<ObjectNode, T> query) {
        return locked(() -> query.apply(load()));
    }

    private static int limit(int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Limit must be 1..1000");
        return limit;
    }

    private static List<String> page(Stream<String> keys, String prefix, String after, int limit) {
        return keys.filter(k -> k.startsWith(prefix) && (after == null || k.compareTo(after) > 0))
                .sorted()
                .limit(limit(limit))
                .toList();
    }

    public List<String> keys(String prefix, String after, int limit) {
        return scan(
                state ->
                        page(
                                state.properties().stream()
                                        .filter(entry -> entry.getValue().path("parts").has(""))
                                        .map(Map.Entry::getKey),
                                prefix,
                                after,
                                limit));
    }

    @Override
    public List<Work> ready(String queue, int limit) {
        return ready(queue, null, limit);
    }

    @Override
    public List<Work> ready(String queue, String scope, int limit) {
        return scan(
                state -> {
                    var records =
                            scope == null
                                    ? state.properties().stream()
                                    : state.has(scope)
                                            ? Stream.of(Map.entry(scope, state.get(scope)))
                                            : Stream.<Map.Entry<String, JsonNode>>empty();
                    long now = System.currentTimeMillis();
                    return records.flatMap(
                                    entry -> readyWork(queue, entry.getKey(), entry.getValue()))
                            .filter(work -> work.readyAt() <= now)
                            .sorted(
                                    Comparator.comparingLong(Work::readyAt)
                                            .thenComparing(Work::scope)
                                            .thenComparing(Work::workId))
                            .limit(limit(limit))
                            .toList();
                });
    }

    private static Stream<Work> readyWork(String queue, String scope, JsonNode record) {
        return record.path("queues").path(queue).properties().stream()
                .map(
                        item -> {
                            var value = item.getValue();
                            return new Work(
                                    scope,
                                    item.getKey(),
                                    value.required("at").asLong(),
                                    value.required("value"));
                        });
    }

    private static DurableException unavailable(IOException e) {
        return new DurableException(
                DurableException.Code.UNAVAILABLE, "Local record I/O failed", e);
    }
}
