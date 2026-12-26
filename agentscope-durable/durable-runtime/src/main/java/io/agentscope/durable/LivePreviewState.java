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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Suppresses duplicate or out-of-order previews within the replay window. */
final class LivePreviewState {
    private static final int MAX_COMPLETIONS = 4096;
    private final Map<List<String>, Preview> previews = new LinkedHashMap<>();

    private record Preview(long attempt, long epoch, long sequence) {}

    boolean accepts(LiveEvent event) {
        var data = event.data();
        boolean remote = data.has("workerGeneration");
        if (!data.has("previewSequence") || !remote && !data.has("ownerEpoch")) return true;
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
}
