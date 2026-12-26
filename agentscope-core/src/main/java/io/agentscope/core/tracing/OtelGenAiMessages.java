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

import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.HintBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.model.Model;
import io.agentscope.core.util.JsonUtils;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Helpers for GenAI provider names and opt-in conversation events. */
final class OtelGenAiMessages {

    static final String GEN_AI_PROVIDER_NAME = "gen_ai.provider.name";
    static final String GEN_AI_USER_MESSAGE = "gen_ai.user.message";
    static final String GEN_AI_ASSISTANT_MESSAGE = "gen_ai.assistant.message";
    static final String GEN_AI_SYSTEM_MESSAGE = "gen_ai.system.message";

    private static final Map<String, String> PROVIDER_BY_CLASS_NAME =
            Map.of(
                    "io.agentscope.extensions.model.dashscope.DashScopeChatModel",
                    "dashscope",
                    "io.agentscope.extensions.model.openai.OpenAIChatModel",
                    "openai",
                    "io.agentscope.extensions.model.openaiofficial.OpenAIResponsesChatModel",
                    "openai",
                    "io.agentscope.extensions.model.gemini.GeminiChatModel",
                    "gcp.gemini",
                    "io.agentscope.extensions.model.anthropic.AnthropicChatModel",
                    "anthropic",
                    "io.agentscope.extensions.model.ollama.OllamaChatModel",
                    "ollama");

    private OtelGenAiMessages() {}

    static String resolveProviderName(Model model, String override) {
        if (override != null && !override.isBlank()) {
            return override;
        }
        if (model == null) {
            return null;
        }
        String fromModel = model.getTracingProviderName();
        if (fromModel != null && !fromModel.isBlank()) {
            return fromModel;
        }
        Class<?> type = model.getClass();
        while (type != null) {
            String mapped = PROVIDER_BY_CLASS_NAME.get(type.getName());
            if (mapped != null) {
                return mapped;
            }
            type = type.getSuperclass();
        }
        return null;
    }

    static void addInputMessageEvents(Span span, List<Msg> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        for (Msg message : messages) {
            addMessageEvent(span, message);
        }
    }

    static void addAssistantMessageEvent(Span span, String content, String toolCallsJson) {
        var builder =
                Attributes.builder()
                        .put("gen_ai.message.role", "assistant")
                        .put("content", content != null ? content : "");
        if (toolCallsJson != null && !toolCallsJson.isBlank()) {
            builder.put("tool_calls", toolCallsJson);
        }
        span.addEvent(GEN_AI_ASSISTANT_MESSAGE, builder.build());
    }

    static String serializeToolCalls(List<ToolCallSnapshot> toolCalls) {
        if (toolCalls == null || toolCalls.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> payload = new ArrayList<>();
        for (ToolCallSnapshot call : toolCalls) {
            if (call == null) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            if (call.id != null) {
                item.put("id", call.id);
            }
            if (call.name != null) {
                item.put("name", call.name);
            }
            item.put("arguments", call.arguments != null ? call.arguments : "");
            payload.add(item);
        }
        if (payload.isEmpty()) {
            return null;
        }
        try {
            return JsonUtils.getJsonCodec().toJson(payload);
        } catch (Exception e) {
            return null;
        }
    }

    static String renderMessageContent(Msg message) {
        if (message == null || message.getContent() == null || message.getContent().isEmpty()) {
            return "";
        }
        StringBuilder content = new StringBuilder();
        for (ContentBlock block : message.getContent()) {
            String rendered = renderBlock(block);
            if (rendered.isEmpty()) {
                continue;
            }
            if (content.length() > 0) {
                content.append('\n');
            }
            content.append(rendered);
        }
        return content.toString();
    }

    private static void addMessageEvent(Span span, Msg message) {
        if (message == null || message.getRole() == null) {
            return;
        }
        span.addEvent(
                eventNameForRole(message.getRole()),
                Attributes.builder()
                        .put("gen_ai.message.role", roleValue(message.getRole()))
                        .put("content", renderMessageContent(message))
                        .build());
    }

    private static String eventNameForRole(MsgRole role) {
        return switch (role) {
            case USER, TOOL -> GEN_AI_USER_MESSAGE;
            case ASSISTANT -> GEN_AI_ASSISTANT_MESSAGE;
            case SYSTEM -> GEN_AI_SYSTEM_MESSAGE;
        };
    }

    private static String roleValue(MsgRole role) {
        return switch (role) {
            case USER -> "user";
            case ASSISTANT -> "assistant";
            case SYSTEM -> "system";
            case TOOL -> "tool";
        };
    }

    private static String renderBlock(ContentBlock block) {
        if (block == null) {
            return "";
        }
        if (block instanceof TextBlock textBlock) {
            return textBlock.getText();
        }
        if (block instanceof ThinkingBlock thinkingBlock) {
            return thinkingBlock.getThinking() != null ? thinkingBlock.getThinking() : "";
        }
        if (block instanceof HintBlock hintBlock) {
            return hintBlock.getHint() != null ? hintBlock.getHint() : "";
        }
        if (block instanceof ToolUseBlock toolUse) {
            String name = toolUse.getName() != null ? toolUse.getName() : "tool";
            return "[tool_use " + name + "]";
        }
        if (block instanceof ToolResultBlock toolResult) {
            return renderToolResult(toolResult);
        }
        if (block instanceof ImageBlock) {
            return "[image]";
        }
        if (block instanceof AudioBlock) {
            return "[audio]";
        }
        if (block instanceof VideoBlock) {
            return "[video]";
        }
        if (block instanceof DocumentBlock) {
            return "[document]";
        }
        if (block instanceof DataBlock) {
            return "[data]";
        }
        return "";
    }

    private static String renderToolResult(ToolResultBlock toolResult) {
        if (toolResult.getOutput() == null || toolResult.getOutput().isEmpty()) {
            return "";
        }
        StringBuilder content = new StringBuilder();
        for (ContentBlock block : toolResult.getOutput()) {
            String rendered = renderBlock(block);
            if (rendered.isEmpty()) {
                continue;
            }
            if (content.length() > 0) {
                content.append('\n');
            }
            content.append(rendered);
        }
        return content.toString();
    }

    static final class ToolCallSnapshot {
        final String id;
        final String name;
        final String arguments;

        ToolCallSnapshot(String id, String name, String arguments) {
            this.id = id;
            this.name = name;
            this.arguments = arguments;
        }
    }
}
