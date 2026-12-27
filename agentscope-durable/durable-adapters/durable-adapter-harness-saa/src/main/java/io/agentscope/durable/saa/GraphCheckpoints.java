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
package io.agentscope.durable.saa;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.AppliedResult;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.HarnessContext;
import java.io.IOException;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** A run-local view. A write is visible only after its fenced Durable commit returns. */
final class GraphCheckpoints implements BaseCheckpointSaver {
    private record Entry(String id, String node, String next, String bytes) {}

    private record Snapshot(
            String format, String turn, Map<String, Entry> threads, String pending) {}

    private final HarnessContext context;
    private final StateSerializer serializer;
    private final String turn;
    private final Map<String, Entry> entries = new HashMap<>();
    private String pending;
    private List<AppliedResult> results = List.of();
    private List<String> signals = List.of();
    private boolean released;

    GraphCheckpoints(HarnessContext context, StateSerializer serializer) {
        this.context = context;
        this.serializer = serializer;
        var frame = context.initialFrame();
        this.turn = frame.turn().turnId();
        if (frame.checkpointMetadata() != null) {
            frame.checkpointMetadata().verify(frame.definition(), frame.checkpoint());
            var saved = DurableJson.convert(frame.checkpoint(), Snapshot.class);
            if (!"saa-v1".equals(saved.format())) {
                throw new DurableException(
                        DurableException.Code.INCOMPATIBLE, "Unsupported graph snapshot");
            }
            if (turn.equals(saved.turn())) {
                entries.putAll(saved.threads());
                pending = saved.pending();
            }
        }
    }

    String pending() {
        return pending;
    }

    void acknowledge(String signal, String result) {
        signals = signal == null ? List.of() : List.of(signal);
        results = result == null ? List.of() : List.of(new AppliedResult(result, null));
    }

    @Override
    public boolean supportsIndependentResume() {
        return false;
    }

    @Override
    public synchronized Collection<Checkpoint> list(RunnableConfig config) {
        return get(config).stream().toList();
    }

    @Override
    public synchronized Optional<Checkpoint> get(RunnableConfig config) {
        var entry = entries.get(config.threadId().orElseThrow());
        if (entry == null
                || config.checkPointId().filter(id -> !id.equals(entry.id())).isPresent()) {
            return Optional.empty();
        }
        try {
            return Optional.of(
                    Checkpoint.builder()
                            .id(entry.id())
                            .nodeId(entry.node())
                            .nextNodeId(entry.next())
                            .stateFromBytes(serializer, Base64.getDecoder().decode(entry.bytes()))
                            .build());
        } catch (IOException | ClassNotFoundException ex) {
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE, "Cannot load graph checkpoint", ex);
        }
    }

    @Override
    public synchronized RunnableConfig put(RunnableConfig config, Checkpoint checkpoint)
            throws IOException {
        var thread = config.threadId().orElseThrow();
        var entry =
                new Entry(
                        checkpoint.getId(),
                        checkpoint.getNodeId(),
                        checkpoint.getNextNodeId(),
                        Base64.getEncoder()
                                .encodeToString(checkpoint.stateBytesForStorage(serializer)));
        var next = new HashMap<>(entries);
        next.put(thread, entry);
        commit(next, null, TurnStatus.RUNNING, null, List.of(), List.of(), null);
        return config.withCheckPointId(checkpoint.getId());
    }

    @Override
    public Tag release(RunnableConfig config) {
        return new Tag(config.threadId().orElseThrow(), list(config));
    }

    synchronized void finish(JsonNode output) {
        commit(entries, null, TurnStatus.SUCCEEDED, null, List.of(), List.of(), output);
    }

    synchronized void fail(String error) {
        long revision = context.commitRevision();
        context.commit(
                new Commit(
                        "saa:" + revision,
                        revision,
                        DurableJson.value(new Snapshot("saa-v1", turn, entries, pending)),
                        List.of(),
                        results,
                        signals,
                        List.of(),
                        TurnStatus.FAILED,
                        null,
                        null,
                        error));
        released = true;
    }

    synchronized void pause(
            String id, WaitCondition waiting, List<ToolCall> calls, List<EventInput> events) {
        commit(entries, id, TurnStatus.WAITING, waiting, calls, events, null);
    }

    private void commit(
            Map<String, Entry> next,
            String pause,
            TurnStatus status,
            WaitCondition waiting,
            List<ToolCall> calls,
            List<EventInput> events,
            JsonNode output) {
        if (released)
            throw new DurableException(DurableException.Code.FENCED, "Graph owner released");
        var snapshot = DurableJson.value(new Snapshot("saa-v1", turn, next, pause));
        long revision = context.commitRevision();
        try {
            var receipt =
                    context.commit(
                            new Commit(
                                    "saa:" + revision,
                                    revision,
                                    snapshot,
                                    calls,
                                    results,
                                    signals,
                                    events,
                                    status,
                                    waiting,
                                    output,
                                    null));
            released = receipt.ownershipReleased();
            if (released && status == TurnStatus.RUNNING) {
                throw new DurableException(DurableException.Code.FENCED, "Graph invocation paused");
            }
            if (entries != next) {
                entries.clear();
                entries.putAll(next);
            }
            pending = pause;
            signals = List.of();
            results = List.of();
        } catch (RuntimeException failure) {
            released = true;
            if (failure instanceof DurableException error
                    && error.code() == DurableException.Code.FENCED) {
                context.stop();
            }
            throw failure;
        }
    }
}
