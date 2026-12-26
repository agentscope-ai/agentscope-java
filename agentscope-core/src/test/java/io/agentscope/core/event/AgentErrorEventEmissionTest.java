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
package io.agentscope.core.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelException;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * Contract tests for the typed failure terminal emitted by {@code ReActAgent#streamEvents}.
 */
@DisplayName("AgentErrorEvent stream emission")
class AgentErrorEventEmissionTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String TOOL = "needs_confirm";

    @Test
    @DisplayName("failure emits exactly one AgentErrorEvent and no AgentEndEvent")
    void failureEmitsExactlyOneAgentErrorEvent() {
        RuntimeException failure = new ModelException("provider down");
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .sysPrompt("system")
                        .model(new AlwaysFailingModel(failure))
                        .build();

        List<AgentEvent> events = new ArrayList<>();
        AtomicReference<Throwable> error = new AtomicReference<>();

        StepVerifier.create(agent.streamEvents(List.of(userMsg("hi"))))
                .recordWith(() -> events)
                .thenConsumeWhile(event -> true)
                .expectErrorMatches(
                        throwable -> {
                            error.set(throwable);
                            return throwable == failure;
                        })
                .verify(TIMEOUT);

        long errorCount = events.stream().filter(AgentErrorEvent.class::isInstance).count();
        assertEquals(1, errorCount, () -> "events=" + events);
        assertFalse(
                events.stream().anyMatch(AgentEndEvent.class::isInstance),
                () -> "success terminal must not accompany failure: " + events);

        AgentErrorEvent agentError =
                events.stream()
                        .filter(AgentErrorEvent.class::isInstance)
                        .map(AgentErrorEvent.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertEquals(AgentErrorCode.MODEL_ERROR, agentError.getCode());
        assertEquals("provider down", agentError.getMessage());
        assertEquals("ModelException", agentError.getCauseType());
        assertTrue(agentError.getReplyId() != null && !agentError.getReplyId().isBlank());
        assertEquals(failure, error.get());
    }

    @Test
    @DisplayName("success emits AgentEndEvent and no AgentErrorEvent")
    void successEmitsAgentEndOnly() {
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .sysPrompt("system")
                        .model(new TextModel("done"))
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(userMsg("hi"))).collectList().block(TIMEOUT);

        assertInstanceOf(AgentStartEvent.class, events.get(0));
        assertInstanceOf(AgentEndEvent.class, events.get(events.size() - 1));
        assertFalse(events.stream().anyMatch(AgentErrorEvent.class::isInstance));
        assertTrue(events.stream().anyMatch(AgentResultEvent.class::isInstance));
    }

    @Test
    @DisplayName("HITL permission wait does not emit AgentErrorEvent")
    void hitlWaitDoesNotEmitAgentErrorEvent() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(new ConfirmTool());

        PermissionRule rule = new PermissionRule(TOOL, null, PermissionBehavior.ASK, "test");
        PermissionContextState permission =
                PermissionContextState.builder().addAskRule(TOOL, rule).build();

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .sysPrompt("system")
                        .model(new ToolCallModel(TOOL))
                        .toolkit(toolkit)
                        .permissionContext(permission)
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(List.of(userMsg("please confirm"))).collectList().block(TIMEOUT);

        assertTrue(
                events.stream().anyMatch(RequireUserConfirmEvent.class::isInstance),
                () -> "expected HITL confirm event: " + events);
        assertTrue(events.stream().anyMatch(AgentEndEvent.class::isInstance));
        assertFalse(
                events.stream().anyMatch(AgentErrorEvent.class::isInstance),
                () -> "HITL wait must not be treated as failure: " + events);

        AgentResultEvent result =
                events.stream()
                        .filter(AgentResultEvent.class::isInstance)
                        .map(AgentResultEvent.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertEquals(GenerateReason.PERMISSION_ASKING, result.getResult().getGenerateReason());
    }

    @Test
    @DisplayName("failure payload redacts secrets from the exception message")
    void failurePayloadRedactsSecrets() {
        RuntimeException failure =
                new RuntimeException("upstream rejected api_key=super-secret-value");
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .sysPrompt("system")
                        .model(new AlwaysFailingModel(failure))
                        .build();

        List<AgentEvent> events = new ArrayList<>();
        StepVerifier.create(agent.streamEvents(List.of(userMsg("hi"))))
                .recordWith(() -> events)
                .thenConsumeWhile(event -> true)
                .expectError(RuntimeException.class)
                .verify(TIMEOUT);

        AgentErrorEvent agentError =
                events.stream()
                        .filter(AgentErrorEvent.class::isInstance)
                        .map(AgentErrorEvent.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertFalse(agentError.getMessage().contains("super-secret-value"));
        assertTrue(agentError.getMessage().contains("[REDACTED]"));
    }

    private static Msg userMsg(String text) {
        return Msg.builder()
                .name("user")
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    private static Map<String, Object> schema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of());
        return schema;
    }

    private static final class ConfirmTool extends ToolBase {
        ConfirmTool() {
            super(ToolBase.builder().name(TOOL).description(TOOL).inputSchema(schema()));
        }

        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> toolInput, PermissionContextState context) {
            return Mono.just(PermissionDecision.passthrough(getName()));
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            return Mono.just(ToolResultBlock.text("should not run"));
        }
    }

    private static final class AlwaysFailingModel extends ChatModelBase {
        private final RuntimeException failure;

        private AlwaysFailingModel(RuntimeException failure) {
            this.failure = failure;
        }

        @Override
        public String getModelName() {
            return "always-failing";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.error(failure);
        }
    }

    private static final class TextModel extends ChatModelBase {
        private final String text;

        private TextModel(String text) {
            this.text = text;
        }

        @Override
        public String getModelName() {
            return "text-model";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text(text).build()))
                            .build());
        }
    }

    private static final class ToolCallModel extends ChatModelBase {
        private final String toolName;

        private ToolCallModel(String toolName) {
            this.toolName = toolName;
        }

        @Override
        public String getModelName() {
            return "tool-call-model";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.just(
                    ChatResponse.builder()
                            .content(
                                    List.<ContentBlock>of(
                                            ToolUseBlock.builder()
                                                    .id("tool-1")
                                                    .name(toolName)
                                                    .input(Map.of())
                                                    .content("{}")
                                                    .build()))
                            .build());
        }
    }
}
