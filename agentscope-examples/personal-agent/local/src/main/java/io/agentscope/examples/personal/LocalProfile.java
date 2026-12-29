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

import io.agentscope.core.model.Model;
import io.agentscope.durable.DurableJson;
import io.agentscope.extensions.model.anthropic.AnthropicChatModel;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import java.util.List;
import java.util.Map;

/** A process is pinned to this immutable revision. Secrets are supplied separately at startup. */
record LocalProfile(
        String id,
        String name,
        String provider,
        String model,
        String baseUrl,
        String prompt,
        boolean shell,
        boolean web,
        boolean autoMemory,
        boolean trustedReads,
        List<String> disabledSkills,
        Map<String, String> workers,
        String revision) {
    static LocalProfile current() {
        var raw = System.getenv("AGENTSCOPE_PROFILE");
        var selected =
                DurableJson.convert(
                        DurableJson.parse(raw == null ? "{\"id\":\"default\"}" : raw),
                        LocalProfile.class);
        if (!selected.id.matches("[a-z][a-z0-9_-]{0,47}"))
            throw new IllegalArgumentException("Invalid agent ID");
        return selected;
    }

    Model build(String modelName) {
        if (modelName.equals("demo")) return new OfflineModel();
        var key = System.getenv("AGENTSCOPE_MODEL_KEY");
        if (key == null || key.isBlank()) throw new IllegalArgumentException("Missing model key");
        return switch (provider == null ? "dashscope" : provider) {
            case "dashscope" ->
                    DashScopeChatModel.builder().modelName(modelName).apiKey(key).stream(true)
                            .build();
            case "openai", "compatible" -> {
                var builder =
                        OpenAIChatModel.builder().modelName(modelName).apiKey(key).stream(true);
                if ("compatible".equals(provider)) builder.baseUrl(baseUrl);
                yield builder.build();
            }
            case "anthropic" ->
                    AnthropicChatModel.builder().modelName(modelName).apiKey(key).stream(true)
                            .build();
            default -> throw new IllegalArgumentException("Unknown provider");
        };
    }
}
