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
package io.agentscope.core.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.ThreadJournalStore;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class ReActAgentInvocationPermissionsTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final List<Msg> PROMPT =
            List.of(Msg.builder().role(MsgRole.USER).textContent("Run the task").build());

    @Test
    void mergesRecoveredDenyRulesAndUsesThemWithoutPreparingJournalState() {
        var journal = spy(new InMemoryThreadJournalStore());
        var previous = deny("existing");
        var inherited = deny("write");
        var counter = new AtomicInteger();
        var toolkit = new Toolkit();
        toolkit.registerTool(
                new ToolBase(
                        ToolBase.builder()
                                .name("write")
                                .description("Record a write")
                                .inputSchema(Map.of("type", "object", "properties", Map.of()))) {
                    @Override
                    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                        counter.incrementAndGet();
                        return Mono.just(ToolResultBlock.success("written"));
                    }
                });
        var model = textModel();
        var toolUse = ToolUseBlock.builder().id("write-call").name("write").input(Map.of()).build();
        when(model.stream(anyList(), anyList(), any()))
                .thenReturn(Flux.just(ChatResponse.builder().content(List.of(toolUse)).build()))
                .thenReturn(Flux.just(textResponse()));

        try (var agent = agent(journal, model, toolkit)) {
            agent.replacePermissionContext(
                    context("seed"),
                    PermissionContextState.builder()
                            .mode(PermissionMode.BYPASS)
                            .addDenyRule("existing", previous)
                            .build());
            clearInvocations(journal);

            RuntimeContext scoped =
                    agent.withInvocationPermissionResolver(
                            context("merge"),
                            restored -> {
                                assertEquals(
                                        List.of(previous), restored.getDenyRules().get("existing"));
                                return restored.withAddedRules(List.of(inherited));
                            });
            verifyNoInteractions(journal);
            var denied =
                    agent.streamEvents(PROMPT, scoped)
                            .ofType(ToolResultEndEvent.class)
                            .collectList()
                            .block(TIMEOUT);
            assertTrue(
                    denied.stream().anyMatch(event -> event.getState() == ToolResultState.DENIED));
            assertEquals(0, counter.get());
            verify(journal).open(any(), any());

            var saved = agent.getAgentState(context("inspect")).getPermissionContext();
            assertEquals(List.of(previous), saved.getDenyRules().get("existing"));
            assertEquals(List.of(inherited), saved.getDenyRules().get("write"));
        }
    }

    @Test
    void copiedContextDoesNotApplyResolverToAnotherAgentThreadOrRun() {
        var calls = new AtomicInteger();
        try (var target = agent(new InMemoryThreadJournalStore(), textModel(), new Toolkit());
                var other = agent(new InMemoryThreadJournalStore(), textModel(), new Toolkit())) {
            RuntimeContext scoped =
                    target.withInvocationPermissionResolver(
                            context("target"),
                            permissions -> {
                                calls.incrementAndGet();
                                return permissions;
                            });

            other.call(PROMPT, RuntimeContext.builder(scoped).build()).block(TIMEOUT);
            target.call(PROMPT, RuntimeContext.builder(scoped).threadId("other-thread").build())
                    .block(TIMEOUT);
            target.call(PROMPT, RuntimeContext.builder(scoped).runId("other-run").build())
                    .block(TIMEOUT);
            assertEquals(0, calls.get());

            target.call(PROMPT, scoped).block(TIMEOUT);
            assertEquals(1, calls.get());
        }
    }

    @Test
    void resolverFailureReleasesWriterAndPreservesInitialPolicy() {
        var model = textModel();
        var journal = new InMemoryThreadJournalStore();
        try (var previous = agent(journal, model, new Toolkit())) {
            previous.replacePermissionContext(
                    context("seed"), PermissionContextState.builder().build());
        }
        var initial = PermissionContextState.builder().mode(PermissionMode.BYPASS).build();
        try (var agent =
                builder(journal, model, new Toolkit()).permissionContext(initial).build()) {
            RuntimeContext scoped =
                    agent.withInvocationPermissionResolver(
                            context("failure"),
                            permissions -> {
                                throw new IllegalStateException("policy unavailable");
                            });
            var error =
                    assertThrows(
                            IllegalStateException.class,
                            () -> agent.call(PROMPT, scoped).block(TIMEOUT));
            assertEquals("policy unavailable", error.getMessage());
            verify(model, never()).stream(anyList(), anyList(), any());

            assertEquals(
                    "done", agent.call(PROMPT, context("retry")).block(TIMEOUT).getTextContent());
            assertEquals(initial, agent.getAgentState(context("inspect")).getPermissionContext());
        }
    }

    private static ReActAgent agent(ThreadJournalStore journal, Model model, Toolkit toolkit) {
        return builder(journal, model, toolkit).build();
    }

    private static ReActAgent.Builder builder(
            ThreadJournalStore journal, Model model, Toolkit toolkit) {
        return ReActAgent.builder()
                .name("permission-agent")
                .agentId("permission-agent")
                .model(model)
                .toolkit(toolkit)
                .threadJournalStore(journal)
                .maxIters(3);
    }

    private static RuntimeContext context(String runId) {
        return RuntimeContext.builder().userId("user").sessionId("session").runId(runId).build();
    }

    private static PermissionRule deny(String tool) {
        return new PermissionRule(tool, null, PermissionBehavior.DENY, "host");
    }

    private static Model textModel() {
        var model = mock(Model.class);
        when(model.getModelName()).thenReturn("test");
        when(model.stream(anyList(), anyList(), any())).thenReturn(Flux.just(textResponse()));
        return model;
    }

    private static ChatResponse textResponse() {
        return ChatResponse.builder()
                .content(List.of(TextBlock.builder().text("done").build()))
                .build();
    }
}
