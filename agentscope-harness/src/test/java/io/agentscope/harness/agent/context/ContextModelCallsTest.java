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
package io.agentscope.harness.agent.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class ContextModelCallsTest {

    @Test
    void auxiliaryPreservesRequestOptionsAndLegacyDefaults() {
        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(TextBlock.builder().text("summarize these facts").build())
                                .build());
        class CapturingModel implements Model {
            GenerateOptions received;

            @Override
            public Flux<ChatResponse> stream(
                    List<Msg> input, List<ToolSchema> tools, GenerateOptions options) {
                received = options;
                assertEquals(messages, input);
                assertTrue(tools.isEmpty());
                return Flux.empty();
            }

            @Override
            public String getModelName() {
                return "capture-auxiliary";
            }
        }
        CapturingModel model = new CapturingModel();
        GenerateOptions options =
                GenerateOptions.builder()
                        .maxTokens(8192)
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .maxAttempts(1)
                                        .timeout(Duration.ofSeconds(30))
                                        .build())
                        .build();
        ContextModelCalls.auxiliary(model, messages, options).blockLast();
        assertSame(options, model.received);
        ContextModelCalls.auxiliary(model, messages).blockLast();
        assertNull(model.received);
    }
}
