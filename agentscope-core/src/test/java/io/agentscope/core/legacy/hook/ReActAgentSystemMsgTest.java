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
package io.agentscope.core.legacy.hook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PreCallEvent;
import io.agentscope.core.memory.InMemoryMemory;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.SystemMessage;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Tests for the unified system-message propagation introduced by the HookEvent.systemMsg
 * refactoring.
 *
 * <p>Key scenarios verified:
 * <ul>
 *   <li>sysPrompt is seeded as systemMsg before PreCallEvent hooks run</li>
 *   <li>systemMsg modified by a PreCallEvent hook is propagated to PreReasoningEvent</li>
 *   <li>systemMsg is prepended to the model.stream() input as the first message</li>
 *   <li>PreCallEvent.inputMessages now contains memory snapshot + callArgs (full view)</li>
 *   <li>Hooks that inject SYSTEM into inputMessages.tail throw IllegalStateException</li>
 * </ul>
 */
@DisplayName("ReActAgent system-message propagation tests")
class ReActAgentSystemMsgTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private Model mockModel;
    private InMemoryMemory memory;

    @BeforeEach
    void setUp() {
        mockModel = mock(Model.class);
        memory = new InMemoryMemory();
    }

    /** Stubs the model to emit a single text response. */
    private void stubModelText(String text) {
        ChatResponse response =
                ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text(text).build()))
                        .build();
        when(mockModel.stream(anyList(), any(), any())).thenReturn(Flux.just(response));
        when(mockModel.getModelName()).thenReturn("stub");
    }

    private Msg userMsg(String text) {
        return Msg.builder()
                .name("user")
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    @Test
    void requestInstructionsDoNotEnterHistoryOrReachNestedCalls() {
        stubModelText("done");
        List<String> childPrompts = new ArrayList<>();
        ReActAgent child =
                ReActAgent.builder()
                        .name("child")
                        .sysPrompt("child prompt")
                        .model(mockModel)
                        .hook(
                                new Hook() {
                                    @Override
                                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                                        if (event instanceof PreCallEvent) {
                                            childPrompts.add(
                                                    event.getSystemMessage().getTextContent());
                                        }
                                        return Mono.just(event);
                                    }
                                })
                        .build();
        List<Msg> parentPrompts = new ArrayList<>();
        ReActAgent parent =
                ReActAgent.builder()
                        .name("parent")
                        .model(mockModel)
                        .sysPrompt("parent prompt")
                        .middleware(
                                new MiddlewareBase() {
                                    @Override
                                    public Mono<String> onSystemPrompt(
                                            Agent agent, RuntimeContext rc, String prompt) {
                                        return Mono.just(prompt + " after middleware");
                                    }

                                    @Override
                                    public Flux<AgentEvent> onAgent(
                                            Agent agent,
                                            RuntimeContext rc,
                                            AgentInput input,
                                            Function<AgentInput, Flux<AgentEvent>> next) {
                                        return child.call(
                                                        List.of(userMsg("middleware child input")))
                                                .thenMany(next.apply(input));
                                    }
                                })
                        .hook(
                                new Hook() {
                                    @Override
                                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                                        if (event instanceof PreCallEvent preCall) {
                                            parentPrompts.add(event.getSystemMessage());
                                            return child.call(
                                                            List.of(userMsg("child input")),
                                                            preCall.getRuntimeContext())
                                                    .thenReturn(event);
                                        }
                                        return Mono.just(event);
                                    }
                                })
                        .build();
        RuntimeContext context = RuntimeContext.empty();
        SystemMessage instructions =
                new SystemMessage(
                        TextBlock.builder().text("First instruction").build(),
                        TextBlock.builder().text("Second instruction").build());
        parent.call(List.of(userMsg("first input")))
                .contextWrite(ReActAgent.withRequestSystemMessage(instructions))
                .contextWrite(c -> c.put(AgentBase.RUNTIME_CONTEXT_KEY, context))
                .block(TIMEOUT);
        parent.call(List.of(userMsg("second input"))).block(TIMEOUT);

        assertEquals(
                "parent prompt after middleware\nFirst instruction\nSecond instruction",
                parentPrompts.get(0).getTextContent());
        assertEquals("parent prompt after middleware", parentPrompts.get(1).getTextContent());
        assertEquals(
                List.of("child prompt", "child prompt", "child prompt", "child prompt"),
                childPrompts);
        assertNotNull(context.getAgentState());
        assertEquals(
                List.of("first input", "done", "second input", "done"),
                parent.getAgentState().getContext().stream().map(Msg::getTextContent).toList());
    }

    @Test
    void explicitParentContextDoesNotChangeImplicitMiddlewareChild() {
        stubModelText("parent reply");
        Model childModel = mock(Model.class);
        when(childModel.getModelName()).thenReturn("child model");
        when(childModel.stream(anyList(), any(), any()))
                .thenReturn(
                        Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("child reply")
                                                                .build()))
                                        .build()));
        List<String> childPrompts = new ArrayList<>();
        ReActAgent child =
                ReActAgent.builder()
                        .name("child")
                        .model(childModel)
                        .sysPrompt("child prompt")
                        .hook(
                                new Hook() {
                                    @Override
                                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                                        if (event instanceof PreCallEvent) {
                                            childPrompts.add(
                                                    event.getSystemMessage().getTextContent());
                                        }
                                        return Mono.just(event);
                                    }
                                })
                        .build();
        ReActAgent parent =
                ReActAgent.builder()
                        .name("parent")
                        .model(mock(Model.class))
                        .middleware(
                                new MiddlewareBase() {
                                    @Override
                                    public Flux<AgentEvent> onAgent(
                                            Agent agent,
                                            RuntimeContext rc,
                                            AgentInput input,
                                            Function<AgentInput, Flux<AgentEvent>> next) {
                                        return child.call(List.of(userMsg("child input")))
                                                .thenMany(next.apply(input));
                                    }
                                })
                        .build();
        RuntimeContext explicit = RuntimeContext.empty();
        explicit.put(Model.class, mockModel);
        RuntimeContext ambient = RuntimeContext.empty();
        parent.call(List.of(userMsg("parent input")), explicit)
                .contextWrite(
                        ReActAgent.withRequestSystemMessage(
                                new SystemMessage("parent instructions")))
                .contextWrite(c -> c.put(AgentBase.RUNTIME_CONTEXT_KEY, ambient))
                .block(TIMEOUT);

        assertEquals(List.of("child prompt"), childPrompts);
        verify(childModel).stream(anyList(), any(), any());
        verify(mockModel).stream(
                argThat(
                        messages ->
                                messages.stream()
                                        .filter(m -> m.getRole() == MsgRole.SYSTEM)
                                        .map(Msg::getTextContent)
                                        .toList()
                                        .equals(List.of("parent instructions"))),
                any(),
                any());
        assertNotNull(ambient.getAgentState());
        assertEquals("child input", ambient.getAgentState().getContext().get(0).getTextContent());
    }

    @Test
    void nestedCallsCannotReuseAnAncestorsInstructions() {
        stubModelText("done");
        RuntimeContext outer = RuntimeContext.empty();
        RuntimeContext middle = RuntimeContext.empty();
        ReActAgent leaf =
                ReActAgent.builder().name("leaf").model(mockModel).sysPrompt("leaf prompt").build();
        ReActAgent child =
                wrappingAgent("child", leaf, RuntimeContext.builder(outer).build(), null);
        ReActAgent parent =
                wrappingAgent("parent", child, middle, new SystemMessage("middle instructions"));
        parent.call(List.of(userMsg("parent")))
                .contextWrite(
                        ReActAgent.withRequestSystemMessage(
                                new SystemMessage("outer instructions")))
                .contextWrite(c -> c.put(AgentBase.RUNTIME_CONTEXT_KEY, outer))
                .block(TIMEOUT);

        verify(mockModel).stream(
                argThat(messages -> messages.get(0).getTextContent().equals("leaf prompt")),
                any(),
                any());
        verify(mockModel).stream(
                argThat(messages -> messages.get(0).getTextContent().equals("middle instructions")),
                any(),
                any());
        verify(mockModel).stream(
                argThat(messages -> messages.get(0).getTextContent().equals("outer instructions")),
                any(),
                any());
    }

    private ReActAgent wrappingAgent(
            String name,
            ReActAgent child,
            RuntimeContext childContext,
            SystemMessage childInstructions) {
        return ReActAgent.builder()
                .name(name)
                .model(mockModel)
                .middleware(
                        new MiddlewareBase() {
                            @Override
                            public Flux<AgentEvent> onAgent(
                                    Agent agent,
                                    RuntimeContext rc,
                                    AgentInput input,
                                    Function<AgentInput, Flux<AgentEvent>> next) {
                                Mono<Msg> call =
                                        child.call(List.of(userMsg("child")))
                                                .contextWrite(
                                                        c ->
                                                                c.put(
                                                                        AgentBase
                                                                                .RUNTIME_CONTEXT_KEY,
                                                                        childContext));
                                if (childInstructions != null) {
                                    call =
                                            call.contextWrite(
                                                    ReActAgent.withRequestSystemMessage(
                                                            childInstructions));
                                }
                                return call.thenMany(next.apply(input));
                            }
                        })
                .build();
    }

    // =========================================================================

    @Nested
    @DisplayName("sysPrompt seeded as systemMsg")
    class SysPromptSeeding {

        @Test
        @DisplayName("sysPrompt becomes systemMsg before PreCallEvent hooks run")
        void sysPrompt_isSeededIntoSystemMsg() {
            AtomicReference<Msg> capturedSysMsg = new AtomicReference<>();

            stubModelText("done");
            ReActAgent agent =
                    ReActAgent.builder()
                            .name("agent")
                            .model(mockModel)
                            .sysPrompt("You are a helpful assistant.")
                            .maxIters(1)
                            .hook(
                                    new Hook() {
                                        @Override
                                        public <T extends HookEvent> Mono<T> onEvent(T event) {
                                            if (event instanceof PreCallEvent) {
                                                capturedSysMsg.set(event.getSystemMessage());
                                            }
                                            return Mono.just(event);
                                        }
                                    })
                            .build();

            agent.call(List.of(userMsg("hello"))).block(TIMEOUT);

            Msg sys = capturedSysMsg.get();
            assertNotNull(sys);
            assertEquals(MsgRole.SYSTEM, sys.getRole());
            assertTrue(
                    sys.getTextContent().contains("You are a helpful assistant."),
                    "systemMsg should contain sysPrompt text");
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        @DisplayName("agent with empty sysPrompt seeds null systemMsg")
        void emptySysPrompt_seedsNullSystemMsg(boolean emptyInstructionBlocks) {
            AtomicReference<Msg> capturedSysMsg =
                    new AtomicReference<>(
                            Msg.builder()
                                    .role(MsgRole.SYSTEM)
                                    .content(TextBlock.builder().text("marker").build())
                                    .build());

            stubModelText("done");
            ReActAgent agent =
                    ReActAgent.builder()
                            .name("agent")
                            .model(mockModel)
                            .maxIters(1)
                            .hook(
                                    new Hook() {
                                        @Override
                                        public <T extends HookEvent> Mono<T> onEvent(T event) {
                                            if (event instanceof PreCallEvent) {
                                                capturedSysMsg.set(event.getSystemMessage());
                                            }
                                            return Mono.just(event);
                                        }
                                    })
                            .build();

            Mono<Msg> call = agent.call(List.of(userMsg("hello")));
            if (emptyInstructionBlocks) {
                call =
                        call.contextWrite(
                                ReActAgent.withRequestSystemMessage(new SystemMessage(List.of())));
            }
            call.block(TIMEOUT);

            // Without sysPrompt, the seed is null
            assertTrue(
                    capturedSysMsg.get() == null,
                    "No system message when there are no instructions");
        }
    }

    // =========================================================================

    @Nested
    @DisplayName("systemMsg propagated to reasoning")
    class SystemMsgPropagation {

        @Test
        @DisplayName("systemMsg set by PreCallEvent hook appears as first message in model input")
        void preCallHook_systemMsg_prependedToModelInput() {
            List<List<Msg>> modelInputCapture = new ArrayList<>();

            when(mockModel.getModelName()).thenReturn("stub");
            when(mockModel.stream(anyList(), any(), any()))
                    .thenAnswer(
                            invocation -> {
                                @SuppressWarnings("unchecked")
                                List<Msg> msgs = invocation.getArgument(0);
                                modelInputCapture.add(new ArrayList<>(msgs));
                                ChatResponse resp =
                                        ChatResponse.builder()
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("ok")
                                                                        .build()))
                                                .build();
                                return Flux.just(resp);
                            });

            ReActAgent agent =
                    ReActAgent.builder()
                            .name("agent")
                            .model(mockModel)
                            .sysPrompt("base prompt")
                            .maxIters(1)
                            .hook(
                                    new Hook() {
                                        @Override
                                        public <T extends HookEvent> Mono<T> onEvent(T event) {
                                            if (event instanceof PreCallEvent) {
                                                event.appendSystemContent(" extra context");
                                            }
                                            return Mono.just(event);
                                        }
                                    })
                            .build();

            agent.call(List.of(userMsg("hi"))).block(TIMEOUT);

            assertEquals(1, modelInputCapture.size(), "model.stream should be called once");
            List<Msg> input = modelInputCapture.get(0);
            assertTrue(input.size() >= 1, "model should receive at least one message");

            Msg firstMsg = input.get(0);
            assertEquals(MsgRole.SYSTEM, firstMsg.getRole(), "first message must be SYSTEM");
            String sysText = firstMsg.getTextContent();
            assertTrue(sysText.contains("base prompt"), "systemMsg should contain sysPrompt");
            assertTrue(
                    sysText.contains("extra context"),
                    "systemMsg should include text appended by hook");
        }
    }

    // =========================================================================

    @Nested
    @DisplayName("PreCallEvent full message view")
    class PreCallFullMessageView {

        @Test
        @DisplayName("PreCallEvent inputMessages contains memory snapshot + callArgs")
        void preCallEvent_containsMemoryPlusCallArgs() {
            AtomicReference<List<Msg>> capturedInput = new AtomicReference<>();

            stubModelText("done");
            ReActAgent agent =
                    ReActAgent.builder()
                            .name("agent")
                            .model(mockModel)
                            .maxIters(1)
                            .hook(
                                    new Hook() {
                                        @Override
                                        public <T extends HookEvent> Mono<T> onEvent(T event) {
                                            if (event instanceof PreCallEvent pre) {
                                                capturedInput.set(
                                                        new ArrayList<>(pre.getInputMessages()));
                                            }
                                            return Mono.just(event);
                                        }
                                    })
                            .build();

            // Seed state with one prior message (after build so it lands in agent's own state)
            Msg priorMsg = userMsg("prior turn");
            agent.getAgentState().contextMutable().add(priorMsg);

            Msg callArg = userMsg("new message");
            agent.call(List.of(callArg)).block(TIMEOUT);

            List<Msg> input = capturedInput.get();
            assertNotNull(input);
            assertEquals(2, input.size(), "inputMessages should be [prior, callArg]");
            assertEquals(
                    "prior turn",
                    input.get(0).getTextContent(),
                    "first message should be the memory snapshot");
            assertEquals(
                    "new message",
                    input.get(1).getTextContent(),
                    "second message should be the call argument");
        }
    }

    // =========================================================================

    @Nested
    @DisplayName("SYSTEM-in-tail guard")
    class SystemInTailGuard {

        @Test
        @DisplayName("Hook injecting SYSTEM into inputMessages tail throws IllegalStateException")
        void hook_injectingSystemIntoTail_throws() {
            stubModelText("done");
            ReActAgent agent =
                    ReActAgent.builder()
                            .name("agent")
                            .model(mockModel)
                            .maxIters(1)
                            .hook(
                                    new Hook() {
                                        @Override
                                        public <T extends HookEvent> Mono<T> onEvent(T event) {
                                            if (event instanceof PreCallEvent pre) {
                                                // Forbidden: append SYSTEM to inputMessages
                                                List<Msg> msgs =
                                                        new ArrayList<>(pre.getInputMessages());
                                                msgs.add(
                                                        Msg.builder()
                                                                .role(MsgRole.SYSTEM)
                                                                .content(
                                                                        TextBlock.builder()
                                                                                .text("bad")
                                                                                .build())
                                                                .build());
                                                pre.setInputMessages(msgs);
                                            }
                                            return Mono.just(event);
                                        }
                                    })
                            .build();

            assertThrows(
                    Exception.class,
                    () -> agent.call(List.of(userMsg("hello"))).block(TIMEOUT),
                    "Should throw when SYSTEM message appears in inputMessages tail");
        }
    }
}
