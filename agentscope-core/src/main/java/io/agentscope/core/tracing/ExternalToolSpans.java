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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.ExternalExecutionResultEvent;
import io.agentscope.core.message.ToolResultState;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;

/** Records receipt of external results. Their execution time is unknown to the agent. */
final class ExternalToolSpans {
    private ExternalToolSpans() {}

    static void record(
            Tracer tracer,
            Context parent,
            RuntimeContext ctx,
            ExternalExecutionResultEvent event,
            boolean captureToolContent) {
        for (var result : event.getToolResults()) {
            if (result.isSuspended()) {
                continue;
            }
            String name = result.getName();
            if (name == null || name.isBlank()) {
                name = "unknown";
            }
            var span =
                    tracer.spanBuilder("execute_tool " + name)
                            .setParent(parent)
                            .setAttribute("gen_ai.operation.name", "execute_tool")
                            .setAttribute("gen_ai.tool.name", name)
                            .setAttribute("gen_ai.tool.call.count", 1L)
                            .setAttribute("agentscope.agent.is_external_execution", true)
                            .startSpan();
            try {
                if (!span.isRecording()) {
                    continue;
                }
                if (result.getId() != null && !result.getId().isBlank()) {
                    span.setAttribute("gen_ai.tool.call.id", result.getId());
                }
                if (event.getReplyId() != null && !event.getReplyId().isBlank()) {
                    span.setAttribute("agentscope.agent.reply_id", event.getReplyId());
                }
                if (ctx != null && ctx.getSessionId() != null && !ctx.getSessionId().isBlank()) {
                    span.setAttribute("gen_ai.conversation.id", ctx.getSessionId());
                }
                if (captureToolContent && !result.getOutput().isEmpty()) {
                    ToolSpanContent.setJson(
                            span,
                            "gen_ai.tool.call.result",
                            result.getOutput().stream().map(ToolSpanContent::part).toList());
                }
                var state = result.completedState();
                if (state == ToolResultState.SUCCESS) {
                    span.setStatus(StatusCode.OK);
                } else {
                    span.setStatus(StatusCode.ERROR, state.getValue());
                }
            } finally {
                span.end();
            }
        }
    }
}
