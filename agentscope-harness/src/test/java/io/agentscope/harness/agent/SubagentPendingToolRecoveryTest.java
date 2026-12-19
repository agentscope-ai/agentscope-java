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
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.journal.JournalProjection;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.journal.WorkspaceThreadJournalStore;
import io.agentscope.harness.agent.middleware.SubagentEntry;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.WorkspaceMode;
import io.agentscope.harness.agent.testing.HarnessQuiescence;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

/** Regression coverage for Issue #3016: recovery must reach automatically built subagents. */
@HarnessQuiescence
class SubagentPendingToolRecoveryTest {

    private static final String CALL_ID = "interrupted-call";

    /** A fresh context per execution: one runId belongs to exactly one agent call. */
    private static RuntimeContext context() {
        return RuntimeContext.builder().userId("user").sessionId("child-session").build();
    }

    // One child call serializes ~30 SQLite journal commits (connection-per-op, DELETE journal,
    // synchronous=EXTRA). Windows CI's parallel builds plus real-time AV scans of the fresh
    // -journal files can stall those fsyncs for tens of seconds — a 2026-10-23 run (PR #3731)
    // blew past the former 30s guard with escalating per-iteration times (3.6s/10.1s/30.7s).
    // 60s is ~2x the worst observed call; the healthy path stays sub-second and the guard
    // against real hangs remains.
    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    @TempDir Path workspace;

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void automaticSubagentInheritsParentSetting(boolean declared, boolean enabled) {
        HarnessAgent.Builder parent =
                parent(new MockModel("unused"), new InMemoryAgentStateStore())
                        .enablePendingToolRecovery(enabled);
        try (HarnessAgent child = child(parent, declared)) {
            assertEquals(enabled, child.getDelegate().isPendingToolRecoveryEnabled());
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void declaredSubagentCanOverrideParentSetting(boolean parentEnabled, boolean override) {
        HarnessAgent.Builder parent =
                parent(new MockModel("unused"), new InMemoryAgentStateStore())
                        .enablePendingToolRecovery(parentEnabled);
        try (HarnessAgent child = child(parent, true, override)) {
            assertEquals(override, child.getDelegate().isPendingToolRecoveryEnabled());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void workspaceSpecOverrideReachesConstructedChild(boolean override) throws Exception {
        Path specs = Files.createDirectories(workspace.resolve("subagents"));
        Files.writeString(
                specs.resolve("worker.md"),
                "---\ndescription: Worker\nenable_pending_tool_recovery: "
                        + override
                        + "\n---\nComplete the task.\n");
        SubagentEntry entry =
                parent(new MockModel("unused"), new InMemoryAgentStateStore())
                        .enablePendingToolRecovery(!override)
                        .buildSubagentEntries(workspace)
                        .stream()
                        .filter(candidate -> "worker".equals(candidate.name()))
                        .findFirst()
                        .orElseThrow();
        try (HarnessAgent child = (HarnessAgent) entry.factory().create(context())) {
            assertEquals(override, child.getDelegate().isPendingToolRecoveryEnabled());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void recoveryRemainsDisabledByDefault(boolean declared) {
        try (HarnessAgent child =
                child(parent(new MockModel("unused"), new InMemoryAgentStateStore()), declared)) {
            assertEquals(false, child.getDelegate().isPendingToolRecoveryEnabled());
        }
    }

    @Test
    void disablingRecoveryAgainUpdatesBothDelegateAndChildConfiguration() {
        HarnessAgent.Builder parent =
                parent(new MockModel("unused"), new InMemoryAgentStateStore())
                        .enablePendingToolRecovery(true)
                        .enablePendingToolRecovery(false);
        try (HarnessAgent child = child(parent, true)) {
            assertEquals(false, child.getDelegate().isPendingToolRecoveryEnabled());
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void fromAgentPreservesSettingForAutomaticSubagents(boolean declared, boolean enabled) {
        try (ReActAgent source =
                ReActAgent.builder()
                        .name("source")
                        .model(new MockModel("unused"))
                        .enablePendingToolRecovery(enabled)
                        .build()) {
            HarnessAgent.Builder parent =
                    HarnessAgent.Builder.fromAgent(source)
                            .workspace(workspace)
                            .stateStore(new InMemoryAgentStateStore())
                            .disableMemoryHooks();
            try (HarnessAgent child = child(parent, declared)) {
                assertEquals(enabled, child.getDelegate().isPendingToolRecoveryEnabled());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void rebuiltChildUsesPersistedFailureRegardlessOfRecoverySetting(
            boolean declared, boolean enabled) {
        Path stateDirectory = workspace.resolve("state");
        RuntimeException failure = new IllegalStateException("acting failed before tool execution");
        HarnessAgent.Builder failingParent =
                parent(
                                MockModel.withToolCall("unfinished_tool", CALL_ID, Map.of()),
                                new JsonFileAgentStateStore(stateDirectory))
                        .enablePendingToolRecovery(true)
                        .middleware(
                                new MiddlewareBase() {
                                    @Override
                                    public Set<ExtensionPoint> activePoints() {
                                        return EnumSet.of(ExtensionPoint.ON_ACTING);
                                    }

                                    @Override
                                    public Flux<AgentEvent> onActing(
                                            Agent agent,
                                            RuntimeContext context,
                                            ActingInput input,
                                            Function<ActingInput, Flux<AgentEvent>> next) {
                                        return Flux.error(failure);
                                    }
                                });

        ThreadKey childKey;
        try (HarnessAgent child = child(failingParent, declared)) {
            childKey = child.threadKey(context());
            assertSame(
                    failure,
                    assertThrows(
                            IllegalStateException.class,
                            () -> child.call(List.of(user("start")), context()).block(TIMEOUT)));
        }

        // Reopen the native journal and rebuild the child; a legacy state store cannot hide the
        // bug.
        JsonFileAgentStateStore reopenedStore = new JsonFileAgentStateStore(stateDirectory);
        var reopenedLog =
                new WorkspaceThreadJournalStore(new LocalFilesystem(workspace.resolve("journal")))
                        .open(childKey, context());
        AgentState persisted = JournalProjection.read(reopenedLog).restore();
        assertTrue(
                persisted.getContext().stream()
                        .flatMap(msg -> msg.getContentBlocks(ToolUseBlock.class).stream())
                        .anyMatch(tool -> CALL_ID.equals(tool.getId())));
        List<ToolResultBlock> saved = results(persisted.getContext());
        assertEquals(1, saved.size());
        assertEquals(CALL_ID, saved.get(0).getId());
        assertEquals(ToolResultState.ERROR, saved.get(0).getState());

        MockModel recoveryModel = new MockModel("recovered");
        HarnessAgent.Builder recoveryParent =
                parent(recoveryModel, reopenedStore).enablePendingToolRecovery(enabled);
        try (HarnessAgent child = child(recoveryParent, declared)) {
            assertEquals(
                    "recovered",
                    child.call(List.of(user("continue")), context())
                            .block(TIMEOUT)
                            .getTextContent());
            List<ToolResultBlock> savedResults = results(recoveryModel.getLastMessages());
            assertEquals(1, savedResults.size());
            assertEquals(CALL_ID, savedResults.get(0).getId());
            assertEquals(ToolResultState.ERROR, savedResults.get(0).getState());
            assertTrue(
                    savedResults.get(0).getOutput().stream()
                            .filter(TextBlock.class::isInstance)
                            .map(TextBlock.class::cast)
                            .anyMatch(text -> text.getText().contains("reply_failed")));
            assertTrue(
                    recoveryModel.getLastMessages().stream()
                            .anyMatch(msg -> "continue".equals(msg.getTextContent())));
        }
        assertEquals(1, results(JournalProjection.read(reopenedLog).restore().getContext()).size());
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void childRespectsRecoveryAfterSubscriptionCancellation(boolean declared, boolean enabled)
            throws Exception {
        CountDownLatch actingSubscribed = new CountDownLatch(1);
        CountDownLatch actingCancelled = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        MockModel model =
                new MockModel(
                        messages ->
                                List.of(
                                        ChatResponse.builder()
                                                .content(
                                                        calls.incrementAndGet() == 2
                                                                ? List.of(
                                                                        ToolUseBlock.builder()
                                                                                .id(CALL_ID)
                                                                                .name(
                                                                                        "unfinished_tool")
                                                                                .input(Map.of())
                                                                                .build())
                                                                : List.of(
                                                                        TextBlock.builder()
                                                                                .text("recovered")
                                                                                .build()))
                                                .build()));
        HarnessAgent.Builder parent =
                parent(model, new InMemoryAgentStateStore())
                        .enablePendingToolRecovery(enabled)
                        .middleware(
                                new MiddlewareBase() {
                                    @Override
                                    public Set<ExtensionPoint> activePoints() {
                                        return EnumSet.of(ExtensionPoint.ON_ACTING);
                                    }

                                    @Override
                                    public Flux<AgentEvent> onActing(
                                            Agent agent,
                                            RuntimeContext context,
                                            ActingInput input,
                                            Function<ActingInput, Flux<AgentEvent>> next) {
                                        return Flux.<AgentEvent>never()
                                                .doOnSubscribe(
                                                        ignored -> actingSubscribed.countDown())
                                                .doOnCancel(actingCancelled::countDown);
                                    }
                                });
        try (HarnessAgent child = child(parent, declared)) {
            // Establish a reusable native session, then interrupt during acting.
            child.call(List.of(user("initialize")), context()).block(TIMEOUT);
            Disposable subscription = child.call(List.of(user("start")), context()).subscribe();
            try {
                assertTrue(actingSubscribed.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            } finally {
                subscription.dispose();
            }
            assertTrue(actingCancelled.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
            // Cancellation starts asynchronous journal cleanup; wait for its committed run/end.
            Flux.interval(Duration.ZERO, Duration.ofMillis(10))
                    .filter(
                            ignored ->
                                    child.threadJournal(context()).head().owner() == null
                                            && JournalProjection.read(
                                                            child.threadJournal(context()))
                                                    .activeRuns()
                                                    .isEmpty())
                    .next()
                    .block(TIMEOUT);
            AgentState cancelledState = child.getDelegate().getAgentState("user", "child-session");
            assertTrue(results(cancelledState.getContext()).isEmpty());
            assertTrue(
                    cancelledState.getContext().stream()
                            .flatMap(msg -> msg.getContentBlocks(ToolUseBlock.class).stream())
                            .anyMatch(tool -> CALL_ID.equals(tool.getId())));

            if (!enabled) {
                IllegalStateException thrown =
                        assertThrows(
                                IllegalStateException.class,
                                () ->
                                        child.call(List.of(user("continue")), context())
                                                .block(TIMEOUT));
                assertTrue(
                        thrown.getMessage().contains("Pending tool calls exist without results"));
                assertEquals(2, model.getCallCount());
                assertTrue(
                        results(
                                        child.getDelegate()
                                                .getAgentState("user", "child-session")
                                                .getContext())
                                .isEmpty());
                return;
            }
            assertEquals(
                    "recovered",
                    child.call(List.of(user("continue")), context())
                            .block(TIMEOUT)
                            .getTextContent());
            assertEquals(3, model.getCallCount());
            assertEquals(ToolResultState.ERROR, results(model.getLastMessages()).get(0).getState());
            assertEquals(
                    List.of(CALL_ID),
                    results(model.getLastMessages()).stream().map(ToolResultBlock::getId).toList());
        }
    }

    private HarnessAgent.Builder parent(Model model, AgentStateStore store) {
        return HarnessAgent.builder()
                .model(model)
                .workspace(workspace)
                .stateStore(store)
                .threadJournalStore(
                        new WorkspaceThreadJournalStore(
                                new LocalFilesystem(workspace.resolve("journal"))))
                .disableFilesystemTools()
                .disableShellTool()
                .disableMemoryTools()
                .disableMemoryHooks()
                .disableCompaction()
                .disableToolResultEviction();
    }

    private HarnessAgent child(HarnessAgent.Builder parent, boolean declared) {
        return child(parent, declared, null);
    }

    private HarnessAgent child(HarnessAgent.Builder parent, boolean declared, Boolean override) {
        String name = declared ? "worker" : "general-purpose";
        if (declared) {
            parent.subagent(
                    SubagentDeclaration.builder()
                            .name(name)
                            .description("Worker")
                            .inlineAgentsBody("Complete the task.")
                            .enablePendingToolRecovery(override)
                            .workspaceMode(WorkspaceMode.SHARED)
                            .build());
        }
        SubagentEntry entry =
                parent.buildSubagentEntries(workspace).stream()
                        .filter(candidate -> name.equals(candidate.name()))
                        .findFirst()
                        .orElseThrow();
        return (HarnessAgent) entry.factory().create(context());
    }

    private static List<ToolResultBlock> results(List<Msg> messages) {
        return messages.stream()
                .flatMap(msg -> msg.getContentBlocks(ToolResultBlock.class).stream())
                .toList();
    }

    private static Msg user(String text) {
        return Msg.builder()
                .name("user")
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }
}
