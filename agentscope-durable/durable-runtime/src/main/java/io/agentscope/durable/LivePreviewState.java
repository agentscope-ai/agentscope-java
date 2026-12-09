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
package io.agentscope.durable;

import io.agentscope.durable.DurableTypes.LiveEvent;
import io.agentscope.durable.DurableTypes.PublicEvent;
import io.agentscope.durable.DurableTypes.Snapshot;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Suppresses recent previews overtaken by committed messages, tool arguments, or outcomes. */
final class LivePreviewState {
    private static final int MAX_COMPLETIONS = 4096;
    private static final Set<String> TERMINAL_TOOLS =
            Set.of("SUCCEEDED", "FAILED", "CANCELLED", "DENIED");
    private final Set<String> completed = new LinkedHashSet<>();
    private final Map<List<String>, Preview> previews = new LinkedHashMap<>();

    private record Preview(long attempt, long epoch, long sequence) {}

    void seed(Snapshot snapshot) {
        for (var turn : snapshot.turns()) {
            if (turn.status().terminal() || turn.cancellationRequested())
                remember("turn:" + turn.turnId());
        }
        snapshot.projection()
                .path("tools")
                .fields()
                .forEachRemaining(
                        entry -> {
                            if (TERMINAL_TOOLS.contains(
                                    entry.getValue().path("data").path("status").asText()))
                                remember("output:" + entry.getKey());
                        });
        snapshot.projection()
                .path("messages")
                .forEach(
                        message -> {
                            if (message.path("complete").asBoolean()
                                    && message.hasNonNull("messageId"))
                                remember("message:" + message.get("messageId").asText());
                        });
    }

    void committed(PublicEvent event) {
        switch (event.type()) {
            case "turn.succeeded", "turn.failed", "turn.cancelled", "turn.cancel_requested" ->
                    remember("turn:" + event.turnId());
            case "message.completed" ->
                    remember("message:" + event.data().path("messageId").asText());
            case "tool.call.updated" -> {
                String tool =
                        EventProjection.toolId(event.threadId(), event.turnId(), event.data());
                remember("arguments:" + tool);
                if (TERMINAL_TOOLS.contains(event.data().path("status").asText()))
                    remember("output:" + tool);
            }
            case "tool.result.accepted" ->
                    remember(
                            "output:"
                                    + EventProjection.toolId(
                                            event.threadId(), event.turnId(), event.data()));
            default -> {}
        }
    }

    boolean accepts(LiveEvent event) {
        var data = event.data();
        if (completed.contains("turn:" + event.turnId())) return false;
        boolean visible =
                switch (event.type()) {
                    case "message.started", "message.delta", "thinking.delta" ->
                            !completed.contains("message:" + data.path("messageId").asText());
                    case "tool.arguments.delta" ->
                            !completed.contains("message:" + data.path("messageId").asText())
                                    && (!data.hasNonNull("toolCallId")
                                            || !completed.contains(
                                                    "arguments:"
                                                            + EventProjection.toolId(
                                                                    event.threadId(),
                                                                    event.turnId(),
                                                                    data.path("toolCallId")
                                                                            .asText())));
                    case "tool.output.delta", "tool.progress.delta" ->
                            !completed.contains(
                                    "output:"
                                            + EventProjection.toolId(
                                                    event.threadId(), event.turnId(), data));
                    default -> false;
                };
        boolean remote = data.has("workerGeneration");
        if (!visible || !data.has("previewSequence") || !remote && !data.has("ownerEpoch"))
            return visible;
        var key =
                remote
                        ? List.of(
                                event.threadId(),
                                event.turnId(),
                                data.hasNonNull("executionId")
                                        ? "tool:" + data.get("executionId").asText()
                                        : data.path("messageId").asText())
                        : List.of(event.threadId(), event.turnId());
        var current =
                new Preview(
                        remote && !data.hasNonNull("executionId")
                                ? data.path("attempt").asLong()
                                : 0,
                        data.path(remote ? "workerGeneration" : "ownerEpoch").asLong(),
                        data.path("previewSequence").asLong());
        var previous = previews.get(key);
        if (previous != null
                && (current.attempt() < previous.attempt()
                        || current.attempt() == previous.attempt()
                                && (current.epoch() < previous.epoch()
                                        || current.epoch() == previous.epoch()
                                                && current.sequence() <= previous.sequence())))
            return false;
        previews.put(key, current);
        if (previews.size() > MAX_COMPLETIONS) {
            var oldest = previews.keySet().iterator();
            oldest.next();
            oldest.remove();
        }
        return true;
    }

    private void remember(String completion) {
        if (completed.add(completion) && completed.size() > MAX_COMPLETIONS) {
            var oldest = completed.iterator();
            oldest.next();
            oldest.remove();
        }
    }
}
