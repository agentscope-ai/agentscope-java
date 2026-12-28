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
package io.agentscope.examples.personal;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.durable.DurableJson;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import reactor.core.publisher.Flux;

/** Deterministic model for trying the real Harness and Durable stack without a provider key. */
final class OfflineModel implements Model {
    public String getModelName() {
        return "demo";
    }

    public Flux<ChatResponse> stream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        String input = "";
        String result = null;
        for (var message : messages) {
            if (message.getMetadata() != null
                    && Boolean.TRUE.equals(message.getMetadata().get(Msg.METADATA_SYNTHETIC)))
                continue;
            if (!message.getContentBlocks(ToolResultBlock.class).isEmpty()) {
                result =
                        message.getContentBlocks(ToolResultBlock.class).get(0).getOutput().stream()
                                .filter(TextBlock.class::isInstance)
                                .map(TextBlock.class::cast)
                                .map(TextBlock::getText)
                                .findFirst()
                                .orElse("No result");
            } else if (message.getRole() == MsgRole.USER) {
                input = message.getTextContent();
                result = null;
            }
        }
        Call call = result == null ? parseCall(input, tools) : null;
        if (call != null) {
            var tool =
                    ToolUseBlock.builder()
                            .id(UUID.randomUUID().toString())
                            .name(call.name())
                            .input(call.args())
                            .content(DurableJson.value(call.args()).toString())
                            .build();
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(tool))
                            .finishReason("tool_calls")
                            .build());
        }
        var reply = TextBlock.builder().text("[demo] " + (result == null ? input : result)).build();
        var response =
                Flux.just(
                        ChatResponse.builder()
                                .content(List.of(reply))
                                .finishReason("stop")
                                .build());
        return input.startsWith("/slow") ? response.delayElements(Duration.ofSeconds(6)) : response;
    }

    private record Call(String name, Map<String, Object> args) {}

    // Deterministic tool selection only. Parsing, approval, dispatch and persistence use the real
    // stack.
    private static Call parseCall(String input, List<ToolSchema> tools) {
        String[] parts = input.split("\\s+", 3);
        if (parts.length == 0) return null;
        String value = input.substring(parts[0].length()).strip();
        return switch (parts[0]) {
            case "/delegate" ->
                    parts.length < 3
                            ? null
                            : new Call("start_job", Map.of("agent", parts[1], "task", parts[2]));
            case "/jobs" -> new Call("list_jobs", Map.of());
            case "/shell" -> new Call("execute", Map.of("command", value));
            case "/approve" -> new Call("workspace_name", Map.of());
            case "/read" -> new Call("read_file", Map.of("path", value));
            case "/write" ->
                    parts.length < 3
                            ? null
                            : new Call("write_file", Map.of("path", parts[1], "content", parts[2]));
            case "/remember" -> new Call("memory_save", Map.of("content", value));
            case "/recall" -> new Call("memory_search", Map.of("query", value));
            case "/skill" ->
                    parts.length < 2
                            ? new Call("load_skill_through_path", Map.of("query", ""))
                            : new Call(
                                    "load_skill_through_path",
                                    Map.of(
                                            "skillId",
                                            parts[1] + "_personal",
                                            "path",
                                            parts.length < 3 ? "SKILL.md" : parts[2]));
            case "/tool" ->
                    parts.length < 2
                            ? null
                            : new Call(parts[1], arguments(parts.length == 3 ? parts[2] : "{}"));
            case "/mcp" -> {
                if (parts.length < 3) yield null;
                String[] command = parts[2].split("\\s+", 2);
                String tool =
                        tools.stream()
                                .map(ToolSchema::getName)
                                .filter(
                                        n ->
                                                n.startsWith(parts[1] + "_")
                                                        && n.endsWith("__" + command[0]))
                                .findFirst()
                                .orElse(null);
                yield tool == null
                        ? null
                        : new Call(tool, arguments(command.length == 2 ? command[1] : "{}"));
            }
            default -> null;
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> arguments(String input) {
        var json = DurableJson.parse(input);
        if (!json.isObject())
            throw new IllegalArgumentException("Expected tool arguments as a JSON object");
        return DurableJson.convert(json, Map.class);
    }
}
