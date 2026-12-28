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
package io.agentscope.core.tracing;

import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultDataDeltaEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ToolUseBlock;
import io.opentelemetry.api.trace.Span;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Per-subscription tool output, keyed by call ID so concurrent calls may finish in any order. */
final class ActingSpanContent {
    private final Map<String, List<Map<String, String>>> pending = new LinkedHashMap<>();
    private final Map<String, List<Map<String, String>>> completed = new LinkedHashMap<>();
    private final boolean batch;
    private int remaining = ToolSpanContent.MAX_CHARS;

    private ActingSpanContent(boolean batch) {
        this.batch = batch;
    }

    static ActingSpanContent start(Span span, List<ToolUseBlock> calls) {
        if (calls == null || calls.isEmpty()) {
            return null;
        }
        var content = new ActingSpanContent(calls.size() > 1);
        var arguments = new LinkedHashMap<String, Map<String, Object>>();
        for (var call : calls) {
            String id = call.getId();
            if (content.batch && (id == null || id.isBlank() || arguments.containsKey(id))) {
                // Ambiguous batches cannot be correlated reliably.
                return null;
            }
            arguments.put(id, call.getInput());
            content.pending.put(id, new ArrayList<>());
        }
        ToolSpanContent.setJson(
                span,
                "gen_ai.tool.call.arguments",
                content.batch ? arguments : calls.get(0).getInput());
        return content;
    }

    // A subscriber can cancel on a different thread while a delta is being delivered.
    synchronized void accept(AgentEvent event) {
        if (remaining <= 0) {
            return;
        }
        if (event instanceof ToolResultTextDeltaEvent text && text.getDelta() != null) {
            add(text.getToolCallId(), Map.of("type", "text", "text", text.getDelta()));
        } else if (event instanceof ToolResultDataDeltaEvent data && data.getData() != null) {
            add(data.getToolCallId(), ToolSpanContent.part(data.getData()));
        } else if (event instanceof ToolResultEndEvent end) {
            var parts = pending.remove(end.getToolCallId());
            if (parts != null && !parts.isEmpty()) {
                completed.put(end.getToolCallId(), parts);
            }
        }
    }

    private void add(String id, Map<String, String> part) {
        var parts = pending.get(id);
        if (parts != null) {
            // Bound both the number of fragments and the text retained before serialization.
            remaining -= 16 + part.getOrDefault("text", "").length();
            if (remaining > 0) {
                parts.add(part);
            }
        }
    }

    synchronized void finish(Span span) {
        if (remaining > 0 && !completed.isEmpty()) {
            ToolSpanContent.setJson(
                    span,
                    "gen_ai.tool.call.result",
                    batch ? completed : completed.values().iterator().next());
        }
    }
}
