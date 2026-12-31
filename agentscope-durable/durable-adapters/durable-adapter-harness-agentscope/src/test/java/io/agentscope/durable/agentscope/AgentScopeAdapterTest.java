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

package io.agentscope.durable.agentscope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.journal.RecordedModels;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolExecutionDetails;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelUtils;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.HttpTransportException;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.state.EvidenceBinding;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.TaskVerification;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.durable.DelegatedJobExecutor;
import io.agentscope.durable.DelegationExecutor;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableSettings;
import io.agentscope.durable.DurableTurn;
import io.agentscope.durable.DurableTypes.BlockerKind;
import io.agentscope.durable.DurableTypes.CheckpointEligibility;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.DelegationTarget;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.Failure;
import io.agentscope.durable.DurableTypes.HarnessSelector;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.LiveEvent;
import io.agentscope.durable.DurableTypes.ModelObservation;
import io.agentscope.durable.DurableTypes.ModelStatus;
import io.agentscope.durable.DurableTypes.RecoveryPolicy;
import io.agentscope.durable.DurableTypes.RunStatus;
import io.agentscope.durable.DurableTypes.RunView;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.Signal;
import io.agentscope.durable.DurableTypes.StepPhase;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import io.agentscope.durable.DurableTypes.TokenUsage;
import io.agentscope.durable.DurableTypes.ToolExecutionStatus;
import io.agentscope.durable.DurableTypes.TurnBlocker;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.VerificationView;
import io.agentscope.durable.EventProjection;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.Executor;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.SessionBackend.DispatchSchedule;
import io.agentscope.durable.SessionEventClient;
import io.agentscope.durable.SessionStreamEvent;
import io.agentscope.durable.SessionStreamEvent.SnapshotReset;
import io.agentscope.durable.ThreadState;
import io.agentscope.durable.ToolBinding;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.TurnScheduler;
import io.agentscope.durable.Wakeups;
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpointCodec;
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpoints;
import io.agentscope.durable.codec.agentscope.DurableEventSchemas;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

class AgentScopeAdapterTest {
    @TempDir Path directory;
    private final SessionKey key = new SessionKey("user", "session");

    /**
     * Turn-completion budget for resume/recovery awaits. 5s was breached on loaded -T1C runners
     * while the turn kept progressing: #4204 (confirmed by a green same-commit re-run), #4191 and
     * #4246 all failed `turn.await(5s)` after 6.7–8.5s with the turn one step from terminal.
     * 30s is the repo's established deflake tier (#3726/#3774); happy path returns as soon as the
     * turn completes.
     */
    private static final Duration TURN_DEADLINE = Duration.ofSeconds(30);

    static final class ScriptedModel implements Model {
        final List<List<Msg>> inputs = new CopyOnWriteArrayList<>();
        final boolean tool;

        final Map<String, Object> arguments;

        ScriptedModel(boolean tool) {
            this(tool, Map.of("value", 7));
        }

        ScriptedModel(boolean tool, Map<String, Object> arguments) {
            this.tool = tool;
            this.arguments = arguments;
        }

        public String getModelName() {
            return "fixture";
        }

        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            inputs.add(List.copyOf(messages));
            boolean applied =
                    messages.stream()
                            .anyMatch(
                                    m ->
                                            m.getContentBlocks(ToolResultBlock.class).stream()
                                                    .anyMatch(
                                                            r ->
                                                                    "call-1".equals(r.getId())
                                                                            && !r.isSuspended()));
            return Flux.just(
                    ChatResponse.builder()
                            .content(
                                    tool && !applied
                                            ? List.of(
                                                    ToolUseBlock.builder()
                                                            .id("call-1")
                                                            .name("job")
                                                            .input(arguments)
                                                            .build())
                                            : List.of(TextBlock.builder().text("done").build()))
                            .build());
        }
    }

    @Test
    void nativeEvidenceCheckRequiresMatchingIndependentEvidence() {
        var original = ToolUseBlock.builder().id("call").name("charge").input(Map.of()).build();
        var dispatch =
                new NativeToolRecovery.Dispatch(
                        new ThreadKey(new SessionKey("app", "session"), "thread"),
                        "turn",
                        "action",
                        original,
                        NativeToolRecovery.Replay.NEVER);
        var check =
                new NativeToolRecovery.ModelCheck(
                        new ScriptedModel(false),
                        (operation, hint) -> {
                            throw new AssertionError(
                                    "A prose response must not trigger evidence lookup");
                        });
        assertTrue(check.check(dispatch).isEmpty());

        var model = org.mockito.Mockito.mock(Model.class);
        var query =
                ToolUseBlock.builder()
                        .id("lookup")
                        .name("verify_outcome")
                        .input(Map.of("hint", "receipt"))
                        .build();
        doReturn(Flux.just(ChatResponse.builder().content(List.of(query)).build()))
                .when(model)
                .stream(any(), any(), any());
        var wrongReceipt =
                new NativeToolRecovery.Evidence(
                        "receipt-1",
                        ToolResultBlock.success("ok").withIdAndName("another-call", "charge"));
        var lookups = new AtomicInteger();
        check =
                new NativeToolRecovery.ModelCheck(
                        model,
                        (operation, hint) -> {
                            assertEquals(dispatch, operation);
                            assertEquals("receipt", hint);
                            lookups.incrementAndGet();
                            return java.util.Optional.of(wrongReceipt);
                        });
        assertTrue(check.check(dispatch).isEmpty());
        assertEquals(1, lookups.get());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new NativeToolRecovery.Evidence(
                                "receipt-1", ToolResultBlock.text("still running")));
    }

    AgentScopeAdapter adapter(Model model, PermissionMode mode, Map<String, String> bindings) {
        return AgentScopeAdapter.forReAct(
                binding -> {
                    var toolkit = new Toolkit();
                    toolkit.registerSchema(
                            ToolSchema.builder()
                                    .name("job")
                                    .description("external fixture")
                                    .parameters(
                                            Map.of(
                                                    "type",
                                                    "object",
                                                    "properties",
                                                    Map.of("value", Map.of("type", "integer"))))
                                    .build());
                    return ReActAgent.builder()
                            .name("durable-fixture")
                            .model(model)
                            .toolkit(toolkit)
                            .permissionContext(
                                    mode == PermissionMode.BYPASS
                                            ? PermissionContextState.builder().mode(mode).build()
                                            : PermissionContextState.builder()
                                                    .mode(mode)
                                                    .addAskRule(
                                                            "job",
                                                            new PermissionRule(
                                                                    "job",
                                                                    null,
                                                                    PermissionBehavior.ASK,
                                                                    "test"))
                                                    .build());
                },
                bindings);
    }

    DurableRuntime runtime(SessionBackend backend, AgentScopeAdapter adapter, Executor executor) {
        return runtime(backend, adapter, executor, LiveEvents.local());
    }

    DurableRuntime runtime(
            SessionBackend backend,
            AgentScopeAdapter adapter,
            Executor executor,
            LiveEvents liveEvents) {
        var builder =
                DurableRuntime.builder()
                        .backend(backend)
                        .harness("agent", "v1", adapter)
                        .checkpoints("agent", AgentScopeCheckpoints::restore)
                        .recoveryPolicy(new RecoveryPolicy(3, 1, 4))
                        .liveEvents(liveEvents)
                        .pollInterval(Duration.ofMillis(1));
        if (executor != null) builder.executor("jobs", executor);
        return builder.build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replacementEnforcesTurnBudgetBeforeTheNextCall(boolean byTokens) {
        var source = new ScriptedModel(true);
        var settings = DurableSettings.builder().modelRetry(new RecoveryPolicy(1, 50, 200));
        if (byTokens) settings.maxTokensPerTurn(8);
        else settings.maxModelCallsPerTurn(1);
        var policy = settings.build();
        var thread = new ThreadKey(key, "main");
        Model model =
                new Model() {
                    public String getModelName() {
                        return source.getModelName();
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        assertEquals(2, options.getExecutionConfig().getMaxAttempts());
                        assertEquals(
                                Duration.ofMillis(50),
                                options.getExecutionConfig().getInitialBackoff());
                        return source.stream(messages, tools, options)
                                .map(
                                        response ->
                                                ChatResponse.builder()
                                                        .content(response.getContent())
                                                        .usage(new ChatUsage(7, 3, 0))
                                                        .build());
                    }
                };
        var adapter = adapter(model, PermissionMode.BYPASS, Map.of());
        try (var backend = LocalBackend.open(directory.resolve("budget"))) {
            String id;
            try (var first =
                    DurableRuntime.builder()
                            .backend(backend)
                            .harness("agent", "v1", adapter)
                            .settings(policy)
                            .build()) {
                var turn = first.createSession(key, "agent").submit("first", "perform job");
                first.tick(thread);
                assertEquals(TurnStatus.WAITING, turn.status().status());
                assertTrue(policy.remaining(turn.usage()).exhausted());
                assertEquals(10, turn.usage().total().knownTokens());
                id = turn.turnId();
                turn.respond(
                        "manual",
                        turn.pendingInteractions().get(0).id(),
                        DurableJson.value("done"));
            }
            try (var next =
                    DurableRuntime.builder()
                            .backend(backend)
                            .harness("agent", "v1", adapter)
                            .settings(
                                    k -> {
                                        assertEquals(thread, k);
                                        return policy;
                                    })
                            .build()) {
                var session = next.getSession(key);
                var turn = session.getTurn(id);
                next.tick(thread);
                assertEquals(TurnStatus.FAILED, turn.status().status());
                assertTrue(
                        turn.status()
                                .error()
                                .contains(byTokens ? "maxTokensPerTurn" : "maxModelCallsPerTurn"));
                assertEquals(1, source.inputs.size());
                assertEquals(1, session.usage().total().calls());
                assertEquals(1, turn.usage().tools().get("job").calls());
                assertEquals(0, turn.usage().tools().get("job").reports());
                var second = session.submit("second", "continue");
                next.tick(thread);
                assertEquals(1, second.usage().total().calls());
                assertEquals(2, session.usage().total().calls());
            }
        }
    }

    @Test
    void harnessCompactionAndReasoningAreAccountedSeparatelyAcrossHosts() {
        var reasoning = new ScriptedModel(false);
        var summary = new ScriptedModel(false);
        var adapter =
                AgentScopeAdapter.forHarness(
                        binding ->
                                HarnessAgent.builder()
                                        .name("compact")
                                        .model(reasoning)
                                        .workspace(directory)
                                        .abstractFilesystem(
                                                new RemoteFilesystem(
                                                        binding.workspace(), List.of("workspace")))
                                        .compaction(
                                                CompactionConfig.builder()
                                                        .model(summary)
                                                        .triggerMessages(3)
                                                        .keepTokens(0)
                                                        .keepMessages(1)
                                                        .build()),
                        List.of());
        var thread = new ThreadKey(key, "main");
        try (var backend = LocalBackend.open(directory.resolve("compaction"))) {
            try (var first = runtime(backend, adapter, null)) {
                var initial =
                        first.createSession(key, "agent").submit("one", "first topic ".repeat(500));
                first.tick(thread);
                assertEquals(TurnStatus.SUCCEEDED, initial.status().status());
                assertEquals(1, initial.usage().total().calls());
            }
            try (var next = runtime(backend, adapter, null)) {
                var session = next.getSession(key);
                var followUp = session.submit("two", "latest request");
                next.tick(thread);
                assertNull(next.lastFailure(thread));
                assertEquals(TurnStatus.SUCCEEDED, followUp.status().status());
                assertEquals(1, summary.inputs.size());
                assertTrue(
                        reasoning.inputs.get(1).stream()
                                .anyMatch(
                                        message ->
                                                "__compaction_summary__"
                                                        .equals(message.getName())));
                assertTrue(
                        reasoning.inputs.get(1).stream()
                                .anyMatch(
                                        message ->
                                                "latest request".equals(message.getTextContent())));
                assertEquals(2, followUp.usage().total().calls());
                assertEquals(3, session.usage().total().calls());
                assertEquals(
                        1,
                        followUp.usage().models().stream()
                                .filter(m -> m.purpose().equals("SUMMARY"))
                                .count());
            }
        }
    }

    @Test
    void replacementLoadsOneFrameAndReplaysItsCapturedJournal() {
        var model = new ScriptedModel(false);
        var adapter = adapter(model, PermissionMode.BYPASS, Map.of());
        var thread = new ThreadKey(key, "main");
        try (var backend = spy(LocalBackend.open(directory.resolve("captured-frame")))) {
            try (var firstHost = runtime(backend, adapter, null)) {
                var first = firstHost.createSession(key, "agent").submit("first", "original");
                firstHost.tick(thread);
                assertEquals(TurnStatus.SUCCEEDED, first.status().status());
            }
            clearInvocations(backend);
            try (var replacement = runtime(backend, adapter, null)) {
                var second = replacement.getSession(key).submit("second", "follow up");
                replacement.tick(thread);
                assertEquals(TurnStatus.SUCCEEDED, second.status().status());
                assertTrue(
                        model.inputs.get(model.inputs.size() - 1).stream()
                                .anyMatch(message -> "original".equals(message.getTextContent())));
            }
            verify(backend).recover(any());
            verify(backend).frame(any());
            verify(backend).replayJournal(any(), any(), anyLong(), anyInt());
        }
    }

    @Test
    void adapterOwnsTheInvocationJournalConfiguration() {
        var adapter =
                AgentScopeAdapter.forReAct(
                        binding ->
                                ReActAgent.builder()
                                        .name("journal-owner")
                                        .model(new ScriptedModel(false))
                                        .journalEnabled(false),
                        Map.of());
        try (var backend = LocalBackend.open(directory.resolve("journal-owner"));
                var runtime = runtime(backend, adapter, null)) {
            var turn = runtime.createSession(key, "agent").submit("request", "hello");
            runtime.tick(new ThreadKey(key, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
            assertTrue(!backend.checkpoints(new ThreadKey(key, "main"), 0, 1000).isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"task", "message", "invalid", "blank", "extra"})
    void routedLocalToolUsesDurableChildRunAndResumesParentAfterHostRestart(String form)
            throws Exception {
        var arguments =
                switch (form) {
                    case "task" -> Map.<String, Object>of("task", "child prompt");
                    case "message" ->
                            Map.<String, Object>of(
                                    "schemaVersion",
                                    "1",
                                    "content",
                                    List.of(Map.of("type", "text", "text", "child prompt")));
                    case "invalid" -> Map.<String, Object>of("task", 7);
                    case "blank" -> Map.<String, Object>of("task", " ");
                    default -> Map.<String, Object>of("task", "child prompt", "extra", true);
                };
        boolean valid = form.equals("task") || form.equals("message");
        var parentModel = new ScriptedModel(true, arguments);
        var childModel = new ScriptedModel(false);
        var localCalls = new AtomicInteger();
        var parent =
                AgentScopeAdapter.forReAct(
                        binding -> {
                            var toolkit = new Toolkit();
                            toolkit.registerAgentTool(
                                    new ToolBase(
                                            ToolBase.builder()
                                                    .name("job")
                                                    .description("Child Agent")
                                                    .inputSchema(Map.of("type", "object"))) {
                                        public Mono<ToolResultBlock> callAsync(
                                                ToolCallParam param) {
                                            localCalls.incrementAndGet();
                                            return Mono.just(
                                                    ToolResultBlock.text(
                                                            "must execute through child Turn"));
                                        }
                                    });
                            return ReActAgent.builder()
                                    .name("parent")
                                    .model(parentModel)
                                    .toolkit(toolkit)
                                    .permissionContext(
                                            PermissionContextState.builder()
                                                    .mode(PermissionMode.BYPASS)
                                                    .build());
                        },
                        Map.of("job", "children"));
        var child = adapter(childModel, PermissionMode.BYPASS, Map.of());
        try (var backend = LocalBackend.open(directory.resolve("child-turn"))) {
            var binding = new ThreadBinding("child", "v1", AgentScopeCheckpointCodec.STATE_VERSION);
            var children = AgentScopeAdapter.isolatedChild(backend, binding, 1);
            String turn;
            try (var runtime =
                    DurableRuntime.builder()
                            .backend(backend)
                            .harness("parent", "v1", parent)
                            .harness("child", "v1", child)
                            .executor("children", children)
                            .releaseDelay(Duration.ZERO)
                            .build()) {
                runtime.createSession(key, "parent").mainThread().view().definition();
                turn = runtime.getSession(key).submit("parent-request", "delegate").turnId();
                runtime.tick(new ThreadKey(key, "main"));
                assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
                assertEquals(
                        TurnStatus.WAITING,
                        backend.turn(new ThreadKey(key, "main"), turn).status());
                runtime.tick(new ThreadKey(key, "main"));
                assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
                var action = runtime.getSession(key).getTurn(turn).getToolCall("call-1");
                var request =
                        backend.execution(new ThreadKey(key, "main"), action.executionId())
                                .request();
                if (!valid) {
                    assertEquals(ToolExecutionStatus.FAILED, action.status());
                    assertTrue(backend.delegation(request).isEmpty());
                    assertEquals(1, backend.threads(key, null, 100).items().size());
                    assertTrue(childModel.inputs.isEmpty());
                    return;
                }
                var original = backend.delegation(request).orElseThrow().child();
                var repeated =
                        DelegationExecutor.isolated(
                                        backend,
                                        binding,
                                        1,
                                        ignored -> {
                                            throw new AssertionError(
                                                    "A committed delegation must not be remapped");
                                        })
                                .startExecution(request);
                assertEquals(original.turnId(), repeated.handle());
                assertEquals(
                        TurnStatus.WAITING,
                        backend.turn(new ThreadKey(key, "main"), turn).status());
            }
            try (var replacement =
                    DurableRuntime.builder()
                            .backend(backend)
                            .harness("parent", "v1", parent)
                            .harness("child", "v1", child)
                            .executor("children", children)
                            .releaseDelay(Duration.ZERO)
                            .build()) {
                for (int attempt = 0;
                        attempt < 10
                                && !backend.turn(new ThreadKey(key, "main"), turn)
                                        .status()
                                        .terminal();
                        attempt++) {
                    for (var session : backend.sessions(null, 100))
                        for (var thread : backend.threads(session.key(), null, 100).items())
                            replacement.tick(thread.definition().key());
                    Thread.sleep(20);
                }
                assertEquals(
                        TurnStatus.SUCCEEDED,
                        backend.turn(new ThreadKey(key, "main"), turn).status(),
                        () -> String.valueOf(replacement.lastFailure(new ThreadKey(key, "main"))));
                assertEquals(0, localCalls.get());
                assertEquals(1, childModel.inputs.size());
                assertTrue(
                        childModel.inputs.get(0).stream()
                                .anyMatch(msg -> "child prompt".equals(msg.getTextContent())));
                assertEquals(2, parentModel.inputs.size());
                var session = replacement.getSession(key);
                assertEquals(2, session.mainThread().usage().total().calls());
                assertEquals(3, session.usage().total().calls());
                assertEquals(1, backend.sessions(null, 100).size());
                assertEquals(2, backend.threads(key, null, 100).items().size());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void physicalModelRetriesHaveSeparateUsageAndDoNotInventMissingCounts(boolean finalUsage) {
        var count = new AtomicInteger();
        Model model =
                new Model() {
                    public String getModelName() {
                        return "fixture";
                    }

                    @Override
                    public boolean observesProviderAttempts() {
                        return true;
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        assertEquals(2, options.getExecutionConfig().getMaxAttempts());
                        return ModelUtils.applyTimeoutAndRetry(
                                Flux.defer(
                                        () -> {
                                            if (count.incrementAndGet() == 1)
                                                return Flux.concat(
                                                        Flux.just(
                                                                ChatResponse.builder()
                                                                        .content(List.of())
                                                                        .usage(
                                                                                new ChatUsage(
                                                                                        4, 1, 0))
                                                                        .build()),
                                                        Flux.error(
                                                                new HttpTransportException(
                                                                        "retry once", 503, "")));
                                            var usage =
                                                    ChatResponse.builder()
                                                            .content(List.of())
                                                            .usage(
                                                                    finalUsage
                                                                            ? new ChatUsage(
                                                                                    10, 5, 0)
                                                                            : null)
                                                            .build();
                                            return Flux.just(
                                                    usage,
                                                    ChatResponse.builder()
                                                            .content(
                                                                    List.of(
                                                                            TextBlock.builder()
                                                                                    .text("answer")
                                                                                    .build()))
                                                            .build());
                                        }),
                                options,
                                null,
                                "fixture",
                                "test");
                    }
                };
        var policy =
                DurableSettings.builder()
                        .modelRetry(new RecoveryPolicy(1, 1, 1))
                        .maxModelCallsPerTurn(1)
                        .build();
        try (var backend = LocalBackend.open(directory.resolve("usage"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(
                                        "agent",
                                        "v1",
                                        adapter(model, PermissionMode.BYPASS, Map.of()))
                                .settings(policy)
                                .build()) {
            var turn = runtime.createSession(key, "agent").submit("request", "hello");
            runtime.tick(new ThreadKey(key, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
            assertEquals(2, count.get());
            var run = turn.listRuns(null, 10).items().get(0);
            var calls = turn.listModelCalls(run.runId(), null, null, 10).items();
            assertEquals(1, calls.size());
            var call = calls.get(0);
            assertEquals(ModelObservation.PROVIDER_ATTEMPTS, call.observation());
            assertEquals(ModelStatus.COMPLETED, call.status());
            assertEquals(2, call.requests().size());
            assertNotEquals(call.requests().get(0).requestId(), call.requests().get(1).requestId());
            assertEquals(ModelStatus.FAILED, call.requests().get(0).status());
            assertEquals(finalUsage ? 14L : 4L, call.usage().inputTokens());
            assertFalse(call.usageComplete(), "Failed attempts cannot declare complete accounting");
            assertEquals(finalUsage, call.requests().get(1).usageComplete());
            var usage = turn.usage();
            assertEquals(1, usage.total().calls());
            assertEquals(2, usage.total().requests());
            assertEquals(1, usage.total().retries());
            assertFalse(usage.total().complete());
            assertEquals(finalUsage ? 20 : 5, usage.total().knownTokens());
            assertEquals("test", usage.models().get(0).provider());
            assertEquals(usage.total(), usage.models().get(0).usage());
            assertEquals(
                    0,
                    new BigDecimal(finalUsage ? "0.000026" : "0.000006")
                            .compareTo(
                                    usage.total()
                                            .estimateCost(BigDecimal.ONE, BigDecimal.valueOf(2))));
            assertEquals(usage, runtime.getSession(key).usage());
            if (!finalUsage) assertNull(call.requests().get(1).usage());
            assertEquals(call, turn.getModelCall(run.runId(), call.modelCallId()));
            assertEquals(calls, turn.listModelCalls(run.runId(), call.stepId(), null, 10).items());
            var thread = new ThreadKey(key, "main");
            var checkpoints = backend.checkpoints(thread, 0, 1000);
            var fact =
                    backend
                            .checkpointJournal(
                                    thread,
                                    Long.parseLong(
                                            checkpoints.get(checkpoints.size() - 1).position()),
                                    0,
                                    1000)
                            .stream()
                            .filter(value -> "model/end".equals(value.path("type").asText()))
                            .map(value -> DurableJson.parse(value.path("payloadJson").asText()))
                            .findFirst()
                            .orElseThrow();
            if (finalUsage) {
                assertEquals(
                        10,
                        fact.path(ModelCapture.OUTCOME).path("usage").path("inputTokens").asInt());
            } else {
                assertTrue(fact.path("usage").isNull());
                assertFalse(
                        fact.path(ModelCapture.OUTCOME).has("usage"),
                        "Replay must not inherit usage from a failed transport attempt");
            }
        }
    }

    @Test
    void inFlightModelReusesProviderKeyAcrossTakeover() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        Model model =
                new Model() {
                    public String getModelName() {
                        return "counting";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        calls.add(options.getAdditionalHeaders().get("Idempotency-Key"));
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(List.of(TextBlock.builder().text("done").build()))
                                        .build());
                    }
                };
        var thread = new ThreadKey(key, "main");
        try (var storage = LocalBackend.open(directory.resolve("in-flight-model"))) {
            var interrupted = spy(storage);
            doAnswer(
                            invocation -> {
                                if (!calls.isEmpty())
                                    throw new DurableException(
                                            DurableException.Code.UNAVAILABLE,
                                            "Interrupted after provider admission");
                                return invocation.callRealMethod();
                            })
                    .when(interrupted)
                    .commit(any(), any());
            String turn;
            try (var runtime =
                    runtime(interrupted, adapter(model, PermissionMode.BYPASS, Map.of()), null)) {
                turn = runtime.createSession(key, "agent").submit("one", "hello").turnId();
                runtime.tick(thread);
                assertEquals(1, calls.size());
            }
            Thread.sleep(5);
            try (var runtime =
                    runtime(storage, adapter(model, PermissionMode.BYPASS, Map.of()), null)) {
                runtime.tick(thread);
                assertEquals(TurnStatus.SUCCEEDED, storage.turn(thread, turn).status());
                assertEquals(2, calls.size());
                assertNotNull(calls.get(0));
                assertEquals(calls.get(0), calls.get(1));
                runtime.getSession(key).submit("two", "hello");
                runtime.tick(thread);
                assertEquals(3, calls.size());
                assertFalse(calls.get(0).equals(calls.get(2)));
            }
        }
    }

    @Test
    void receivedInputIsRetriedIfTheFirstHostStopsBeforeApplyingIt() {
        var model = new ScriptedModel(false);
        var adapter = adapter(model, PermissionMode.BYPASS, Map.of());
        var thread = new ThreadKey(key, "main");
        var stopped = new AtomicBoolean();
        try (var storage = LocalBackend.open(directory.resolve("input-receipt"))) {
            var failing = spy(storage);
            doAnswer(
                            invocation -> {
                                Commit command = invocation.getArgument(1);
                                if (command.journal() != null
                                        && command.journal().entries().stream()
                                                .anyMatch(
                                                        event ->
                                                                "input/received"
                                                                        .equals(
                                                                                event.path("type")
                                                                                        .asText()))) {
                                    stopped.set(true);
                                    throw new DurableException(
                                            DurableException.Code.UNAVAILABLE,
                                            "Stop before committing the received input");
                                }
                                return invocation.callRealMethod();
                            })
                    .when(failing)
                    .commit(any(), any());
            String turnId;
            String messageId;
            try (var first = runtime(failing, adapter, null)) {
                var turn =
                        first.createSession(key, "agent").submit("initial", "persist this input");
                turnId = turn.turnId();
                messageId = turn.status().inputMessageId();
                first.tick(thread);
                assertTrue(stopped.get());
                assertTrue(
                        storage.events(key, null, 100).events().stream()
                                .noneMatch(event -> event.type().equals("input.applied")));
            }
            try (var replacement = runtime(storage, adapter, null)) {
                replacement.start();
                var result =
                        replacement
                                .getSession(key)
                                .getTurn(turnId)
                                .await(TURN_DEADLINE)
                                .toCompletableFuture()
                                .join();
                assertEquals(TurnStatus.SUCCEEDED, result.status(), result.error());
            }
            assertEquals(1, model.inputs.size());
            assertEquals(
                    1,
                    model.inputs.get(0).stream()
                            .filter(message -> messageId.equals(message.getId()))
                            .count());
            var applied =
                    storage.events(key, null, 100).events().stream()
                            .filter(event -> event.type().equals("input.applied"))
                            .toList();
            assertEquals(1, applied.size());
            assertEquals(messageId, applied.get(0).data().required("messageId").asText());
            assertEquals(
                    "persist this input", applied.get(0).data().at("/content/0/text").asText());
        }
    }

    private static final JsonNode ANSWER_SCHEMA =
            DurableJson.parse(
                    """
                    {"type":"object","properties":{"answer":{"type":"integer"}},"required":["answer"]}
                    """);

    private static final class StructuredModel implements Model {
        private final boolean nativeOutput;
        private final String nativeText;
        private final List<JsonNode> schemas = new CopyOnWriteArrayList<>();

        StructuredModel(boolean nativeOutput) {
            this(nativeOutput, null);
        }

        StructuredModel(boolean nativeOutput, String nativeText) {
            this.nativeOutput = nativeOutput;
            this.nativeText = nativeText;
        }

        public String getModelName() {
            return "structured-fixture";
        }

        public boolean supportsNativeStructuredOutput() {
            return nativeOutput;
        }

        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            if (!nativeOutput) {
                assertTrue(
                        tools.stream()
                                .anyMatch(tool -> "generate_response".equals(tool.getName())));
                schemas.add(DurableJson.value(tools));
                var call =
                        ToolUseBlock.builder()
                                .id("response-1")
                                .name("generate_response")
                                .input(Map.of("response", Map.of("answer", 42)))
                                .build();
                return Flux.just(ChatResponse.builder().content(List.of(call)).build());
            }
            var format = options == null ? null : options.getResponseFormat();
            var schema =
                    DurableJson.value(format == null ? null : format.getJsonSchema().getSchema());
            schemas.add(schema);
            String text =
                    nativeText != null
                            ? nativeText
                            : switch (schema.path("type").asText()) {
                                case "object" -> "{\"answer\":42}";
                                case "array" -> "[1,2]";
                                default -> "plain";
                            };
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text(text).build()))
                            .build());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void structuredOutputSelectsSchemaPerTurn(boolean harness) {
        var model = new StructuredModel(true);
        var thread = new ThreadKey(key, "main");
        var choices = new java.util.HashMap<String, JsonNode>();
        var base =
                harness
                        ? AgentScopeAdapter.forHarness(
                                binding ->
                                        HarnessAgent.builder()
                                                .name("fixture")
                                                .workspace(directory)
                                                .model(model)
                                                .abstractFilesystem(
                                                        new RemoteFilesystem(
                                                                binding.workspace(),
                                                                List.of("workspace"))),
                                List.of())
                        : AgentScopeAdapter.forReAct(
                                binding -> ReActAgent.builder().name("fixture").model(model),
                                List.of());
        var adapter =
                base.withStructuredOutput(
                                (key, turn) -> {
                                    assertEquals(thread, key);
                                    return Optional.ofNullable(choices.get(turn));
                                })
                        .withThinking(new AgentScopeAdapter.ThinkingPolicy(false, false));
        var array = DurableJson.parse("{\"type\":\"array\",\"items\":{\"type\":\"integer\"}}");
        try (var storage = LocalBackend.open(directory.resolve("structured"));
                var runtime = runtime(storage, adapter, null)) {
            var session = runtime.createSession(key, "agent");
            var first = session.submit("one", "first");
            choices.put(first.turnId(), ANSWER_SCHEMA);
            runtime.tick(thread);
            assertNull(runtime.lastFailure(thread));
            assertEquals(TurnStatus.SUCCEEDED, first.status().status());
            var output = first.status().output();
            assertEquals(42, output.at("/structuredOutput/answer").intValue());
            assertEquals(DurableJson.hash(ANSWER_SCHEMA), output.path("schemaDigest").asText());
            assertEquals("{\"answer\":42}", output.at("/content/0/text").asText());
            assertFalse(output.has("metadata"));
            var second = session.submit("two", "next");
            choices.put(second.turnId(), array);
            runtime.tick(thread);
            assertNull(runtime.lastFailure(thread));
            assertEquals(
                    DurableJson.parse("[1,2]"), second.status().output().path("structuredOutput"));
            assertEquals(
                    DurableJson.hash(array),
                    second.status().output().path("schemaDigest").asText());
            var third = session.submit("three", "plain");
            runtime.tick(thread);
            assertNull(runtime.lastFailure(thread));
            DurableProtocol.validate("message", third.status().output());
            assertEquals("plain", third.status().output().at("/content/0/text").asText());
            assertEquals(List.of(ANSWER_SCHEMA, array, DurableJson.value(null)), model.schemas);
            for (var event : storage.events(key, null, 100).events()) {
                if ("message.completed".equals(event.type())) {
                    DurableProtocol.validate("message", event.data().required("message"));
                }
            }
        }
    }

    @Test
    void structuredOutputUsesSyntheticToolWhenModelNeedsIt() {
        var model = new StructuredModel(false);
        var adapter =
                AgentScopeAdapter.forReAct(
                                binding -> ReActAgent.builder().name("fixture").model(model),
                                List.of())
                        .withStructuredOutput((thread, turn) -> Optional.of(ANSWER_SCHEMA));
        var thread = new ThreadKey(key, "main");
        try (var storage = LocalBackend.open(directory.resolve("synthetic"));
                var runtime = runtime(storage, adapter, null)) {
            var turn = runtime.createSession(key, "agent").submit("one", "hello");
            runtime.tick(thread);
            assertNull(runtime.lastFailure(thread));
            assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
            assertEquals(42, turn.status().output().at("/structuredOutput/answer").intValue());
            assertEquals(1, model.schemas.size());
        }
    }

    @Test
    void structuredOutputRecoversFromNativeResultWithoutResolvingOrCallingAgain() throws Exception {
        var model = new StructuredModel(true);
        var adapter =
                AgentScopeAdapter.forReAct(
                                binding -> ReActAgent.builder().name("fixture").model(model),
                                List.of())
                        .withStructuredOutput((thread, turn) -> Optional.of(ANSWER_SCHEMA));
        var thread = new ThreadKey(key, "main");
        var expected = new AtomicReference<JsonNode>();
        try (var storage = LocalBackend.open(directory.resolve("structured-recovery"))) {
            var backend = spy(storage);
            doAnswer(
                            invocation -> {
                                Commit command = invocation.getArgument(1);
                                if (command.status() == TurnStatus.SUCCEEDED) {
                                    expected.set(command.output());
                                    throw new DurableException(
                                            DurableException.Code.UNAVAILABLE,
                                            "Lost host before turn commit");
                                }
                                return invocation.callRealMethod();
                            })
                    .when(backend)
                    .commit(any(), any());
            String turn;
            try (var runtime = runtime(backend, adapter, null)) {
                turn = runtime.createSession(key, "agent").submit("one", "first").turnId();
                runtime.tick(thread);
                assertNotNull(expected.get());
                assertFalse(storage.turn(thread, turn).status().terminal());
            }
            var replacement =
                    AgentScopeAdapter.forReAct(
                                    binding -> {
                                        throw new AssertionError("Agent rebuilt");
                                    },
                                    List.of())
                            .withStructuredOutput(
                                    (id, t) -> {
                                        throw new AssertionError("Schema resolved twice");
                                    });
            Thread.sleep(5);
            try (var runtime = runtime(storage, replacement, null)) {
                runtime.tick(thread);
                assertNull(runtime.lastFailure(thread));
                var result = storage.turn(thread, turn);
                assertEquals(TurnStatus.SUCCEEDED, result.status());
                assertEquals(expected.get(), result.output());
                assertEquals(42, result.output().at("/structuredOutput/answer").intValue());
                assertEquals(List.of(ANSWER_SCHEMA), model.schemas);
            }
        }
    }

    @Test
    void structuredOutputFailsWhenResultBreaksSchema() {
        var model = new StructuredModel(true, "{\"wrong\":1}");
        var adapter =
                AgentScopeAdapter.forReAct(
                                binding ->
                                        ReActAgent.builder()
                                                .name("fixture")
                                                .model(model)
                                                .validateStructuredOutput(false),
                                List.of())
                        .withStructuredOutput((thread, turn) -> Optional.of(ANSWER_SCHEMA));
        var thread = new ThreadKey(key, "main");
        try (var storage = LocalBackend.open(directory.resolve("invalid-structured"));
                var runtime = runtime(storage, adapter, null)) {
            var turn = runtime.createSession(key, "agent").submit("one", "hello");
            runtime.tick(thread);
            var result = storage.turn(thread, turn.turnId());
            assertEquals(TurnStatus.FAILED, result.status());
            assertTrue(result.error().contains("Invalid structured output"), result.error());
            assertTrue(result.output().isNull());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "array"})
    void structuredOutputRejectsInvalidResolverSelection(String selection) {
        var model = new StructuredModel(true);
        var adapter =
                AgentScopeAdapter.forReAct(
                                binding -> ReActAgent.builder().name("fixture").model(model),
                                List.of())
                        .withStructuredOutput(
                                (thread, turn) ->
                                        "null".equals(selection)
                                                ? null
                                                : Optional.of(DurableJson.parse("[]")));
        var thread = new ThreadKey(key, "main");
        try (var storage = LocalBackend.open(directory.resolve("invalid-selection-" + selection));
                var runtime = runtime(storage, adapter, null)) {
            var turn = runtime.createSession(key, "agent").submit("one", "hello");
            runtime.tick(thread);
            var result = storage.turn(thread, turn.turnId());
            assertEquals(TurnStatus.FAILED, result.status());
            assertTrue(result.error().contains("Expected a JSON Schema object"), result.error());
            assertTrue(model.schemas.isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void structuredOutputRecoveryReusesJournaledSelection(boolean structured) throws Exception {
        var model = new StructuredModel(true);
        var resolverCalls = new AtomicInteger();
        var adapter =
                AgentScopeAdapter.forReAct(
                                binding -> ReActAgent.builder().name("fixture").model(model),
                                List.of())
                        .withStructuredOutput(
                                (thread, turn) -> {
                                    resolverCalls.incrementAndGet();
                                    return structured
                                            ? Optional.of(ANSWER_SCHEMA)
                                            : Optional.empty();
                                });
        var thread = new ThreadKey(key, "main");
        try (var storage =
                LocalBackend.open(directory.resolve("structured-selection-" + structured))) {
            var backend = spy(storage);
            var selected = new AtomicBoolean();
            var failed = new AtomicBoolean();
            doAnswer(
                            invocation -> {
                                Commit command = invocation.getArgument(1);
                                var journal = command.journal();
                                boolean schema =
                                        journal != null
                                                && journal.entries().stream()
                                                        .anyMatch(
                                                                entry ->
                                                                        "durable/output_schema"
                                                                                .equals(
                                                                                        entry.path(
                                                                                                        "type")
                                                                                                .asText()));
                                if (schema) {
                                    selected.set(true);
                                    return invocation.callRealMethod();
                                }
                                if (selected.get()) {
                                    failed.set(true);
                                    throw new DurableException(
                                            DurableException.Code.UNAVAILABLE,
                                            "Lost host after schema selection");
                                }
                                return invocation.callRealMethod();
                            })
                    .when(backend)
                    .commit(any(), any());
            String turn;
            try (var runtime = runtime(backend, adapter, null)) {
                turn = runtime.createSession(key, "agent").submit("one", "hello").turnId();
                runtime.tick(thread);
                var first = storage.turn(thread, turn);
                assertTrue(selected.get());
                assertTrue(failed.get());
                assertFalse(
                        first.status().terminal(),
                        first.status() + " error=" + first.error() + " failed=" + failed.get());
            }
            assertEquals(1, resolverCalls.get());
            var replacementCalls = new AtomicInteger();
            var replacement =
                    AgentScopeAdapter.forReAct(
                                    binding -> ReActAgent.builder().name("fixture").model(model),
                                    List.of())
                            .withStructuredOutput(
                                    (id, t) -> {
                                        replacementCalls.incrementAndGet();
                                        return Optional.of(ANSWER_SCHEMA);
                                    });
            Thread.sleep(5);
            try (var runtime = runtime(storage, replacement, null)) {
                runtime.tick(thread);
                assertNull(runtime.lastFailure(thread));
                var result = storage.turn(thread, turn);
                assertEquals(TurnStatus.SUCCEEDED, result.status(), result.error());
                assertEquals(0, replacementCalls.get());
                if (structured) {
                    assertEquals(42, result.output().at("/structuredOutput/answer").intValue());
                    assertEquals(
                            DurableJson.hash(ANSWER_SCHEMA),
                            result.output().path("schemaDigest").asText());
                } else {
                    assertFalse(result.output().has("structuredOutput"));
                    assertEquals("plain", result.output().at("/content/0/text").asText());
                }
                assertFalse(model.schemas.isEmpty());
                assertTrue(
                        model.schemas.stream()
                                .allMatch(
                                        schema ->
                                                structured
                                                        ? ANSWER_SCHEMA.equals(schema)
                                                        : schema.isNull()));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void completedModelSurvivesCrashBeforeFinalization(boolean checkpointAnswer) throws Exception {
        var model = new ScriptedModel(false);
        var backoff = new AtomicInteger(50);
        var configured =
                AgentScopeAdapter.forReAct(
                        binding ->
                                ReActAgent.builder()
                                        .name("durable-fixture")
                                        .model(model)
                                        .modelExecutionConfig(
                                                ExecutionConfig.builder()
                                                        .maxAttempts(2)
                                                        .initialBackoff(
                                                                Duration.ofMillis(backoff.get()))
                                                        .maxBackoff(Duration.ofMillis(200))
                                                        .build()),
                        Map.of());
        var crash = new AtomicBoolean();
        var armed = new AtomicBoolean();
        try (var storage = LocalBackend.open(directory.resolve("model-replay"))) {
            var backend = spy(storage);
            doAnswer(
                            invocation -> {
                                Commit command = invocation.getArgument(1);
                                if (command.journal() != null) {
                                    boolean ended =
                                            command.journal().entries().stream()
                                                    .map(
                                                            value ->
                                                                    DurableJson.convert(
                                                                            value,
                                                                            JournalEvent.class))
                                                    .anyMatch(
                                                            event ->
                                                                    checkpointAnswer
                                                                            ? "state/checkpoint"
                                                                                            .equals(
                                                                                                    event
                                                                                                            .type())
                                                                                    && "state_save"
                                                                                            .equals(
                                                                                                    event.data()
                                                                                                            .get(
                                                                                                                    "reason"))
                                                                            : "model/end"
                                                                                    .equals(
                                                                                            event
                                                                                                    .type()));
                                    if (armed.get()) {
                                        crash.set(true);
                                        throw new DurableException(
                                                DurableException.Code.UNAVAILABLE,
                                                "Simulated process loss after model outcome");
                                    }
                                    Object receipt = invocation.callRealMethod();
                                    if (ended) armed.set(true);
                                    return receipt;
                                }
                                return invocation.callRealMethod();
                            })
                    .when(backend)
                    .commit(any(), any());
            String turn;
            try (var runtime = runtime(backend, configured, null)) {
                runtime.createSession(key, "agent").mainThread().view().definition();
                turn = runtime.getSession(key).submit("one", "hello").turnId();
                runtime.tick(new ThreadKey(key, "main"));
                assertTrue(crash.get());
                assertFalse(backend.turn(new ThreadKey(key, "main"), turn).status().terminal());
            }
            backoff.set(100);
            Thread.sleep(5);
            try (var runtime = runtime(storage, configured, null)) {
                runtime.tick(new ThreadKey(key, "main"));
                assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
                assertEquals(
                        TurnStatus.SUCCEEDED,
                        storage.turn(new ThreadKey(key, "main"), turn).status());
                assertEquals(
                        1,
                        model.inputs.size(),
                        "Persisted model outcome must replay before another provider call");
                assertEquals(1, runtime.getSession(key).getTurn(turn).usage().total().calls());
                var publicMessages = storage.snapshot(key).projection().path("messages");
                assertEquals(2, publicMessages.size(), "One user input and one logical answer");
                var answer =
                        StreamSupport.stream(publicMessages.spliterator(), false)
                                .filter(
                                        m ->
                                                "assistant"
                                                        .equals(
                                                                m.path("message")
                                                                        .path("role")
                                                                        .asText()))
                                .findFirst()
                                .orElseThrow();
                assertEquals("done", answer.path("text").asText());
                assertEquals(1, answer.path("attempt").asLong());
                assertEquals(
                        checkpointAnswer ? 0 : 1,
                        answer.path("revision").asLong(),
                        "A completed answer keeps its revision while replay replaces a preview");
                var projection = new EventProjection(key);
                for (var event : storage.events(key, null, 1000).events()) projection.accept(event);
                assertEquals(
                        DurableJson.parse(storage.snapshot(key).projection().toString()),
                        DurableJson.parse(projection.value().toString()));
                var runs = storage.runs(new ThreadKey(key, "main"), turn, null, 10).items();
                assertEquals(2, runs.size());
                assertEquals(
                        1,
                        storage.modelCalls(
                                        new ThreadKey(key, "main"),
                                        turn,
                                        runs.get(0).runId(),
                                        null,
                                        null,
                                        10)
                                .items()
                                .size());
                assertTrue(
                        storage.modelCalls(
                                        new ThreadKey(key, "main"),
                                        turn,
                                        runs.get(1).runId(),
                                        null,
                                        null,
                                        10)
                                .items()
                                .isEmpty(),
                        "Replaying a committed result must not invent a new model call or usage");
                var first =
                        storage.steps(
                                        new ThreadKey(key, "main"),
                                        turn,
                                        runs.get(0).runId(),
                                        null,
                                        10)
                                .items();
                var second =
                        storage.steps(
                                        new ThreadKey(key, "main"),
                                        turn,
                                        runs.get(1).runId(),
                                        null,
                                        10)
                                .items();
                assertEquals(1, first.size());
                assertEquals(1, second.size());
                assertEquals(first.get(0).stepId(), second.get(0).resumedFromStepId());
                var checkpoints = storage.checkpoints(new ThreadKey(key, "main"), 0, 1000);
                var journal =
                        storage.checkpointJournal(
                                new ThreadKey(key, "main"),
                                Long.parseLong(checkpoints.get(checkpoints.size() - 1).position()),
                                0,
                                1000);
                assertEquals(
                        1,
                        journal.stream()
                                .filter(e -> "model/dispatch".equals(e.path("type").asText()))
                                .count());
            }
        }
    }

    @Test
    void realHarnessMemoryFinalizationReplaysRecordedSummaryAfterRestart() throws Exception {
        var calls = new AtomicInteger();
        var armed = new AtomicBoolean();
        var crashed = new AtomicBoolean();
        Model model =
                new Model() {
                    public String getModelName() {
                        return "native-memory";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        calls.incrementAndGet();
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text(
                                                                        tools == null
                                                                                        || tools
                                                                                                .isEmpty()
                                                                                ? "NO_REPLY"
                                                                                : "done")
                                                                .build()))
                                        .build());
                    }
                };
        var adapter =
                AgentScopeAdapter.forHarness(
                        binding -> {
                            assertEquals(
                                    Boolean.TRUE,
                                    binding.context().get("agentscope.memory.inlineFlush"));
                            return HarnessAgent.builder()
                                    .name("memory")
                                    .model(model)
                                    .workspace("/work")
                                    // Long-term memory is opt-in, and only an enabled pipeline
                                    // performs the inline flush this test records.
                                    .enableLongTermMemory()
                                    .abstractFilesystem(
                                            new RemoteFilesystem(
                                                    binding.workspace(), List.of("workspace")));
                        },
                        Map.of());
        try (var storage = LocalBackend.open(directory.resolve("native-memory"))) {
            var backend = spy(storage);
            doAnswer(
                            invocation -> {
                                Commit commit = invocation.getArgument(1);
                                if (armed.get()) {
                                    crashed.set(true);
                                    throw new DurableException(
                                            DurableException.Code.UNAVAILABLE,
                                            "simulated crash after summary outcome");
                                }
                                var result = invocation.callRealMethod();
                                if (commit.journal() != null
                                        && commit.journal().entries().stream()
                                                .anyMatch(
                                                        entry ->
                                                                "model/end"
                                                                                .equals(
                                                                                        entry.path(
                                                                                                        "type")
                                                                                                .asText())
                                                                        && "SUMMARY"
                                                                                .equals(
                                                                                        DurableJson
                                                                                                .parse(
                                                                                                        entry.path(
                                                                                                                        "payloadJson")
                                                                                                                .asText())
                                                                                                .path(
                                                                                                        "purpose")
                                                                                                .asText())))
                                    armed.set(true);
                                return result;
                            })
                    .when(backend)
                    .commit(any(), any());
            String turn;
            try (var first = runtime(backend, adapter, null)) {
                first.createSession(key, "agent").mainThread().view().definition();
                turn = first.getSession(key).submit("input", "hello").turnId();
                first.tick(new ThreadKey(key, "main"));
                assertTrue(
                        crashed.get(),
                        "Real memory summary must pass through the durable model journal");
                assertFalse(storage.turn(new ThreadKey(key, "main"), turn).status().terminal());
            }
            armed.set(false);
            Thread.sleep(5);
            try (var recovered = runtime(storage, adapter, null)) {
                recovered.tick(new ThreadKey(key, "main"));
                assertNull(recovered.lastFailure(new ThreadKey(key, "main")));
                assertEquals(
                        TurnStatus.SUCCEEDED,
                        storage.turn(new ThreadKey(key, "main"), turn).status());
                assertEquals(
                        2,
                        calls.get(),
                        "The recorded primary and memory model outcomes must not repeat");
                var usage = recovered.getSession(key).getTurn(turn).usage();
                assertEquals(2, usage.total().calls());
                assertEquals(
                        1,
                        usage.models().stream()
                                .filter(m -> "SUMMARY".equals(m.purpose()))
                                .mapToLong(m -> m.usage().calls())
                                .sum());
            }
        }
    }

    @Test
    void finalizationReplaysCompletedAuxiliaryModelAndAtomicWorkspaceIo() throws Exception {
        var primary = new ScriptedModel(false);
        var auxiliary = new ScriptedModel(false);
        var hooks = new AtomicInteger();
        var adapter =
                AgentScopeAdapter.forReAct(
                        binding -> {
                            MiddlewareBase hook =
                                    new MiddlewareBase() {
                                        public Set<ExtensionPoint> activePoints() {
                                            return Set.of(ExtensionPoint.ON_AGENT_FINISH);
                                        }

                                        public Mono<Void> onAgentFinish(
                                                Agent agent, RuntimeContext context, Msg result) {
                                            return RecordedModels.wrap(auxiliary, context, "memory")
                                                    .stream(
                                                            List.of(
                                                                    Msg.builder()
                                                                            .textContent(
                                                                                    "write memory")
                                                                            .build()),
                                                            List.of(),
                                                            null)
                                                    .then(
                                                            Mono.fromRunnable(
                                                                    () -> {
                                                                        var existing =
                                                                                binding.workspace()
                                                                                        .get(
                                                                                                List
                                                                                                        .of(
                                                                                                                "memory"),
                                                                                                "count");
                                                                        int count =
                                                                                existing == null
                                                                                        ? 0
                                                                                        : ((Number)
                                                                                                        existing.value()
                                                                                                                .get(
                                                                                                                        "count"))
                                                                                                .intValue();
                                                                        binding.workspace()
                                                                                .put(
                                                                                        List.of(
                                                                                                "memory"),
                                                                                        "count",
                                                                                        Map.of(
                                                                                                "count",
                                                                                                count
                                                                                                        + 1));
                                                                        var files =
                                                                                new RemoteFilesystem(
                                                                                        binding
                                                                                                .workspace(),
                                                                                        List.of(
                                                                                                "finalization-files"));
                                                                        assertNull(
                                                                                files.write(
                                                                                                context,
                                                                                                "/summary.txt",
                                                                                                "completed")
                                                                                        .error());
                                                                        if (hooks.getAndIncrement()
                                                                                == 0) {
                                                                            binding.context()
                                                                                    .get(
                                                                                            HarnessContext
                                                                                                    .class)
                                                                                    .stop();
                                                                            throw new DurableException(
                                                                                    DurableException
                                                                                            .Code
                                                                                            .FENCED,
                                                                                    "Crash inside"
                                                                                        + " finalization");
                                                                        }
                                                                    }));
                                        }
                                    };
                            return ReActAgent.builder()
                                    .name("finalize")
                                    .model(primary)
                                    .middleware(hook);
                        },
                        Map.of());
        try (var backend = LocalBackend.open(directory.resolve("finalize"))) {
            String turn;
            try (var runtime = runtime(backend, adapter, null)) {
                runtime.createSession(key, "agent").mainThread().view().definition();
                turn = runtime.getSession(key).submit("first", "hello").turnId();
                runtime.tick(new ThreadKey(key, "main"));
                assertFalse(backend.turn(new ThreadKey(key, "main"), turn).status().terminal());
            }
            Thread.sleep(5);
            try (var runtime = runtime(backend, adapter, null)) {
                runtime.tick(new ThreadKey(key, "main"));
                assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
                assertEquals(
                        TurnStatus.SUCCEEDED,
                        backend.turn(new ThreadKey(key, "main"), turn).status());
                assertEquals(1, primary.inputs.size());
                assertEquals(1, auxiliary.inputs.size());
                assertEquals(2, hooks.get());
                var runs = backend.runs(new ThreadKey(key, "main"), turn, null, 10).items();
                assertEquals(2, runs.size());
                var firstSteps =
                        backend.steps(
                                        new ThreadKey(key, "main"),
                                        turn,
                                        runs.get(0).runId(),
                                        null,
                                        10)
                                .items();
                var resumedSteps =
                        backend.steps(
                                        new ThreadKey(key, "main"),
                                        turn,
                                        runs.get(1).runId(),
                                        null,
                                        10)
                                .items();
                assertEquals(1, firstSteps.size());
                assertEquals(1, resumedSteps.size());
                assertEquals(StepPhase.FINALIZATION, firstSteps.get(0).phase());
                assertEquals(StepPhase.FINALIZATION, resumedSteps.get(0).phase());
                assertEquals(firstSteps.get(0).stepId(), resumedSteps.get(0).resumedFromStepId());
                assertNotEquals(firstSteps.get(0).stepId(), resumedSteps.get(0).stepId());
                var checkpoints = backend.checkpoints(new ThreadKey(key, "main"), 0, 1000);
                var resources =
                        backend.checkpointResources(
                                new ThreadKey(key, "main"),
                                Long.parseLong(checkpoints.get(checkpoints.size() - 1).position()));
                assertEquals(
                        1,
                        resources.stream()
                                .filter(value -> value.key().equals("count"))
                                .findFirst()
                                .orElseThrow()
                                .value()
                                .path("count")
                                .asInt());
            }
        }
    }

    @Test
    void nativeHarnessWorkspaceForkCopiesPrivateFilesWithoutSharingSubsequentWrites() {
        var copied = new AtomicBoolean();
        var adapter =
                AgentScopeAdapter.forHarness(
                        binding -> {
                            var files =
                                    new RemoteFilesystem(binding.workspace(), List.of("workspace"));
                            var context = binding.context();
                            if (new ThreadKey(key, "main").equals(binding.definition().key())) {
                                assertNull(
                                        files.write(context, "/work/note.txt", "blue notebook")
                                                .error());
                            } else {
                                assertEquals(
                                        "blue notebook",
                                        files.read(context, "/work/note.txt", 0, 100)
                                                .fileData()
                                                .content());
                                copied.set(true);
                                assertNull(
                                        files.write(context, "/work/child.txt", "fork only")
                                                .error());
                            }
                            return HarnessAgent.builder()
                                    .name("files")
                                    .model(new ScriptedModel(false))
                                    .workspace("/work")
                                    .abstractFilesystem(files);
                        },
                        Map.of());
        try (var backend = LocalBackend.open(directory.resolve("workspace-fork"));
                var runtime = runtime(backend, adapter, null)) {
            runtime.createSession(key, "agent").mainThread().view().definition();
            var first = runtime.getSession(key).submit("first", "hello");
            runtime.tick(new ThreadKey(key, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertEquals(
                    TurnStatus.SUCCEEDED,
                    backend.turn(new ThreadKey(key, "main"), first.turnId()).status());
            var checkpoints = backend.checkpoints(new ThreadKey(key, "main"), 0, 1000);
            long position = Long.parseLong(checkpoints.get(checkpoints.size() - 1).position());
            var child = new ThreadKey(key, "workspace-fork");
            var target =
                    new ThreadSpec(
                            child,
                            new ThreadBinding(
                                    "agent", "v1", AgentScopeCheckpointCodec.STATE_VERSION));
            var forked = runtime.getSession(key).mainThread().fork(position, child, "fork");
            assertEquals(target, forked.view().definition());
            var next = forked.submit("next", "hello");
            runtime.tick(child);
            assertNull(runtime.lastFailure(child));
            assertEquals(TurnStatus.SUCCEEDED, backend.turn(child, next.turnId()).status());
            assertTrue(copied.get());
            assertTrue(
                    backend.checkpointResources(new ThreadKey(key, "main"), position).stream()
                            .noneMatch(value -> value.key().contains("child.txt")));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void settledCheckpointForkPreservesHistoryAndRewritesNativeIdentity(boolean newSession) {
        var model = new ScriptedModel(false);
        try (var backend = LocalBackend.open(directory.resolve("fork"));
                var runtime =
                        runtime(backend, adapter(model, PermissionMode.BYPASS, Map.of()), null)) {
            runtime.createSession(key, "agent").mainThread().view().definition();
            var first = runtime.getSession(key).submit("first", "remember the blue notebook");
            runtime.tick(new ThreadKey(key, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertEquals(
                    TurnStatus.SUCCEEDED,
                    backend.turn(new ThreadKey(key, "main"), first.turnId()).status());
            var checkpoints = backend.checkpoints(new ThreadKey(key, "main"), 0, 1000);
            long position = Long.parseLong(checkpoints.get(checkpoints.size() - 1).position());
            var child = new SessionKey(key.namespace(), "fork");
            if (!newSession) runtime.createSession(child, "agent");
            var definition =
                    new ThreadSpec(
                            new ThreadKey(child, "main"),
                            new ThreadBinding(
                                    "agent", "v1", AgentScopeCheckpointCodec.STATE_VERSION));
            var source = runtime.getSession(key).mainThread();
            var candidate = source.checkpointHistory(position - 1, 1).get(0);
            assertEquals(CheckpointEligibility.CANDIDATE, candidate.eligibility());
            assertEquals(checkpoints.get(checkpoints.size() - 1), candidate.metadata());
            var forked =
                    newSession
                            ? source.forkSession(position, child, "fork-command").mainThread()
                            : source.fork(position, new ThreadKey(child, "main"), "fork-command");
            assertEquals(definition, forked.view().definition());
            assertEquals(
                    forked.key(),
                    (newSession
                                    ? source.forkSession(position, child, "fork-command")
                                            .mainThread()
                                    : source.fork(
                                            position, new ThreadKey(child, "main"), "fork-command"))
                            .key());
            var second =
                    runtime.getSession(child).submit("second", "what did I ask you to remember?");
            runtime.tick(new ThreadKey(child, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(child, "main")));
            assertEquals(
                    TurnStatus.SUCCEEDED,
                    backend.turn(new ThreadKey(child, "main"), second.turnId()).status());
            assertTrue(
                    model.inputs.get(1).stream()
                            .anyMatch(
                                    message -> message.getTextContent().contains("blue notebook")));
            if (newSession) {
                var beforeRetry = backend.snapshot(child);
                assertEquals(child, source.forkSession(position, child, "fork-command").key());
                assertEquals(beforeRetry, backend.snapshot(child));
                assertEquals(
                        DurableException.Code.CONFLICT,
                        assertThrows(
                                        DurableException.class,
                                        () -> source.forkSession(position, child, "other-fork"))
                                .code());
                var alreadyCreated = new SessionKey(key.namespace(), "existing");
                runtime.createSession(alreadyCreated, "agent");
                assertEquals(
                        DurableException.Code.CONFLICT,
                        assertThrows(
                                        DurableException.class,
                                        () ->
                                                source.forkSession(
                                                        position, alreadyCreated, "fork-command"))
                                .code());
            }
            assertEquals(
                    Long.toString(position),
                    backend.checkpoints(new ThreadKey(key, "main"), 0, 1000)
                            .get(checkpoints.size() - 1)
                            .position());
            assertThrows(
                    DurableException.class,
                    () ->
                            new AgentScopeCheckpoints(backend)
                                    .restore(
                                            new ThreadKey(key, "main"),
                                            position,
                                            new ThreadSpec(
                                                    new ThreadKey(
                                                            new SessionKey("other", "fork"),
                                                            "main"),
                                                    new ThreadBinding(
                                                            "agent",
                                                            "v1",
                                                            AgentScopeCheckpointCodec
                                                                    .STATE_VERSION)),
                                            0,
                                            "cross-scope"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"model", "commit"})
    void pausePreservesFinalReplyAcrossHostRestartAndCheckpointControlRace(String boundary) {
        var calls = new AtomicInteger();
        var finishes = new AtomicInteger();
        var requested = new AtomicBoolean();
        var target = new AtomicReference<DurableTurn>();
        Model model =
                new Model() {
                    public String getModelName() {
                        return "pause-fixture";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        calls.incrementAndGet();
                        if (boundary.equals("model") && requested.compareAndSet(false, true)) {
                            target.get().pause("pause");
                            assertEquals(TurnStatus.PAUSING, target.get().status().status());
                        }
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("original reply")
                                                                .build()))
                                        .build());
                    }
                };
        var adapter =
                AgentScopeAdapter.forReAct(
                        binding ->
                                ReActAgent.builder()
                                        .name("paused")
                                        .model(model)
                                        .middleware(
                                                new MiddlewareBase() {
                                                    public Mono<Void> onAgentFinish(
                                                            Agent agent,
                                                            RuntimeContext context,
                                                            Msg reply) {
                                                        assertEquals(
                                                                "original reply",
                                                                reply.getTextContent());
                                                        finishes.incrementAndGet();
                                                        return Mono.empty();
                                                    }
                                                }),
                        Map.of());
        try (var backend = spy(LocalBackend.open(directory.resolve("pause-" + boundary)))) {
            doAnswer(
                            invocation -> {
                                Commit command = invocation.getArgument(1);
                                if (boundary.equals("commit")
                                        && command.journal() != null
                                        && command.journal().entries().stream()
                                                .anyMatch(
                                                        entry ->
                                                                DurableEventSchemas.START.equals(
                                                                        entry.path("type")
                                                                                .asText()))
                                        && requested.compareAndSet(false, true)) {
                                    target.get().pause("pause");
                                    assertEquals(
                                            TurnStatus.PAUSING, target.get().status().status());
                                }
                                return invocation.callRealMethod();
                            })
                    .when(backend)
                    .commit(any(), any());
            String turnId;
            try (var first = runtime(backend, adapter, null)) {
                var turn = first.createSession(key, "agent").submit("task", "hello");
                target.set(turn);
                turnId = turn.turnId();
                first.tick(new ThreadKey(key, "main"));
                assertTrue(requested.get());
                assertNull(first.lastFailure(new ThreadKey(key, "main")));
                assertEquals(TurnStatus.PAUSED, turn.status().status());
                assertEquals(1, calls.get());
                assertEquals(0, finishes.get());
                var run = turn.listRuns(null, 10).items().get(0);
                assertEquals(RunStatus.STOPPED, run.status());
                assertEquals("HOST_PAUSED", run.reason());
                first.tick(new ThreadKey(key, "main"));
                assertEquals(1, calls.get());
            }
            try (var replacement = runtime(backend, adapter, null)) {
                var turn = replacement.getSession(key).getTurn(turnId);
                turn.resume("resume", turn.status().revision());
                replacement.tick(new ThreadKey(key, "main"));
                assertNull(replacement.lastFailure(new ThreadKey(key, "main")));
                assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
                assertEquals(1, calls.get(), "Finalization recovery must reuse the saved reply");
                assertEquals(1, finishes.get());
                var runs = turn.listRuns(null, 10).items();
                assertEquals(
                        List.of(RunStatus.STOPPED, RunStatus.COMPLETED),
                        runs.stream().map(RunView::status).toList());
                var before = turn.listSteps(runs.get(0).runId(), null, 10).items();
                var after = turn.listSteps(runs.get(1).runId(), null, 10).items();
                assertEquals(
                        before.get(before.size() - 1).stepId(), after.get(0).resumedFromStepId());
                assertNotEquals(before.get(0).stepId(), after.get(0).stepId());
                var projection = new EventProjection(key);
                backend.events(key, null, 200).events().forEach(projection::accept);
                assertEquals(
                        DurableJson.hash(backend.snapshot(key).projection()),
                        DurableJson.hash(projection.value()));
                assertEquals(2, projection.value().path("messages").size());
            }
        }
    }

    @Test
    void pausedHandsResultIsAppliedByANewRunWithoutStartingTheToolAgain() throws Exception {
        var model = new ScriptedModel(true);
        var starts = new AtomicInteger();
        var started = new CountDownLatch(1);
        var request = new AtomicReference<ExecutionRequest>();
        var adapter = adapter(model, PermissionMode.BYPASS, Map.of("job", "jobs"));
        Executor executor =
                new Executor() {
                    public Capabilities capabilities() {
                        return new Capabilities(true, true, true);
                    }

                    public ExecutionResult startExecution(ExecutionRequest value) {
                        starts.incrementAndGet();
                        request.set(value);
                        started.countDown();
                        return query(value, value.executionId());
                    }

                    public ExecutionResult query(ExecutionRequest value, String handle) {
                        return new ExecutionResult(
                                ExecutionState.RUNNING, value.executionId(), null, null);
                    }

                    public ExecutionResult cancel(ExecutionRequest value, String handle) {
                        throw new AssertionError(
                                "Pause must not cancel an admitted Hands operation");
                    }
                };
        try (var backend = LocalBackend.open(directory.resolve("pause-hands"))) {
            String turnId;
            try (var first = runtime(backend, adapter, executor)) {
                var turn = first.createSession(key, "agent").submit("task", "job");
                turnId = turn.turnId();
                first.start();
                assertTrue(started.await(30, TimeUnit.SECONDS));
                turn.pause("pause");
                long deadline =
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(TURN_DEADLINE.toSeconds());
                while (turn.status().status() != TurnStatus.PAUSED && System.nanoTime() < deadline)
                    Thread.sleep(5);
                assertEquals(TurnStatus.PAUSED, turn.status().status());
                backend.acceptResult(
                        new ThreadKey(key, "main"),
                        request.get().executionId(),
                        new ExecutionResult(
                                ExecutionState.SUCCEEDED,
                                request.get().executionId(),
                                DurableJson.value("original Hands result"),
                                null));
                assertEquals(TurnStatus.PAUSED, turn.status().status());
                assertEquals(1, model.inputs.size());
                assertFalse(
                        backend.execution(new ThreadKey(key, "main"), request.get().executionId())
                                .applied());
            }
            try (var replacement = runtime(backend, adapter, executor)) {
                var turn = replacement.getSession(key).getTurn(turnId);
                replacement.start();
                turn.resume("resume", turn.status().revision());
                assertEquals(
                        TurnStatus.SUCCEEDED,
                        turn.await(TURN_DEADLINE)
                                .toCompletableFuture()
                                .get(TURN_DEADLINE.plusSeconds(5).toMillis(), TimeUnit.MILLISECONDS)
                                .status());
                assertEquals(1, starts.get());
                assertEquals(2, model.inputs.size());
                assertEquals(
                        1,
                        model.inputs.get(1).stream()
                                .flatMap(
                                        message ->
                                                message
                                                        .getContentBlocks(ToolResultBlock.class)
                                                        .stream())
                                .filter(result -> "call-1".equals(result.getId()))
                                .count());
                assertTrue(
                        backend.execution(new ThreadKey(key, "main"), request.get().executionId())
                                .applied());
                assertEquals(2, turn.listRuns(null, 10).items().size());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 429, 503})
    void nativeModelFailureUsesProviderStatusForDurableRecovery(int status) {
        var model =
                new Model() {
                    public String getModelName() {
                        return "provider-status-fixture";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.error(
                                new HttpTransportException("provider failure", status, ""));
                    }
                };
        var adapter =
                AgentScopeAdapter.forReAct(
                        binding -> ReActAgent.builder().name("failure").model(model), Map.of());
        try (var backend = LocalBackend.open(directory.resolve("provider-" + status));
                var runtime = runtime(backend, adapter, null)) {
            var turn = runtime.createSession(key, "agent").submit("request", "input");
            runtime.tick(new ThreadKey(key, "main"));
            var state = turn.status();
            assertEquals(status == 400 ? TurnStatus.FAILED : TurnStatus.WAITING, state.status());
            assertEquals(1, state.recovery().failures());
            assertEquals(status != 400, state.recovery().retryAllowed());
            var runs = turn.listRuns(null, 10).items();
            assertEquals(1, runs.size());
            assertEquals(RunStatus.FAILED, runs.get(0).status());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedNativeInvocationRecoversAutomaticallyWithANewHostWithoutAUserSignal(
            boolean wrappedStorageFailure) throws Exception {
        var failing = new AtomicBoolean(true);
        var successful = new ScriptedModel(false);
        Model model =
                new Model() {
                    public String getModelName() {
                        return "retryable-fixture";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return failing.get()
                                ? Flux.concat(
                                        Flux.just(
                                                ChatResponse.builder()
                                                        .content(
                                                                List.of(
                                                                        TextBlock.builder()
                                                                                .text(
                                                                                        "discard"
                                                                                            + " partial")
                                                                                .build()))
                                                        .build()),
                                        Flux.error(
                                                wrappedStorageFailure
                                                        ? new RuntimeException(
                                                                "Async resource cleanup failed",
                                                                new IllegalStateException(
                                                                        "Session persistence"
                                                                                + " failed",
                                                                        new DurableException(
                                                                                DurableException
                                                                                        .Code
                                                                                        .UNAVAILABLE,
                                                                                "storage"
                                                                                    + " temporarily"
                                                                                    + " unavailable")))
                                                        : new HttpTransportException(
                                                                "temporary model failure",
                                                                503,
                                                                "")))
                                : successful.stream(messages, tools, options);
                    }
                };
        var adapter =
                AgentScopeAdapter.forReAct(
                        binding -> ReActAgent.builder().name("retryable").model(model), Map.of());
        try (var backend = LocalBackend.open(directory.resolve("native-retry"))) {
            String turnId;
            try (var first = runtime(backend, adapter, null)) {
                var turn = first.createSession(key, "agent").submit("first", "original");
                turnId = turn.turnId();
                first.tick(new ThreadKey(key, "main"));
                var waiting = turn.status();
                assertEquals(TurnStatus.WAITING, waiting.status());
                assertNull(waiting.waiting());
                assertEquals(1, waiting.recovery().failures());
                assertTrue(waiting.recovery().retryAllowed());
            }
            failing.set(false);
            try (var replacement = runtime(backend, adapter, null)) {
                replacement.start();
                replacement
                        .getSession(key)
                        .getTurn(turnId)
                        .await(TURN_DEADLINE)
                        .toCompletableFuture()
                        .get(TURN_DEADLINE.plusSeconds(5).toMillis(), TimeUnit.MILLISECONDS);
                assertNull(replacement.lastFailure(new ThreadKey(key, "main")));
                assertEquals(
                        TurnStatus.SUCCEEDED,
                        backend.turn(new ThreadKey(key, "main"), turnId).status());
                var messages = backend.snapshot(key).projection().path("messages");
                assertEquals(2, messages.size());
                var answer =
                        StreamSupport.stream(messages.spliterator(), false)
                                .filter(
                                        m ->
                                                "assistant"
                                                        .equals(
                                                                m.path("message")
                                                                        .path("role")
                                                                        .asText()))
                                .findFirst()
                                .orElseThrow();
                assertEquals("done", answer.path("text").asText());
                assertTrue(answer.path("attempt").asLong() >= 2);
            }
            var runs = backend.runs(new ThreadKey(key, "main"), turnId, null, 10).items();
            assertEquals(
                    List.of(RunStatus.FAILED, RunStatus.COMPLETED),
                    runs.stream().map(RunView::status).toList());
            assertEquals(1, successful.inputs.size());
            assertEquals(
                    1,
                    successful.inputs.get(0).stream()
                            .filter(message -> "original".equals(message.getTextContent()))
                            .count());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"model", "finalization", "commit"})
    void steeringAtCompletionContinuesSameTurnWithNewRunAfterHostRebuild(String phase) {
        var model = new ScriptedModel(false);
        var injected = new AtomicBoolean();
        try (var storage = LocalBackend.open(directory.resolve("late-steer"))) {
            var backend = spy(storage);
            doAnswer(
                            invocation -> {
                                Commit commit = invocation.getArgument(1);
                                if (phase.equals("commit")
                                        && commit.status() == TurnStatus.SUCCEEDED
                                        && injected.compareAndSet(false, true)) {
                                    Lease lease = invocation.getArgument(0);
                                    backend.signal(
                                            new ThreadKey(key, "main"),
                                            lease.turnId(),
                                            new Signal(
                                                    "late-input",
                                                    "input:steer",
                                                    DurableJson.value("check the blue notebook")));
                                }
                                return invocation.callRealMethod();
                            })
                    .when(backend)
                    .commit(any(), any());
            var adapter =
                    AgentScopeAdapter.forReAct(
                            binding ->
                                    ReActAgent.builder()
                                            .name("late-input")
                                            .model(
                                                    new Model() {
                                                        public String getModelName() {
                                                            return model.getModelName();
                                                        }

                                                        public Flux<ChatResponse> stream(
                                                                List<Msg> messages,
                                                                List<ToolSchema> tools,
                                                                GenerateOptions options) {
                                                            if (phase.equals("model")
                                                                    && injected.compareAndSet(
                                                                            false, true))
                                                                backend.signal(
                                                                        new ThreadKey(key, "main"),
                                                                        binding.context()
                                                                                .getTurnId(),
                                                                        new Signal(
                                                                                "late-input",
                                                                                "input:steer",
                                                                                DurableJson.value(
                                                                                        "check the"
                                                                                            + " blue"
                                                                                            + " notebook")));
                                                            return model.stream(
                                                                    messages, tools, options);
                                                        }
                                                    })
                                            .middleware(
                                                    new MiddlewareBase() {
                                                        public Mono<Void> onAgentFinish(
                                                                Agent agent,
                                                                RuntimeContext context,
                                                                Msg result) {
                                                            if (phase.equals("finalization")
                                                                    && injected.compareAndSet(
                                                                            false, true))
                                                                backend.signal(
                                                                        new ThreadKey(key, "main"),
                                                                        context.getTurnId(),
                                                                        new Signal(
                                                                                "late-input",
                                                                                "input:steer",
                                                                                DurableJson.value(
                                                                                        "check the"
                                                                                            + " blue"
                                                                                            + " notebook")));
                                                            return Mono.empty();
                                                        }
                                                    }),
                            Map.of());
            String turnId;
            try (var first = runtime(backend, adapter, null)) {
                var turn = first.createSession(key, "agent").submit("first", "original");
                turnId = turn.turnId();
                first.tick(new ThreadKey(key, "main"));
                assertNull(first.lastFailure(new ThreadKey(key, "main")));
                assertFalse(turn.status().status().terminal());
                assertEquals(1, model.inputs.size());
            }
            try (var replacement = runtime(backend, adapter, null)) {
                // A released lease defers readiness by the poll interval. Let the replacement
                // scheduler discover it rather than assuming an immediate manual tick can claim it.
                replacement.start();
                replacement
                        .getSession(key)
                        .getTurn(turnId)
                        .await(TURN_DEADLINE)
                        .toCompletableFuture()
                        .join();
                assertNull(replacement.lastFailure(new ThreadKey(key, "main")));
                assertEquals(
                        TurnStatus.SUCCEEDED,
                        backend.turn(new ThreadKey(key, "main"), turnId).status());
            }
            assertEquals(2, model.inputs.size());
            assertEquals(
                    1,
                    model.inputs.get(1).stream()
                            .filter(message -> "original".equals(message.getTextContent()))
                            .count());
            assertEquals(
                    1,
                    model.inputs.get(1).stream()
                            .filter(
                                    message ->
                                            "check the blue notebook"
                                                    .equals(message.getTextContent()))
                            .count());
            var runs = backend.runs(new ThreadKey(key, "main"), turnId, null, 10).items();
            assertEquals(2, runs.size());
            assertNotEquals(runs.get(0).runId(), runs.get(1).runId());
            assertTrue(runs.stream().allMatch(run -> run.status() == RunStatus.COMPLETED));
        }
    }

    @Test
    void convertedQueuedInputKeepsItsProjectedIdentityInTheModelContext() {
        var model = new ScriptedModel(false);
        try (var backend = LocalBackend.open(directory.resolve("converted-steer"));
                var runtime =
                        runtime(backend, adapter(model, PermissionMode.BYPASS, Map.of()), null)) {
            var thread = runtime.createSession(key, "agent").mainThread();
            var active = thread.submit("initial", "first message");
            var lease = backend.claim(thread.key(), "owner", Duration.ofSeconds(5)).orElseThrow();
            var queued = thread.submit("queued", "source message");
            String messageId = queued.status().inputMessageId();
            thread.convertQueuedToSteer("steer", queued.turnId(), active.turnId(), 0);
            backend.release(lease, Duration.ZERO);

            runtime.tick(thread.key());

            assertNull(runtime.lastFailure(thread.key()));
            assertEquals(TurnStatus.SUCCEEDED, active.status().status());
            assertEquals(
                    List.of(messageId),
                    model.inputs.get(0).stream()
                            .filter(message -> "source message".equals(message.getTextContent()))
                            .map(Msg::getId)
                            .toList());
            assertTrue(queued.listRuns(null, 10).items().isEmpty());
        }
    }

    @Test
    void steeringIsAppliedWithNativeCheckpointAndWithdrawnInputStaysAbsent() {
        var model = new ScriptedModel(false);
        try (var backend = LocalBackend.open(directory.resolve("steer"));
                var runtime =
                        runtime(backend, adapter(model, PermissionMode.BYPASS, Map.of()), null)) {
            runtime.createSession(key, "agent").mainThread().view().definition();
            var turn = runtime.getSession(key).submit("first", "initial");
            backend.signal(
                    new ThreadKey(key, "main"),
                    turn.turnId(),
                    new Signal("keep", "input:steer", DurableJson.value("use the blue notebook")));
            backend.signal(
                    new ThreadKey(key, "main"),
                    turn.turnId(),
                    new Signal("drop", "input:inject", DurableJson.value("discard this")));
            backend.withdraw(new ThreadKey(key, "main"), turn.turnId(), "drop", "withdraw-command");
            runtime.tick(new ThreadKey(key, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertEquals(
                    TurnStatus.SUCCEEDED,
                    backend.turn(new ThreadKey(key, "main"), turn.turnId()).status());
            assertTrue(
                    model.inputs.get(0).stream()
                            .anyMatch(
                                    message -> message.getTextContent().contains("blue notebook")));
            assertFalse(
                    model.inputs.get(0).stream()
                            .anyMatch(
                                    message -> message.getTextContent().contains("discard this")));
            assertEquals(
                    1,
                    backend.events(key, null, 1000).events().stream()
                            .filter(event -> event.type().equals("signal.applied"))
                            .count());
            assertThrows(
                    DurableException.class,
                    () ->
                            backend.withdraw(
                                    new ThreadKey(key, "main"), turn.turnId(), "keep", "too-late"));
        }
    }

    @Test
    void structuredMcpAndNativeResultsRetainContentAndNeverKeepSuspendedState() {
        var call = ToolUseBlock.builder().id("call").name("remote").input(Map.of()).build();
        var value =
                DurableJson.parse(
                        """
                        {"format":"mcp.result.v1","result":{"content":[{"type":"text","text":"hello"},{"type":"image","data":"YWJj","mimeType":"image/png"}],"isError":false,"structuredContent":{"answer":42}}}
                        """);
        var result =
                AgentScopeToolResults.convert(
                        call, new ExecutionResult(ExecutionState.SUCCEEDED, "id", value, null));
        assertEquals("call", result.getId());
        assertTrue(result.getOutput().stream().anyMatch(block -> block instanceof ImageBlock));
        assertEquals(
                42,
                DurableJson.value(result.getMetadata())
                        .path("mcp")
                        .path("structuredContent")
                        .path("answer")
                        .asInt());
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUNNING", "SUCCESS", "ERROR", "DENIED"})
    void settledNativeResultRetainsExplicitOutcomeAndCompletesDefaultChunks(String state) {
        var nativeState = ToolResultState.valueOf(state);
        var nativeResult = ToolResultBlock.text("result").withState(nativeState);
        var envelope =
                DurableJson.value(
                        Map.of(
                                "format",
                                "agentscope.tool-result.v1",
                                "result",
                                JsonUtils.getJsonCodec().convertValue(nativeResult, Map.class)));
        var block =
                AgentScopeToolResults.convert(
                        ToolUseBlock.builder().id("call").name("job").build(),
                        new ExecutionResult(ExecutionState.SUCCEEDED, "execution", envelope, null));
        assertEquals(
                nativeState == ToolResultState.RUNNING ? ToolResultState.SUCCESS : nativeState,
                block.getState());
        assertEquals("result", ((TextBlock) block.getOutput().get(0)).getText());
    }

    @Test
    void batchResultsPreserveMcpMediaAndPerCallMetadata() {
        var mcp =
                DurableJson.parse(
                        "{\"format\":\"mcp.result.v1\",\"result\":{\"content\":[{\"type\":\"image\",\"data\":\"YWJj\",\"mimeType\":\"image/png\"}],\"structuredContent\":{\"answer\":42}}}");
        var batch =
                DurableJson.value(
                        Map.of(
                                "format",
                                "durable.batch.v1",
                                "results",
                                List.of(
                                        Map.of(
                                                "callId",
                                                "media",
                                                "result",
                                                new ExecutionResult(
                                                        ExecutionState.SUCCEEDED,
                                                        "child",
                                                        mcp,
                                                        null)))));
        var block =
                AgentScopeToolResults.convert(
                        ToolUseBlock.builder().id("batch").name("batch").input(Map.of()).build(),
                        new ExecutionResult(ExecutionState.SUCCEEDED, "batch", batch, null));
        assertEquals(ToolResultState.SUCCESS, block.getState());
        assertTrue(block.getOutput().stream().anyMatch(value -> value instanceof ImageBlock));
        assertEquals(
                42,
                DurableJson.value(block.getMetadata())
                        .path("batch")
                        .get(0)
                        .path("metadata")
                        .path("mcp")
                        .path("structuredContent")
                        .path("answer")
                        .asInt());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void thinkingDeltaIsLiveAndThinkingIsSavedOnlyWhenRequested(boolean save) throws Exception {
        var release = Sinks.<Void>empty();
        Model model =
                new Model() {
                    public String getModelName() {
                        return "streaming";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                        ChatResponse.builder()
                                                .id("streaming-reply")
                                                .content(
                                                        List.of(
                                                                ThinkingBlock.builder()
                                                                        .thinking(
                                                                                "visible thinking")
                                                                        .build(),
                                                                TextBlock.builder()
                                                                        .text("visible prefix")
                                                                        .build()))
                                                .build())
                                .concatWith(release.asMono().thenMany(Flux.empty()));
                    }
                };
        var adapter =
                AgentScopeAdapter.forReAct(
                                binding -> ReActAgent.builder().name("streaming").model(model),
                                Map.of())
                        .withThinking(new AgentScopeAdapter.ThinkingPolicy(true, save));
        var liveEvents = LiveEvents.local();
        var received = new CopyOnWriteArrayList<SessionStreamEvent>();
        try (var backend = LocalBackend.open(directory.resolve("streaming"));
                var runtime = runtime(backend, adapter, null, liveEvents)) {
            var turn = runtime.createSession(key, "agent").submit("stream", "hello");
            try (var observation =
                    turn.subscribeEvents(
                            EventStreamOptions.builder()
                                    .deltas(EventDeltaType.MESSAGE, EventDeltaType.THINKING)
                                    .build(),
                            received::add)) {
                runtime.start();
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (received.stream()
                                        .filter(SessionStreamEvent.EventDelta.class::isInstance)
                                        .count()
                                < 2
                        && System.nanoTime() < until) Thread.sleep(10);
                var delta =
                        received.stream()
                                .filter(SessionStreamEvent.EventDelta.class::isInstance)
                                .map(SessionStreamEvent.EventDelta.class::cast)
                                .filter(event -> event.deltaType() == EventDeltaType.MESSAGE)
                                .findFirst()
                                .orElseThrow();
                assertTrue(
                        received.stream()
                                .filter(SessionStreamEvent.EventDelta.class::isInstance)
                                .map(SessionStreamEvent.EventDelta.class::cast)
                                .anyMatch(
                                        event ->
                                                event.deltaType() == EventDeltaType.THINKING
                                                        && event.data()
                                                                .path("text")
                                                                .asText()
                                                                .equals("visible thinking")));
                assertTrue(
                        received.stream()
                                .anyMatch(SessionStreamEvent.PreviewStarted.class::isInstance));
                assertEquals(TurnStatus.RUNNING, turn.status().status());
                assertEquals("visible prefix", delta.data().path("text").asText());
                assertTrue(
                        backend.events(key, null, 100).events().stream()
                                .noneMatch(
                                        e ->
                                                e.type().equals("message.delta")
                                                        || e.type().equals("thinking.delta")));
                assertTrue(
                        backend.snapshot(key)
                                .projection()
                                .path("messages")
                                .path(delta.data().path("messageId").asText())
                                .isMissingNode());
                release.tryEmitEmpty();
                turn.await(Duration.ofSeconds(5)).toCompletableFuture().get(5, TimeUnit.SECONDS);
                var message =
                        backend.snapshot(key)
                                .projection()
                                .path("messages")
                                .path(delta.data().path("messageId").asText())
                                .path("message");
                assertEquals(save, message.has("thinking"));
                if (save)
                    assertEquals("visible thinking", message.path("thinking").get(0).asText());
            } finally {
                release.tryEmitEmpty();
            }
        }
    }

    @Test
    void streamingPreviewsNeitherReadNorCommitTheSession() throws Exception {
        var source = Sinks.many().unicast().<ChatResponse>onBackpressureBuffer();
        var subscribed = new CountDownLatch(1);
        var model =
                new Model() {
                    public String getModelName() {
                        return "preview-only";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return source.asFlux().doOnSubscribe(ignored -> subscribed.countDown());
                    }
                };
        var liveEvents = LiveEvents.local();
        var observed = new CountDownLatch(3);
        try (var records = JdbcRecordStore.sqlite(directory.resolve("preview-only.db"));
                var listener =
                        liveEvents.subscribe(
                                event -> {
                                    if ("message.delta".equals(event.type())) observed.countDown();
                                })) {
            var store = spy(records);
            var backend = new TransactionalSessionBackend(store);
            try (var runtime =
                    runtime(
                            backend,
                            adapter(model, PermissionMode.BYPASS, Map.of()),
                            null,
                            liveEvents)) {
                var turn = runtime.createSession(key, "agent").submit("preview", "hello");
                runtime.start();
                assertTrue(subscribed.await(5, TimeUnit.SECONDS));
                clearInvocations(store);
                for (int i = 0; i < 3; i++) {
                    assertEquals(
                            Sinks.EmitResult.OK,
                            source.tryEmitNext(
                                    ChatResponse.builder()
                                            .id("same-reply")
                                            .content(
                                                    List.of(
                                                            TextBlock.builder()
                                                                    .text("delta " + i)
                                                                    .build()))
                                            .build()));
                }
                assertTrue(observed.await(5, TimeUnit.SECONDS));
                assertEquals(1, source.currentSubscriberCount());
                assertTrue(
                        mockingDetails(store).getInvocations().stream()
                                .noneMatch(
                                        invocation ->
                                                Set.of("snapshot", "transaction")
                                                        .contains(
                                                                invocation.getMethod().getName())));
                source.tryEmitComplete();
                assertEquals(
                        TurnStatus.SUCCEEDED,
                        turn.await(Duration.ofSeconds(10)).toCompletableFuture().get().status());
            } finally {
                source.tryEmitComplete();
            }
        }
    }

    @Test
    void liveDeliveryFailureDoesNotChangeTheDurableOutcome() {
        var failingLiveEvents =
                new LiveEvents() {
                    @Override
                    public void publish(LiveEvent event) {
                        throw new IllegalStateException("live transport unavailable");
                    }

                    @Override
                    public AutoCloseable subscribe(Consumer<LiveEvent> listener) {
                        return () -> {};
                    }
                };
        var adapter = adapter(new ScriptedModel(false), PermissionMode.BYPASS, Map.of());
        try (var backend = LocalBackend.open(directory.resolve("live-failure"));
                var runtime = runtime(backend, adapter, null, failingLiveEvents)) {
            var turn = runtime.createSession(key, "agent").submit("request", "hello");

            runtime.tick(new ThreadKey(key, "main"));

            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
            assertTrue(
                    backend.events(key, null, 100).events().stream()
                            .anyMatch(event -> "message.completed".equals(event.type())));
        }
    }

    @Test
    void eachReasoningRoundKeepsItsOwnPublicMessageAndLiveTransformedDeltas() throws Exception {
        var calls = new AtomicInteger();
        Model model =
                new Model() {
                    public String getModelName() {
                        return "multi-message";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        int index = calls.getAndIncrement();
                        var first =
                                ChatResponse.builder()
                                        .id("response-" + index)
                                        .content(
                                                List.of(
                                                        ThinkingBlock.builder()
                                                                .thinking("private reasoning")
                                                                .build(),
                                                        TextBlock.builder()
                                                                .text("raw " + index)
                                                                .build()))
                                        .build();
                        return index < 2
                                ? Flux.just(
                                        first,
                                        ChatResponse.builder()
                                                .id(first.getId())
                                                .content(
                                                        List.of(
                                                                ToolUseBlock.builder()
                                                                        .id("job-" + index)
                                                                        .name("job")
                                                                        .content("{\"topic\":")
                                                                        .build()))
                                                .build(),
                                        ChatResponse.builder()
                                                .id(first.getId())
                                                .content(
                                                        List.of(
                                                                ToolUseBlock.builder()
                                                                        .id("job-" + index)
                                                                        .content(
                                                                                "\"item-" + index
                                                                                        + "\"}")
                                                                        .build()))
                                                .build())
                                : Flux.just(first);
                    }
                };
        var adapter =
                AgentScopeAdapter.forReAct(
                        binding -> {
                            var toolkit = new Toolkit();
                            toolkit.registerAgentTool(
                                    new ToolBase(
                                            ToolBase.builder()
                                                    .name("job")
                                                    .description("local")
                                                    .inputSchema(Map.of("type", "object"))) {
                                        public Mono<ToolResultBlock> callAsync(
                                                ToolCallParam param) {
                                            for (int i = 0; i < 4; i++)
                                                param.getEmitter()
                                                        .emit(
                                                                ToolResultBlock.text(
                                                                        "progress-" + i));
                                            return Mono.just(ToolResultBlock.text("result"));
                                        }
                                    });
                            return ReActAgent.builder()
                                    .name("multi-message")
                                    .model(model)
                                    .toolkit(toolkit)
                                    .permissionContext(
                                            PermissionContextState.builder()
                                                    .mode(PermissionMode.BYPASS)
                                                    .build())
                                    .middleware(
                                            new MiddlewareBase() {
                                                @Override
                                                public Flux<AgentEvent> onModelCall(
                                                        Agent agent,
                                                        RuntimeContext context,
                                                        ModelCallInput input,
                                                        Function<ModelCallInput, Flux<AgentEvent>>
                                                                next) {
                                                    return next.apply(input)
                                                            .map(
                                                                    event ->
                                                                            event
                                                                                            instanceof
                                                                                            TextBlockDeltaEvent
                                                                                                    delta
                                                                                    ? new TextBlockDeltaEvent(
                                                                                            delta
                                                                                                    .getReplyId(),
                                                                                            delta
                                                                                                    .getBlockId(),
                                                                                            delta.getDelta()
                                                                                                    .replace(
                                                                                                            "raw",
                                                                                                            "shown"))
                                                                                    : event);
                                                }
                                            });
                        },
                        Map.of());
        var liveEvents = LiveEvents.local();
        var live = new CopyOnWriteArrayList<LiveEvent>();
        try (var subscription = liveEvents.subscribe(live::add);
                var backend = LocalBackend.open(directory.resolve("messages"));
                var runtime = runtime(backend, adapter, null, liveEvents)) {
            var turn = runtime.createSession(key, "agent").submit("request", "hello");
            runtime.tick(new ThreadKey(key, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
            assertEquals(3, calls.get());
            var snapshot = backend.snapshot(key);
            var answers =
                    StreamSupport.stream(
                                    snapshot.projection().path("messages").spliterator(), false)
                            .filter(
                                    m ->
                                            "assistant"
                                                    .equals(
                                                            m.path("message")
                                                                    .path("role")
                                                                    .asText()))
                            .sorted(
                                    Comparator.comparing(
                                            m -> new BigInteger(m.path("sequence").asText())))
                            .toList();
            assertEquals(
                    List.of("shown 0", "shown 1", "shown 2"),
                    answers.stream().map(m -> m.path("text").asText()).toList());
            assertEquals(
                    3, answers.stream().map(m -> m.path("messageId").asText()).distinct().count());
            assertTrue(
                    answers.stream()
                            .allMatch(
                                    m ->
                                            m.path("complete").asBoolean()
                                                    && m.hasNonNull("stepId")
                                                    && m.hasNonNull("runId")));
            assertEquals(turn.status().output(), answers.get(2).path("message"));
            assertEquals(2, snapshot.projection().path("tools").size());
            for (int i = 0; i < 2; i++) {
                var tool =
                        snapshot.projection()
                                .path("tools")
                                .path(EventProjection.toolId("main", turn.turnId(), "job-" + i));
                assertEquals("SUCCEEDED", tool.path("data").path("status").asText());
                assertEquals("job", tool.path("data").path("name").asText());
                assertEquals(
                        "item-" + i, tool.path("data").path("arguments").path("topic").asText());
                assertEquals(
                        "{\"topic\":\"item-" + i + "\"}",
                        tool.path("data").path("argumentsText").asText());
                assertEquals(
                        "result", tool.path("data").path("content").get(0).path("text").asText());
                assertFalse(tool.path("data").has("progress"));
                assertEquals(
                        answers.get(i).path("messageId").asText(),
                        tool.path("data").path("messageId").asText());
                assertFalse(tool.path("data").has("executionId"));
                assertEquals(turn.turnId(), tool.path("turnId").asText());
            }
            var events = backend.events(key, null, 1000).events();
            assertTrue(events.stream().noneMatch(e -> "tool.call.progress".equals(e.type())));
            for (int i = 0; i < 2; i++) {
                String callId = "job-" + i;
                var chunks =
                        live.stream()
                                .filter(e -> "tool.output.delta".equals(e.type()))
                                .filter(e -> callId.equals(e.data().path("callId").asText()))
                                .toList();
                assertEquals(4, chunks.size());
                for (int j = 0; j < chunks.size(); j++) {
                    var chunk = chunks.get(j).data();
                    assertEquals(j * 10L, chunk.path("offset").asLong());
                    assertEquals((j + 1) * 10L, chunk.path("nextOffset").asLong());
                }
            }
            var arguments =
                    events.stream().filter(e -> "tool.call.arguments".equals(e.type())).toList();
            assertTrue(arguments.isEmpty());
            assertEquals(
                    4, live.stream().filter(e -> "tool.arguments.delta".equals(e.type())).count());
            assertTrue(events.stream().noneMatch(e -> "message.delta".equals(e.type())));
            var deltas = live.stream().filter(e -> "message.delta".equals(e.type())).toList();
            assertEquals(3, deltas.size());
            assertEquals(
                    List.of("shown 0", "shown 1", "shown 2"),
                    deltas.stream().map(e -> e.data().path("text").asText()).toList());
            assertFalse(DurableJson.value(events).toString().contains("private reasoning"));
            assertFalse(DurableJson.value(events).toString().contains("raw "));
            var projection = new EventProjection(key);
            events.forEach(projection::accept);
            assertEquals(
                    DurableJson.parse(snapshot.projection().toString()),
                    DurableJson.parse(projection.value().toString()));
            DurableProtocol.validate("snapshot", snapshot);
        }
    }

    @Test
    void structuredInputReachesNativeModelAndPublicOutputUsesNeutralProtocol() {
        var model = new ScriptedModel(false);
        var backend =
                new TransactionalSessionBackend(
                        JdbcRecordStore.sqlite(directory.resolve("content.db")));
        try (var runtime =
                runtime(backend, adapter(model, PermissionMode.BYPASS, Map.of()), null)) {
            runtime.createSession(key, "agent").mainThread().view().definition();
            var input =
                    new DurableMessages.Input(
                            "1",
                            List.of(
                                    new DurableMessages.Text("describe"),
                                    new DurableMessages.Image(
                                            new DurableMessages.Url(
                                                    "https://example.org/image.png",
                                                    "image/png"))));
            var turn = runtime.getSession(key).submit("content", input);
            runtime.tick(new ThreadKey(key, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertTrue(
                    model.inputs.get(0).stream()
                            .anyMatch(m -> !m.getContentBlocks(ImageBlock.class).isEmpty()));
            var result = backend.turn(new ThreadKey(key, "main"), turn.turnId());
            assertEquals(TurnStatus.SUCCEEDED, result.status());
            DurableProtocol.validate("message", result.output());
            assertEquals("done", result.output().path("content").get(0).path("text").asText());
            var completed =
                    backend.events(key, null, 100).events().stream()
                            .filter(
                                    e ->
                                            e.type().equals("message.completed")
                                                    && "assistant"
                                                            .equals(
                                                                    e.data()
                                                                            .path("message")
                                                                            .path("role")
                                                                            .asText()))
                            .findFirst()
                            .orElseThrow();
            assertEquals(result.output(), completed.data().get("message"));
            assertEquals(
                    result.output(),
                    backend.snapshot(key)
                            .projection()
                            .path("messages")
                            .path(completed.data().path("messageId").asText())
                            .get("message"));
            var messages = backend.snapshot(key).projection().path("messages");
            assertEquals(2, messages.size());
            assertTrue(
                    StreamSupport.stream(messages.spliterator(), false)
                            .anyMatch(
                                    m ->
                                            "user".equals(m.path("message").path("role").asText())
                                                    && turn.turnId()
                                                            .equals(m.path("turnId").asText())));
            DurableProtocol.validate("snapshot", backend.snapshot(key));
            for (var event : backend.events(key, null, 100).events())
                DurableProtocol.validate("event", event);
            DurableProtocol.validate(
                    "harnessCapabilities",
                    runtime.executionCapabilities().harnesses().get("agent"));
        }
    }

    @Test
    void backendAdmissionWakesNativeAgentAndObserverThroughTheSameBoundary() throws Exception {
        var model = new ScriptedModel(false);
        var backend =
                spy(
                        new TransactionalSessionBackend(
                                        JdbcRecordStore.sqlite(directory.resolve("notify.db")))
                                .withWakeups(Wakeups.local()));
        // Disable discovery in this test to prove direct backend admission drives the native
        // adapter.
        doReturn(List.of()).when(backend).sessions(null, 100);
        try (var runtime =
                DurableRuntime.builder()
                        .backend(backend)
                        .harness("agent", "v1", adapter(model, PermissionMode.BYPASS, Map.of()))
                        .pollInterval(Duration.ofSeconds(30))
                        .build()) {
            runtime.createSession(key, "agent").mainThread().view().definition();
            var projection = new EventProjection(key);
            projection.reset(backend.snapshot(key));
            try (var reader =
                    new SessionEventClient(
                            backend,
                            key,
                            projection.cursor(),
                            projection::reset,
                            projection::accept)) {
                runtime.start();
                var receipt =
                        backend.submit(
                                new ThreadKey(key, "main"), "direct", DurableJson.value("hello"));
                // The full reactor runs many modules concurrently, and a loaded CI host can
                // delay the runtime worker even though the local wakeup has already fired.
                long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
                while (!backend.turn(new ThreadKey(key, "main"), receipt.turnId())
                                .status()
                                .terminal()
                        && System.nanoTime() < deadline) {
                    reader.poll();
                    reader.awaitChanges(Duration.ofMillis(10));
                }
                reader.poll();
                assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
                assertEquals(
                        TurnStatus.SUCCEEDED,
                        backend.turn(new ThreadKey(key, "main"), receipt.turnId()).status());
                assertEquals(1, model.inputs.size());
                assertTrue(projection.value().toString().contains("done"));
            }
        }
    }

    @Test
    void publicMessagesExcludeReasoningAndRejectNativeObjectInput() {
        var nativeMessage =
                AssistantMessage.builder()
                        .content(
                                TextBlock.builder().text("visible").build(),
                                ThinkingBlock.builder().thinking("private reasoning").build())
                        .build();
        var publicMessage = AgentScopeMessages.output(nativeMessage, "reply");
        DurableProtocol.validate("message", publicMessage);
        assertFalse(DurableJson.value(publicMessage).toString().contains("private reasoning"));
        assertEquals(1, publicMessage.content().size());
        assertThrows(
                DurableException.class,
                () ->
                        AgentScopeMessages.input(
                                DurableJson.value(Map.of("nativeState", "secret")), "input"));
    }

    @Test
    void nativeHistoryAndReliableFinalSurviveRebuiltAgentAndBackend() throws Exception {
        var file = directory.resolve("native.db");
        var firstModel = new ScriptedModel(false);
        var backend = new TransactionalSessionBackend(JdbcRecordStore.sqlite(file));
        try (var runtime =
                runtime(backend, adapter(firstModel, PermissionMode.BYPASS, Map.of()), null)) {
            runtime.createSession(key, "agent").mainThread().view().definition();
            var turn = runtime.getSession(key).submit("one", "remember this");
            runtime.tick(new ThreadKey(key, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertEquals(
                    TurnStatus.SUCCEEDED,
                    backend.turn(new ThreadKey(key, "main"), turn.turnId()).status());
            assertTrue(backend.snapshot(key).projection().toString().contains("done"));
        }
        var reopened = new TransactionalSessionBackend(JdbcRecordStore.sqlite(file));
        var model = new ScriptedModel(false);
        var reads = new CopyOnWriteArrayList<Long>();
        var observed =
                (SessionBackend)
                        java.lang.reflect.Proxy.newProxyInstance(
                                SessionBackend.class.getClassLoader(),
                                new Class<?>[] {SessionBackend.class},
                                (proxy, method, args) -> {
                                    if ("replayJournal".equals(method.getName()))
                                        reads.add((Long) args[2]);
                                    try {
                                        return method.invoke(reopened, args);
                                    } catch (java.lang.reflect.InvocationTargetException error) {
                                        throw error.getCause();
                                    }
                                });
        try (var runtime =
                runtime(observed, adapter(model, PermissionMode.BYPASS, Map.of()), null)) {
            var turn = runtime.getSession(key).submit("two", "continue");
            runtime.tick(new ThreadKey(key, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertEquals(
                    TurnStatus.SUCCEEDED,
                    reopened.turn(new ThreadKey(key, "main"), turn.turnId()).status());
            assertFalse(reads.isEmpty());
            assertTrue(reads.stream().allMatch(after -> after > 0), reads.toString());
            assertTrue(
                    model.inputs.get(0).stream()
                            .anyMatch(m -> m.getTextContent().contains("remember this")));
            assertTrue(
                    reopened.events(key, null, 100).events().stream()
                            .noneMatch(e -> e.type().contains("checkpoint")));
        }
    }

    @Test
    void harnessLoadsOneWorkspaceSnapshotAndStartsReasoningOnTheSameWorker() {
        var backend =
                spy(
                        new TransactionalSessionBackend(
                                JdbcRecordStore.sqlite(directory.resolve("harness.db"))));
        var snapshotWorker = new AtomicReference<Thread>();
        var reasoningWorker = new AtomicReference<Thread>();
        var snapshotReads = new AtomicInteger();
        var firstJournal = new AtomicReference<List<JsonNode>>();
        doAnswer(
                        call -> {
                            Commit command = call.getArgument(1);
                            if (command.journal() != null && !command.journal().entries().isEmpty())
                                firstJournal.compareAndSet(null, command.journal().entries());
                            return call.callRealMethod();
                        })
                .when(backend)
                .commit(any(), any());
        doAnswer(
                        call -> {
                            if (PreparationScheduler.onWorker()) {
                                snapshotReads.incrementAndGet();
                                snapshotWorker.compareAndSet(null, Thread.currentThread());
                            }
                            return call.callRealMethod();
                        })
                .when(backend)
                .resourceSnapshot(any(), any());
        doAnswer(
                        call -> {
                            reasoningWorker.compareAndSet(null, Thread.currentThread());
                            return call.callRealMethod();
                        })
                .when(backend)
                .pendingInputs(any());
        var adapter =
                AgentScopeAdapter.forHarness(
                        binding ->
                                HarnessAgent.builder()
                                        .name("harness")
                                        .stateStore(new InMemoryAgentStateStore())
                                        .model(new ScriptedModel(false))
                                        .workspace(directory.resolve("workspace"))
                                        .abstractFilesystem(
                                                new RemoteFilesystem(
                                                        binding.workspace(), List.of("workspace"))),
                        Map.of());
        try (var runtime = runtime(backend, adapter, null)) {
            runtime.createSession(key, "agent");
            var turn = runtime.getSession(key).submit("harness", "hello");
            var thread = new ThreadKey(key, "main");
            runtime.tick(thread);
            assertNull(runtime.lastFailure(thread));
            assertEquals(TurnStatus.SUCCEEDED, backend.turn(thread, turn.turnId()).status());
            assertEquals(1, snapshotReads.get());
            assertNotNull(firstJournal.get());
            var types = firstJournal.get().stream().map(e -> e.path("type").asText()).toList();
            assertTrue(types.contains("run/start"), types::toString);
            assertTrue(types.contains("request/prepared"), types::toString);
            assertNotNull(reasoningWorker.get());
            assertSame(snapshotWorker.get(), reasoningWorker.get());
        }
    }

    @Test
    void completeLocalBackendRunsNativeAgentWhileManagedObserverIsBlocked() throws Exception {
        var model = new ScriptedModel(false);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var backend = LocalBackend.open(directory.resolve("local"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(
                                        "agent",
                                        "v1",
                                        adapter(model, PermissionMode.BYPASS, Map.of()))
                                .observerParallelism(1)
                                .pollInterval(Duration.ofMillis(10))
                                .build()) {
            runtime.createSession(key, "agent").mainThread().view().definition();
            try (var observer =
                    runtime.getSession(key)
                            .subscribeEvents(
                                    EventStreamOptions.builder().fromSnapshot().build(),
                                    event -> {
                                        if (!(event instanceof SnapshotReset)) return;
                                        entered.countDown();
                                        try {
                                            assertTrue(release.await(30, TimeUnit.SECONDS));
                                        } catch (InterruptedException error) {
                                            throw new IllegalStateException(error);
                                        }
                                    })) {
                assertTrue(entered.await(30, TimeUnit.SECONDS));
                var receipt = runtime.getSession(key).submit("request", "hello");
                runtime.start();
                long until =
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(TURN_DEADLINE.toSeconds());
                while (!runtime.getSession(key)
                                .getTurn(receipt.turnId())
                                .status()
                                .status()
                                .terminal()
                        && System.nanoTime() < until) Thread.sleep(5);
                assertEquals(
                        TurnStatus.SUCCEEDED,
                        runtime.getSession(key).getTurn(receipt.turnId()).status().status());
                assertEquals(1, model.inputs.size());
                assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
                release.countDown();
            }
        } finally {
            release.countDown();
        }
    }

    @Test
    void reasoningBudgetSurvivesRepeatedToolRecoveryAndResetsForTheNextTurn() throws Exception {
        var reasoning = new AtomicInteger();
        var summaries = new AtomicInteger();
        var starts = new AtomicInteger();
        Model model =
                new Model() {
                    public String getModelName() {
                        return "budget-fixture";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        if (tools.isEmpty()) {
                            summaries.incrementAndGet();
                            return Flux.just(
                                    ChatResponse.builder()
                                            .content(
                                                    List.of(
                                                            TextBlock.builder()
                                                                    .text("budget exhausted")
                                                                    .build()))
                                            .build());
                        }
                        int call = reasoning.incrementAndGet();
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        ToolUseBlock.builder()
                                                                .id("call-" + call)
                                                                .name("job")
                                                                .input(Map.of())
                                                                .build()))
                                        .build());
                    }
                };
        var adapter =
                AgentScopeAdapter.forReAct(
                        binding -> {
                            var toolkit = new Toolkit();
                            toolkit.registerSchema(
                                    ToolSchema.builder()
                                            .name("job")
                                            .description("external")
                                            .parameters(
                                                    Map.of(
                                                            "type",
                                                            "object",
                                                            "properties",
                                                            Map.of()))
                                            .build());
                            return ReActAgent.builder()
                                    .name("budget")
                                    .model(model)
                                    .maxIters(2)
                                    .toolkit(toolkit)
                                    .permissionContext(
                                            PermissionContextState.builder()
                                                    .mode(PermissionMode.BYPASS)
                                                    .build());
                        },
                        Map.of("job", "jobs"));
        Executor executor =
                new Executor() {
                    public Capabilities capabilities() {
                        return new Capabilities(true, true, true);
                    }

                    public ExecutionResult startExecution(ExecutionRequest request) {
                        starts.incrementAndGet();
                        return new ExecutionResult(
                                ExecutionState.SUCCEEDED,
                                request.executionId(),
                                DurableJson.value("done"),
                                null);
                    }

                    public ExecutionResult query(ExecutionRequest request, String handle) {
                        throw new AssertionError("Duplicate collection");
                    }

                    public ExecutionResult cancel(ExecutionRequest request, String handle) {
                        throw new AssertionError("Unexpected cancellation");
                    }
                };
        try (var backend = LocalBackend.open(directory.resolve("budget"))) {
            String turn = null;
            for (int invocation = 0; invocation < 3; invocation++) {
                try (var host = runtime(backend, adapter, executor)) {
                    if (invocation == 0)
                        turn =
                                host.createSession(key, "agent")
                                        .submit("first", "keep working")
                                        .turnId();
                    host.tick(new ThreadKey(key, "main"));
                    assertNull(host.lastFailure(new ThreadKey(key, "main")));
                    assertEquals(
                            invocation < 2 ? TurnStatus.WAITING : TurnStatus.FAILED,
                            backend.turn(new ThreadKey(key, "main"), turn).status());
                }
                Thread.sleep(5);
            }
            assertEquals(2, reasoning.get());
            assertEquals(2, starts.get());
            assertEquals(1, summaries.get());
            assertEquals(
                    3, backend.runs(new ThreadKey(key, "main"), turn, null, 10).items().size());
            try (var host = runtime(backend, adapter, executor)) {
                var next = host.getSession(key).submit("second", "new task");
                host.tick(new ThreadKey(key, "main"));
                assertNull(host.lastFailure(new ThreadKey(key, "main")));
                assertEquals(TurnStatus.WAITING, next.status().status());
                assertEquals(3, reasoning.get());
                assertEquals(1, summaries.get());
            }
        }
    }

    @Test
    void recoverableToolWaitsAcrossOwnersAndAppliesCommittedResultOnce()
            throws InterruptedException {
        var model = new ScriptedModel(true);
        var state = ThreadState.defineState("receipt", "1", String.class, "new");
        var entries = new ArrayList<String>();
        var schema =
                ToolSchema.builder()
                        .name("job")
                        .description("Track a receipt")
                        .parameters(Map.of("type", "object"))
                        .build();
        var definition =
                DurableTool.defineTask(
                        "receipt-tracking",
                        "1",
                        ctx -> {
                            entries.add(ctx.phase());
                            assertEquals(7, ctx.arguments().required("value").asInt());
                            if (ctx.phase().equals("start")) {
                                var old = ctx.state(state);
                                ctx.write(state, old.revision(), "waiting");
                                return DurableTool.await(
                                        "verify", "R42", "x.receipt.R42", ctx.now() + 120000);
                            }
                            assertEquals("R42", ctx.checkpoint().asText());
                            assertEquals("callback", ctx.signal().id());
                            assertFalse(ctx.timedOut());
                            ctx.write(state, ctx.state(state).revision(), "verified");
                            return DurableTool.complete("verified R42");
                        });
        var tool = DurableTool.defineTool(schema, definition);
        var adapter =
                AgentScopeAdapter.forReAct(
                                binding ->
                                        ReActAgent.builder()
                                                .name("tracker")
                                                .model(model)
                                                .permissionContext(
                                                        PermissionContextState.builder()
                                                                .mode(PermissionMode.BYPASS)
                                                                .build()),
                                Map.of())
                        .withDurableTools(tool);
        var keyThread = new ThreadKey(key, "main");
        String turnId;
        try (var backend = LocalBackend.open(directory.resolve("phase-tools"))) {
            try (var host = runtime(backend, adapter, null)) {
                var session = host.createSession(key, "agent");
                var turn = session.submit("question", "track R42");
                turnId = turn.turnId();
                host.tick(keyThread);
                assertNull(host.lastFailure(keyThread));
                // Manual ticks can land in the same millisecond before the release delay expires.
                long deadline = System.nanoTime() + TURN_DEADLINE.toNanos();
                while (entries.isEmpty() && System.nanoTime() < deadline) {
                    Thread.sleep(1);
                    host.tick(keyThread);
                    assertNull(host.lastFailure(keyThread));
                }
                assertEquals(TurnStatus.WAITING, turn.status().status());
                assertEquals("verify", turn.taskGraph().tools().get(0).phase());
                assertEquals(
                        new ThreadState.Value<>(1L, "waiting"),
                        session.getThread("main").state(state));
                turn.pause("hold");
                assertEquals(TurnStatus.PAUSED, turn.status().status());
                turn.signal("callback", "x.receipt.R42", DurableJson.value(true));
                host.tick(keyThread);
                assertEquals(List.of("start"), entries);
                turn.resume("release", turn.status().revision());
            }
            try (var host = runtime(backend, adapter, null)) {
                host.tick(keyThread);
                assertNull(host.lastFailure(keyThread));
                assertEquals(List.of("start", "verify"), entries);
                assertEquals(
                        new ThreadState.Value<>(2L, "verified"),
                        host.getSession(key).getThread("main").state(state));
                assertEquals(1, model.inputs.size());
            }
            try (var host = runtime(backend, adapter, null)) {
                host.tick(keyThread);
                assertNull(host.lastFailure(keyThread));
                var turn = host.getSession(key).getTurn(turnId);
                assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
                var graph = turn.taskGraph();
                assertEquals(2, graph.models().size());
                assertEquals(1, graph.tools().size());
                assertTrue(graph.tools().get(0).applied());
                assertNotNull(graph.tools().get(0).origin());
                assertNotNull(graph.tools().get(0).appliedAt());
                assertTrue(graph.blockers().isEmpty());
                assertEquals(2, model.inputs.size());
                assertEquals(List.of("start", "verify"), entries);
            }
        }
    }

    @Test
    void earlySignalWaitsForApprovalAndAnIncompatibleHostCannotRunThePhase() {
        var model = new ScriptedModel(true);
        var schema =
                ToolSchema.builder()
                        .name("job")
                        .description("track")
                        .parameters(Map.of("type", "object"))
                        .build();
        var phases = new ArrayList<String>();
        var tool =
                DurableTool.defineTool(
                        schema,
                        "1",
                        ctx -> {
                            phases.add(ctx.phase());
                            if (ctx.phase().equals("start"))
                                return DurableTool.await("verify", "R42", "x.receipt", ctx.now());
                            assertEquals("early", ctx.signal().id());
                            assertFalse(ctx.timedOut());
                            return DurableTool.complete("verified");
                        });
        var base =
                AgentScopeAdapter.forReAct(
                        binding ->
                                ReActAgent.builder()
                                        .name("tracker")
                                        .model(model)
                                        .permissionContext(
                                                PermissionContextState.builder()
                                                        .mode(PermissionMode.DEFAULT)
                                                        .addAskRule(
                                                                "job",
                                                                new PermissionRule(
                                                                        "job",
                                                                        null,
                                                                        PermissionBehavior.ASK,
                                                                        "confirm"))
                                                        .build()),
                        Map.of());
        var thread = new ThreadKey(key, "main");
        try (var backend = LocalBackend.open(directory.resolve("phase-approval"))) {
            String turnId;
            try (var run = runtime(backend, base.withDurableTools(tool), null)) {
                var turn = run.createSession(key, "agent").submit("ask", "track");
                turnId = turn.turnId();
                run.tick(thread);
                assertEquals("confirmation", turn.pendingInteractions().get(0).kind());
                turn.signal("early", "x.receipt", DurableJson.value(true));
                assertTrue(phases.isEmpty());
                turn.respond("approve", turn.pendingInteractions().get(0).id(), true);
                run.tick(thread);
                assertNull(run.lastFailure(thread));
                assertTrue(turn.pendingInteractions().get(0).automatic());
                assertTrue(turn.answerableInteractions().isEmpty());
                assertThrows(
                        DurableException.class,
                        () ->
                                turn.respondTool(
                                        "override",
                                        turn.pendingInteractions().get(0).id(),
                                        new DurableMessages.ToolResponse(
                                                false,
                                                List.of(new DurableMessages.Text("invalid")))));
            }
            var incompatible =
                    DurableTool.defineTool(
                            schema,
                            "2",
                            ctx -> {
                                throw new AssertionError("unapproved definition");
                            });
            try (var run = runtime(backend, base.withDurableTools(incompatible), null)) {
                run.tick(thread);
                assertEquals(
                        DurableException.Code.INCOMPATIBLE,
                        assertInstanceOf(DurableException.class, run.lastFailure(thread)).code());
                assertTrue(phases.isEmpty());
            }
            try (var run = runtime(backend, base.withDurableTools(tool), null)) {
                var turn = run.getSession(key).getTurn(turnId);
                run.start();
                var result = turn.await(TURN_DEADLINE).toCompletableFuture().join();
                assertEquals(TurnStatus.SUCCEEDED, result.status(), result.error());
                assertEquals(List.of("start", "verify"), phases);
            }
        }
    }

    @Test
    void timedOutToolCommitsChildIntentAndConsumesItsResultAcrossOwners()
            throws InterruptedException {
        var model = new ScriptedModel(true);
        var schema =
                ToolSchema.builder()
                        .name("job")
                        .description("Track")
                        .parameters(Map.of("type", "object"))
                        .build();
        var lookup =
                new ToolBinding(
                        "lookup",
                        "1",
                        "jobs",
                        DurableJson.value(
                                Map.of("name", "lookup", "parameters", Map.of("type", "object"))),
                        DurableJson.value(Map.of()));
        var stages = new ArrayList<String>();
        var tool =
                DurableTool.defineTool(
                        schema,
                        DurableTool.defineTask(
                                "track",
                                "1",
                                ctx -> {
                                    stages.add(ctx.phase());
                                    return switch (ctx.phase()) {
                                        case "start" ->
                                                DurableTool.await(
                                                        "timeout", "R42", "x.receipt", ctx.now());
                                        case "timeout" -> {
                                            assertTrue(ctx.timedOut());
                                            assertNull(ctx.signal());
                                            yield DurableTool.call(
                                                    "report",
                                                    ctx.checkpoint(),
                                                    "lookup-order",
                                                    "lookup",
                                                    Map.of("order", ctx.checkpoint().asText()));
                                        }
                                        case "report" -> {
                                            assertEquals("paid", ctx.execution().result().asText());
                                            yield DurableTool.complete("paid");
                                        }
                                        default -> throw new AssertionError(ctx.phase());
                                    };
                                }),
                        lookup);
        var adapter =
                AgentScopeAdapter.forReAct(
                                binding ->
                                        ReActAgent.builder()
                                                .name("tracker")
                                                .model(model)
                                                .permissionContext(
                                                        PermissionContextState.builder()
                                                                .mode(PermissionMode.BYPASS)
                                                                .build()),
                                Map.of())
                        .withDurableTools(tool);
        var starts = new AtomicInteger();
        var executor =
                new Executor() {
                    public Capabilities capabilities() {
                        return new Capabilities(true, true, true);
                    }

                    public ExecutionResult startExecution(ExecutionRequest request) {
                        lookup.verify(request);
                        assertEquals("R42", request.call().arguments().required("order").asText());
                        starts.incrementAndGet();
                        return new ExecutionResult(
                                ExecutionState.SUCCEEDED,
                                request.executionId(),
                                DurableJson.value("paid"),
                                null);
                    }

                    public ExecutionResult query(ExecutionRequest request, String handle) {
                        throw new AssertionError();
                    }

                    public ExecutionResult cancel(ExecutionRequest request, String handle) {
                        throw new AssertionError();
                    }
                };
        try (var backend = LocalBackend.open(directory.resolve("phase-operation"))) {
            var thread = new ThreadKey(key, "main");
            String turnId;
            try (var host = runtime(backend, adapter, executor)) {
                var turn = host.createSession(key, "agent").submit("question", "track R42");
                turnId = turn.turnId();
                for (int i = 0; i < 2; i++) {
                    host.tick(thread);
                    assertNull(host.lastFailure(thread));
                }
                assertEquals(List.of("start"), stages);
                // ctx.now() estimates time from the lease. SQLite decides when the wait is due.
                var selectors = List.of(HarnessSelector.all("agent"));
                long until = System.nanoTime() + TURN_DEADLINE.toNanos();
                while (backend.ready(selectors, 1).isEmpty()) {
                    assertTrue(System.nanoTime() < until, "Tool timeout was never scheduled");
                    Thread.sleep(1);
                }
                host.tick(thread);
                assertNull(host.lastFailure(thread));
                assertEquals(List.of("start", "timeout"), stages);
                assertEquals(0, starts.get());
                assertTrue(
                        turn.taskGraph().tools().stream()
                                .anyMatch(child -> "call-1".equals(child.parentCallId())));
            }
            try (var replacement = runtime(backend, adapter, executor)) {
                var turn = replacement.getSession(key).getTurn(turnId);
                for (int i = 0; i < 5 && !turn.status().status().terminal(); i++) {
                    replacement.tick(thread);
                    assertNull(replacement.lastFailure(thread));
                }
                assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
                assertEquals(1, starts.get());
                assertEquals(List.of("start", "timeout", "report"), stages);
                assertTrue(turn.taskGraph().tools().stream().allMatch(t -> t.applied()));
            }
        }
    }

    @Test
    void structuredManualResultsKeepErrorStatusAndMediaAcrossHostReplacement() {
        var model = new ScriptedModel(true);
        var adapter = adapter(model, PermissionMode.BYPASS, Map.of());
        var thread = new ThreadKey(key, "main");
        try (var backend = LocalBackend.open(directory.resolve("manual-tool-result"))) {
            String id;
            try (var first = runtime(backend, adapter, null)) {
                var turn = first.createSession(key, "agent").submit("manual", "call job");
                id = turn.turnId();
                first.tick(thread);
                var pending = turn.pendingInteractions().get(0);
                assertEquals("external_execution", pending.kind());
                assertFalse(pending.automatic());
                turn.respondTool(
                        "reply",
                        pending.id(),
                        new DurableMessages.ToolResponse(
                                true,
                                List.of(
                                        new DurableMessages.Text("could not complete"),
                                        new DurableMessages.Image(
                                                new DurableMessages.Base64("image/png", "YWJj")))));
            }
            try (var replacement = runtime(backend, adapter, null)) {
                replacement.start();
                var turn =
                        replacement
                                .getSession(key)
                                .getTurn(id)
                                .await(TURN_DEADLINE)
                                .toCompletableFuture()
                                .join();
                assertEquals(TurnStatus.SUCCEEDED, turn.status(), turn.error());
            }
            var result =
                    model.inputs.get(1).stream()
                            .flatMap(
                                    message ->
                                            message
                                                    .getContentBlocks(ToolResultBlock.class)
                                                    .stream())
                            .findFirst()
                            .orElseThrow();
            assertEquals(ToolResultState.ERROR, result.getState());
            assertEquals("could not complete", ((TextBlock) result.getOutput().get(0)).getText());
            assertInstanceOf(ImageBlock.class, result.getOutput().get(1));
        }
    }

    @Test
    void externalToolResultResumesNativeLoopOnceAcrossRuntimeReplacement() throws Exception {
        var file = directory.resolve("tool.db");
        var backend = new TransactionalSessionBackend(JdbcRecordStore.sqlite(file));
        var model = new ScriptedModel(true);
        var starts = new AtomicInteger();
        Executor executor =
                new Executor() {
                    public Capabilities capabilities() {
                        return new Capabilities(true, true, true);
                    }

                    public ExecutionResult startExecution(ExecutionRequest request) {
                        starts.incrementAndGet();
                        return new ExecutionResult(
                                ExecutionState.SUCCEEDED,
                                "operation-1",
                                DurableJson.value("original output"),
                                null);
                    }

                    public ExecutionResult query(ExecutionRequest request, String handle) {
                        throw new AssertionError("No duplicate collection");
                    }

                    public ExecutionResult cancel(ExecutionRequest request, String handle) {
                        throw new AssertionError("Not cancelled");
                    }
                };
        String turnId;
        try (var runtime =
                runtime(
                        backend,
                        adapter(model, PermissionMode.BYPASS, Map.of("job", "jobs")),
                        executor)) {
            runtime.createSession(key, "agent").mainThread().view().definition();
            turnId = runtime.getSession(key).submit("one", "run job").turnId();
            runtime.tick(new ThreadKey(key, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertEquals(
                    TurnStatus.WAITING, backend.turn(new ThreadKey(key, "main"), turnId).status());
            assertEquals(
                    0, starts.get()); // Native checkpoint and intent precede external dispatch.
        }
        Thread.sleep(5);
        var reopened = new TransactionalSessionBackend(JdbcRecordStore.sqlite(file));
        try (var runtime =
                runtime(
                        reopened,
                        adapter(model, PermissionMode.BYPASS, Map.of("job", "jobs")),
                        executor)) {
            runtime.tick(new ThreadKey(key, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertEquals(
                    TurnStatus.SUCCEEDED,
                    reopened.turn(new ThreadKey(key, "main"), turnId).status(),
                    () ->
                            "starts="
                                    + starts
                                    + ", turn="
                                    + reopened.turn(new ThreadKey(key, "main"), turnId)
                                    + ", events="
                                    + reopened.events(key, null, 100));
            assertEquals(1, starts.get());
            assertEquals(2, model.inputs.size());
            var runs = reopened.runs(new ThreadKey(key, "main"), turnId, null, 10).items();
            assertEquals(2, runs.size());
            assertEquals(RunStatus.STOPPED, runs.get(0).status());
            assertEquals(RunStatus.COMPLETED, runs.get(1).status());
            assertEquals(runs.get(0).runId(), runs.get(1).previousRunId());
            var firstSteps =
                    reopened.steps(
                                    new ThreadKey(key, "main"),
                                    turnId,
                                    runs.get(0).runId(),
                                    null,
                                    10)
                            .items();
            var resumedSteps =
                    reopened.steps(
                                    new ThreadKey(key, "main"),
                                    turnId,
                                    runs.get(1).runId(),
                                    null,
                                    10)
                            .items();
            assertEquals(1, firstSteps.size());
            assertEquals(2, resumedSteps.size());
            assertEquals(StepPhase.ACTING, resumedSteps.get(0).phase());
            assertEquals(firstSteps.get(0).stepId(), resumedSteps.get(0).resumedFromStepId());
            assertNotEquals(firstSteps.get(0).stepId(), resumedSteps.get(0).stepId());
            var checkpoints = reopened.checkpoints(new ThreadKey(key, "main"), 0, 100);
            var checkpoint = checkpoints.get(checkpoints.size() - 1);
            var journal =
                    reopened.checkpointJournal(
                            new ThreadKey(key, "main"),
                            Long.parseLong(checkpoint.position()),
                            0,
                            1000);
            var nativeRuns =
                    journal.stream()
                            .filter(e -> "run/start".equals(e.path("type").asText()))
                            .map(e -> e.path("executionRunId").asText())
                            .toList();
            assertEquals(runs.stream().map(RunView::runId).toList(), nativeRuns);
            var toolsView = reopened.snapshot(key).projection().path("tools");
            assertEquals(
                    1, toolsView.size(), "Native and Hands facts refer to the same logical call");
            var toolView =
                    toolsView.path(EventProjection.toolId("main", turnId, "call-1")).path("data");
            assertTrue(toolView.hasNonNull("executionId"));
            assertEquals("SUCCEEDED", toolView.path("status").asText());
            assertEquals("original output", toolView.path("content").path(0).path("text").asText());
            assertTrue(toolView.path("applied").asBoolean());
            assertEquals(runs.get(0).runId(), toolView.path("origin").path("runId").asText());
            assertEquals(
                    firstSteps.get(0).stepId(), toolView.path("origin").path("stepId").asText());
            assertEquals(runs.get(1).runId(), toolView.path("appliedAt").path("runId").asText());
            assertEquals(
                    resumedSteps.get(0).stepId(),
                    toolView.path("appliedAt").path("stepId").asText());
            var execution =
                    reopened.execution(
                            new ThreadKey(key, "main"), toolView.path("executionId").asText());
            assertEquals(
                    DurableJson.value(execution.request().call().origin()),
                    toolView.path("origin"));
            assertEquals(DurableJson.value(execution.appliedAt()), toolView.path("appliedAt"));
            var replay = new EventProjection(key);
            reopened.events(key, null, 1000).events().forEach(replay::accept);
            assertEquals(
                    DurableJson.parse(reopened.snapshot(key).projection().toString()),
                    DurableJson.parse(replay.value().toString()));
            assertTrue(
                    model.inputs.get(1).stream()
                            .flatMap(
                                    message ->
                                            message
                                                    .getContentBlocks(ToolResultBlock.class)
                                                    .stream())
                            .filter(result -> "call-1".equals(result.getId()))
                            .flatMap(result -> result.getOutput().stream())
                            .anyMatch(
                                    block ->
                                            block instanceof TextBlock text
                                                    && "original output".equals(text.getText())));
            assertEquals(
                    1,
                    reopened.events(key, null, 100).events().stream()
                            .filter(e -> e.type().equals("tool.result.applied"))
                            .count());
        }
    }

    @Test
    void mixedRegistrationOrderSelectsTheDefaultForNewSessions() {
        var router = HarnessAgent.definition("orders", "v1", HarnessAgent::builder);
        var module = AgentScopeAdapter.forHarness(router);
        var adapter = AgentScopeAdapter.forHarness(ignored -> HarnessAgent.builder(), List.of());
        try (var backend = LocalBackend.open(directory.resolve("registry"));
                var newer =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(module)
                                .harness("orders", "v2", adapter)
                                .build();
                var older =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness("orders", "v2", adapter)
                                .harness(module)
                                .build()) {
            assertEquals(
                    "v2",
                    newer.createSession(new SessionKey("orders", "newer"), "orders")
                            .mainThread()
                            .view()
                            .definition()
                            .definitionVersion());
            assertEquals(
                    "v1",
                    older.createSession(new SessionKey("orders", "older"), "orders")
                            .mainThread()
                            .view()
                            .definition()
                            .definitionVersion());
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            DurableRuntime.builder()
                                    .backend(backend)
                                    .harness(module)
                                    .harness("orders", "v1", adapter)
                                    .build());
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            DurableRuntime.builder()
                                    .backend(backend)
                                    .harness("orders", "v1", adapter)
                                    .harness(module)
                                    .build());
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true,true", "false,true,false", "true,false,false"})
    void declaredWorkerRecoversWithItsRootVersion(
            boolean wake, boolean hostAllows, boolean expectTurn) {
        var calls = new AtomicInteger();
        var builds = new AtomicInteger();
        var model =
                new Model() {
                    public String getModelName() {
                        return "router";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        if (calls.getAndIncrement() == 0)
                            return jobCall(
                                    "dispatch",
                                    DelegatedJobExecutor.START,
                                    Map.of("agent", "fix", "task", "repair"));
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(List.of(TextBlock.builder().text("ok").build()))
                                        .build());
                    }
                };
        var worker = new ScriptedModel(false);
        var fix =
                SubagentDeclaration.async(
                        "fix",
                        "Repair the CSV",
                        () -> {
                            builds.incrementAndGet();
                            return declaredHarness("fix", worker);
                        });
        var configured = wake ? fix : fix.wakeOnCompletion(false);
        var router =
                HarnessAgent.definition("orders", "v1", () -> declaredHarness("orders", model))
                        .subagents(List.of(configured.includeParentContext(wake)));
        var v2 =
                HarnessAgent.definition(
                                "orders",
                                "v2",
                                () -> {
                                    throw new AssertionError("v2 parent");
                                })
                        .subagents(
                                List.of(
                                        SubagentDeclaration.async(
                                                "fix",
                                                "v2 repair",
                                                () -> {
                                                    throw new AssertionError("v2 worker");
                                                })));
        try (var backend = LocalBackend.open(directory.resolve("declarative"))) {
            var builder =
                    DurableRuntime.builder()
                            .harness(AgentScopeAdapter.forHarness(router))
                            .allowCompletionWakeups(hostAllows)
                            .backend(backend);
            var main = new ThreadKey(key, "main");
            try (var original = builder.build()) {
                var turn =
                        original.createSession(key, "orders")
                                .submit("request", "context-marker-317");
                original.tick(main);
                original.tick(main);
                assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
                assertEquals(
                        0, builds.get(), "registration and dispatch must not construct a worker");
            }
            try (var replacement = builder.harness(AgentScopeAdapter.forHarness(v2)).build()) {
                var session = replacement.getSession(key);
                var job = session.mainThread().listJobs(null, null, 10).items().get(0);
                var child = job.child().thread();
                assertEquals(
                        "v1",
                        session.getThread(child.threadId())
                                .view()
                                .definition()
                                .definitionVersion());
                replacement.tick(child);
                assertNull(replacement.lastFailure(child));
                replacement.tick(main);
                assertEquals(
                        TurnStatus.SUCCEEDED,
                        session.mainThread().getJob(job.jobId(), null).status());
                assertEquals(expectTurn ? 2 : 1, session.listTurns(null, 10).items().size());
                assertEquals(
                        wake,
                        worker.inputs.get(0).stream()
                                .anyMatch(
                                        m ->
                                                m.getRole() == MsgRole.USER
                                                        && m.getTextContent()
                                                                .contains("context-marker-317")));
            }
        }
    }

    private HarnessAgent.Builder declaredHarness(String name, Model model) {
        return HarnessAgent.builder()
                .name(name)
                .model(model)
                .stateStore(new InMemoryAgentStateStore())
                .workspace(directory.resolve(name))
                .permissionContext(
                        PermissionContextState.builder().mode(PermissionMode.BYPASS).build());
    }

    @Test
    void detachedJobReturnsAReceiptBeforeWorkAndWakesTheAwaitingReplacement() {
        var calls = new AtomicInteger();
        var jobId = new AtomicReference<String>();
        var model =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "async-job-parent";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        assertTrue(
                                tools.stream()
                                        .noneMatch(t -> t.getName().equals("wait_async_results")));
                        assertTrue(
                                tools.stream()
                                        .anyMatch(
                                                t ->
                                                        t.getName()
                                                                .equals(
                                                                        DelegatedJobExecutor
                                                                                .UPDATE)));
                        return switch (calls.getAndIncrement()) {
                            case 0 ->
                                    jobCall(
                                            "start",
                                            DelegatedJobExecutor.START,
                                            Map.of(
                                                    "agent",
                                                    "researcher",
                                                    "task",
                                                    "child work",
                                                    "wake_on_completion",
                                                    true));
                            case 1 -> {
                                var receipt = jobResult(messages, "start");
                                assertEquals("ACCEPTED", receipt.path("status").asText());
                                jobId.set(receipt.required("jobId").asText());
                                yield jobCall(
                                        "read",
                                        DelegatedJobExecutor.GET,
                                        Map.of("jobId", jobId.get()));
                            }
                            case 2 -> {
                                assertEquals(
                                        "QUEUED",
                                        jobResult(messages, "read").path("status").asText());
                                yield jobCall(
                                        "await",
                                        DelegatedJobExecutor.AWAIT,
                                        Map.of("jobId", jobId.get(), "timeoutMillis", 60000));
                            }
                            case 3 -> {
                                assertTrue(
                                        messages.stream()
                                                .noneMatch(
                                                        m -> m.getId().startsWith("background:")));
                                var completed = jobResult(messages, "await");
                                assertEquals(jobId.get(), completed.path("jobId").asText());
                                assertEquals("SUCCEEDED", completed.path("status").asText());
                                assertEquals(
                                        "done",
                                        completed
                                                .path("output")
                                                .path("content")
                                                .get(0)
                                                .path("text")
                                                .asText());
                                yield Flux.just(
                                        ChatResponse.builder()
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("joined")
                                                                        .build()))
                                                .build());
                            }
                            default ->
                                    Flux.error(
                                            new AssertionError(
                                                    "Unexpected model call after job recovery"));
                        };
                    }
                };
        var childModel = new ScriptedModel(false);
        var child = adapter(childModel, PermissionMode.BYPASS, Map.of());
        var thread = new ThreadKey(key, "main");
        var scheduler = mock(TurnScheduler.class);
        try (var backend =
                LocalBackend.open(directory.resolve("job-recovery")).withWakeups(scheduler)) {
            var jobs =
                    new DurableSubagentTools(
                            backend,
                            "jobs",
                            true,
                            List.of(
                                    new DurableSubagentTools.Child(
                                            "researcher",
                                            "Research the delegated task",
                                            new ThreadBinding(
                                                    "child",
                                                    "v1",
                                                    AgentScopeCheckpointCodec.STATE_VERSION))));
            var parent =
                    AgentScopeAdapter.forHarness(
                            binding ->
                                    HarnessAgent.builder()
                                            .name("job-parent")
                                            .stateStore(new InMemoryAgentStateStore())
                                            .workspace(directory.resolve("job-workspace"))
                                            .abstractFilesystem(
                                                    new RemoteFilesystem(
                                                            binding.workspace(),
                                                            List.of("workspace")))
                                            .model(model)
                                            .permissionContext(
                                                    PermissionContextState.builder()
                                                            .mode(PermissionMode.BYPASS)
                                                            .build()),
                            jobs.bindings());
            var runtime =
                    DurableRuntime.builder()
                            .backend(backend)
                            .harness("parent", "v1", parent)
                            .harness("child", "v1", child)
                            .executor("jobs", jobs.executor())
                            .releaseDelay(Duration.ZERO);
            String turnId;
            try (var first = runtime.build()) {
                var turn = first.createSession(key, "parent").submit("job", "start work");
                turnId = turn.turnId();
                for (int i = 0; i < 4; i++) {
                    first.tick(thread);
                    assertNull(first.lastFailure(thread));
                }
                assertEquals(TurnStatus.WAITING, turn.status().status());
                var pending = turn.getToolCall("await");
                assertEquals(ToolExecutionStatus.RUNNING, pending.status());
                var wait =
                        turn.progress().blockers().stream()
                                .filter(blocker -> jobId.get().equals(blocker.targetId()))
                                .findFirst()
                                .orElseThrow();
                assertTrue(wait.readyAt() > pending.updatedAt());
                assertEquals(3, calls.get());
                assertTrue(childModel.inputs.isEmpty());
                assertTrue(backend.pendingDispatch(thread).isEmpty());
                assertTrue(backend.dispatchSchedule(thread).orElseThrow().delayMillis() > 30000);
            }
            var view = backend.job(thread, jobId.get());
            try (var replacement = runtime.build()) {
                clearInvocations(scheduler);
                replacement.tick(view.child().thread());
                assertNull(replacement.lastFailure(view.child().thread()));
                assertTrue(backend.pendingDispatch(thread).isPresent());
                verify(scheduler)
                        .changed(
                                any(SessionBackend.class), eq(thread), any(DispatchSchedule.class));
                replacement.tick(thread);
                assertNull(replacement.lastFailure(thread));
                var turn = replacement.getSession(key).getTurn(turnId);
                assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
                assertTrue(turn.getToolCall("await").applied());
                assertTrue(backend.pendingDispatch(thread).isEmpty());
            }
            assertEquals(1, backend.jobs(thread, null, null, 10).items().size());
            assertEquals(1, childModel.inputs.size());
            assertEquals(4, calls.get());
        }
    }

    @ParameterizedTest
    @CsvSource({
        "true, true, true",
        "true, false, false",
        "false, true, false",
        "cancel, true, true",
        "omit, true, false",
        "cancel-user, true, true",
        "user-next, true, true"
    })
    void detachedJobCompletionPolicyReachesTheParentModel(
            String policy, boolean hostAllowsWakeup, boolean shouldWake) {
        var calls = new AtomicInteger();
        var jobId = new AtomicReference<String>();
        var delivered = new AtomicReference<List<Msg>>();
        var model =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "detached-completion";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        int call = calls.getAndIncrement();
                        if (call == 0) {
                            boolean wake =
                                    policy.startsWith("cancel")
                                            || policy.equals("user-next")
                                            || Boolean.parseBoolean(policy);
                            return jobCall(
                                    "start",
                                    DelegatedJobExecutor.START,
                                    policy.equals("omit")
                                            ? Map.of("prompt", "child task")
                                            : Map.of(
                                                    "prompt",
                                                    "child task",
                                                    "wake_on_completion",
                                                    wake));
                        }
                        if (call == 1)
                            jobId.set(jobResult(messages, "start").required("jobId").asText());
                        else delivered.set(messages);
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("parent reply")
                                                                .build()))
                                        .build());
                    }
                };
        var parent =
                AgentScopeAdapter.forReAct(
                        binding -> {
                            var toolkit = new Toolkit();
                            toolkit.registerSchema(
                                    ToolSchema.builder()
                                            .name(DelegatedJobExecutor.START)
                                            .description("dispatch child")
                                            .parameters(Map.of("type", "object"))
                                            .build());
                            return ReActAgent.builder()
                                    .name("job-parent")
                                    .model(model)
                                    .toolkit(toolkit)
                                    .permissionContext(
                                            PermissionContextState.builder()
                                                    .mode(PermissionMode.BYPASS)
                                                    .build());
                        },
                        Map.of(DelegatedJobExecutor.START, "jobs"));
        String childReply = "done " + "long output ".repeat(256);
        var child =
                adapter(
                        new Model() {
                            @Override
                            public String getModelName() {
                                return "large-child-result";
                            }

                            @Override
                            public Flux<ChatResponse> stream(
                                    List<Msg> messages,
                                    List<ToolSchema> tools,
                                    GenerateOptions options) {
                                return Flux.just(
                                        ChatResponse.builder()
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text(childReply)
                                                                        .build()))
                                                .build());
                            }
                        },
                        PermissionMode.BYPASS,
                        Map.of());
        var thread = new ThreadKey(key, "main");
        try (var backend = LocalBackend.open(directory.resolve("job-completion-policy"))) {
            java.util.function.Function<ExecutionRequest, DelegationTarget> target =
                    request ->
                            new DelegationTarget(
                                    new ThreadSpec(
                                            DelegationExecutor.childThread(request),
                                            new ThreadBinding(
                                                    "child",
                                                    "v1",
                                                    AgentScopeCheckpointCodec.STATE_VERSION)),
                                    request.call().arguments().path("prompt"));
            var jobs = new DelegatedJobExecutor(backend, target, hostAllowsWakeup);
            try (var runtime =
                    DurableRuntime.builder()
                            .backend(backend)
                            .harness("parent", "v1", parent)
                            .harness("child", "v1", child)
                            .executor("jobs", jobs)
                            .releaseDelay(Duration.ZERO)
                            .build()) {
                var session = runtime.createSession(key, "parent");
                var source = session.submit("start", "start work");
                for (int index = 0; index < 6 && !source.status().status().terminal(); index++) {
                    runtime.tick(thread);
                    assertNull(runtime.lastFailure(thread));
                }
                assertEquals(TurnStatus.SUCCEEDED, source.status().status());
                var job = backend.job(thread, jobId.get());
                assertEquals(TurnStatus.QUEUED, job.status());
                boolean userContinues = policy.equals("user-next");
                if (userContinues) {
                    var childLease =
                            backend.claim(job.child().thread(), "child", Duration.ofSeconds(30))
                                    .orElseThrow();
                    var next = session.submit("user-next", "another question");
                    runtime.tick(thread);
                    assertNull(runtime.lastFailure(thread));
                    assertEquals(TurnStatus.SUCCEEDED, next.status().status());
                    assertEquals(TurnStatus.RUNNING, backend.job(thread, jobId.get()).status());
                    backend.release(childLease, Duration.ZERO);
                }
                var queuedUser =
                        policy.equals("cancel-user")
                                ? session.submit("queued", "user input")
                                : null;
                runtime.tick(job.child().thread());
                assertNull(runtime.lastFailure(job.child().thread()));
                var finishedJob = backend.job(thread, jobId.get());
                assertEquals(TurnStatus.SUCCEEDED, finishedJob.status());
                assertEquals(
                        childReply,
                        finishedJob.output().path("content").get(0).path("text").asText());
                if (queuedUser != null) {
                    assertEquals(
                            queuedUser.turnId(),
                            backend.pendingDispatch(thread).orElseThrow().turnId());
                    queuedUser.cancel("cancel-queued-user-turn");
                    assertEquals(TurnStatus.CANCELLED, queuedUser.status().status());
                }
                assertEquals(shouldWake, backend.pendingDispatch(thread).isPresent());
                boolean cancelWakeup = policy.equals("cancel");
                if (cancelWakeup) {
                    String wakeup = backend.pendingDispatch(thread).orElseThrow().turnId();
                    backend.cancel(thread, wakeup, "cancel-automatic-turn");
                    assertEquals(TurnStatus.CANCELLED, session.getTurn(wakeup).status().status());
                    assertTrue(backend.pendingDispatch(thread).isEmpty());
                }
                String nextTurn =
                        shouldWake && !cancelWakeup
                                ? backend.pendingDispatch(thread).orElseThrow().turnId()
                                : session.submit("manual", "continue").turnId();
                boolean automatic = shouldWake && !cancelWakeup;
                if (automatic) {
                    assertNull(session.getTurn(nextTurn).status().inputMessageId());
                    var events = session.getTurn(nextTurn).listEvents(null, 200).events();
                    assertTrue(
                            events.stream()
                                    .anyMatch(
                                            event ->
                                                    event.type().equals("turn.queued")
                                                            && "background"
                                                                    .equals(
                                                                            event.data()
                                                                                    .path("source")
                                                                                    .asText())));
                    assertTrue(
                            events.stream()
                                    .noneMatch(event -> event.type().equals("message.completed")));
                }
                runtime.tick(thread);
                assertNull(runtime.lastFailure(thread));
                assertEquals(TurnStatus.SUCCEEDED, session.getTurn(nextTurn).status().status());
                assertEquals(userContinues ? 4 : 3, calls.get());
                var notices =
                        delivered.get().stream()
                                .filter(message -> message.getId().startsWith("background:"))
                                .toList();
                assertEquals(1, notices.size());
                assertTrue(notices.get(0).getTextContent().contains("done"));
                assertTrue(notices.get(0).getTextContent().contains("…"));
                assertFalse(notices.get(0).getTextContent().contains(childReply));
                assertEquals(true, notices.get(0).getMetadata().get(Msg.METADATA_SYNTHETIC));
                assertTrue(notices.get(0).getMetadata().containsKey("backgroundCompletion"));
                assertTrue(
                        delivered.get().stream()
                                .noneMatch(
                                        message ->
                                                message.getTextContent()
                                                        .startsWith("Automated wakeup")));
                assertTrue(backend.pendingDispatch(thread).isEmpty());
            }
        }
    }

    private static Flux<ChatResponse> jobCall(
            String id, String name, Map<String, Object> arguments) {
        return Flux.just(
                ChatResponse.builder()
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id(id)
                                                .name(name)
                                                .input(arguments)
                                                .build()))
                        .build());
    }

    private static JsonNode jobResult(List<Msg> messages, String id) {
        var block =
                messages.stream()
                        .flatMap(
                                message -> message.getContentBlocks(ToolResultBlock.class).stream())
                        .filter(result -> id.equals(result.getId()))
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.SUCCESS, block.getState());
        return DurableJson.parse(
                assertInstanceOf(TextBlock.class, block.getOutput().get(0)).getText());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void drainingBrainHandsOffAtTheNextDurableBoundaryWithoutPausingTheTurn(boolean cancel)
            throws Exception {
        var reasoningStarted = new CountDownLatch(1);
        var firstResponse = Sinks.<ChatResponse>one();
        var model =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "drain-fixture";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        reasoningStarted.countDown();
                        return firstResponse.asMono().flux();
                    }
                };
        var thread = new ThreadKey(key, "main");
        try (var backend = LocalBackend.open(directory.resolve("drained-brain"))) {
            String turnId;
            try (var first =
                    runtime(
                            backend,
                            adapter(model, PermissionMode.BYPASS, Map.of("job", "jobs")),
                            null)) {
                var turn = first.createSession(key, "agent").submit("start", "run a job");
                turnId = turn.turnId();
                first.start();
                assertTrue(reasoningStarted.await(30, TimeUnit.SECONDS));
                assertFalse(first.drain(Duration.ZERO));
                assertEquals(
                        Sinks.EmitResult.OK,
                        firstResponse.tryEmitValue(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        ToolUseBlock.builder()
                                                                .id("call-1")
                                                                .name("job")
                                                                .input(Map.of("value", 7))
                                                                .build()))
                                        .build()));
                assertTrue(first.drain(TURN_DEADLINE));
                assertNull(first.lastFailure(thread));
                assertEquals(TurnStatus.RUNNING, turn.status().status());
                assertTrue(turn.pendingInteractions().isEmpty());
                assertEquals(RunStatus.STOPPED, turn.listRuns(null, 10).items().get(0).status());
            }
            var next = new ScriptedModel(false);
            try (var replacement =
                    runtime(
                            backend,
                            adapter(next, PermissionMode.BYPASS, Map.of("job", "jobs")),
                            null)) {
                var turn = replacement.getSession(key).getTurn(turnId);
                if (cancel) turn.cancel("cancel-before-dispatch");
                replacement.tick(thread);
                assertNull(replacement.lastFailure(thread));
                assertTrue(next.inputs.isEmpty());
                if (cancel) {
                    assertEquals(TurnStatus.CANCELLED, turn.status().status());
                    assertTrue(turn.pendingInteractions().isEmpty());
                    var following = replacement.getSession(key).submit("following", "continue");
                    replacement.tick(thread);
                    assertNull(replacement.lastFailure(thread));
                    assertEquals(TurnStatus.SUCCEEDED, following.status().status());
                    assertEquals(
                            ToolExecutionStatus.CANCELLED, turn.getToolCall("call-1").status());
                    assertNull(turn.getToolCall("call-1").executionId());
                    assertEquals(1, next.inputs.size());
                } else {
                    assertEquals(TurnStatus.WAITING, turn.status().status());
                    assertEquals(1, turn.pendingInteractions().size());
                }
            }
        }
    }

    @Test
    void mixedApprovalAndHandsCompletionJoinInTheOriginalModelOrderAfterTakeover() {
        var inputs = new ArrayList<List<Msg>>();
        var submitted = new ArrayList<ExecutionRequest>();
        Executor executor =
                new Executor() {
                    @Override
                    public Capabilities capabilities() {
                        return new Capabilities(true, true, false);
                    }

                    @Override
                    public ExecutionResult startExecution(ExecutionRequest request) {
                        submitted.add(request);
                        return query(request, request.executionId());
                    }

                    @Override
                    public ExecutionResult query(ExecutionRequest request, String handle) {
                        return new ExecutionResult(ExecutionState.RUNNING, handle, null, null);
                    }

                    @Override
                    public ExecutionResult cancel(ExecutionRequest request, String handle) {
                        throw new AssertionError("This batch was not cancelled");
                    }
                };
        var model =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "batch-fixture";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        inputs.add(List.copyOf(messages));
                        if (inputs.size() > 1) {
                            return Flux.just(
                                    ChatResponse.builder()
                                            .content(
                                                    List.of(
                                                            TextBlock.builder()
                                                                    .text("done")
                                                                    .build()))
                                            .build());
                        }
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of("a", "b", "c").stream()
                                                        .<ContentBlock>map(
                                                                id ->
                                                                        ToolUseBlock.builder()
                                                                                .id(id)
                                                                                .name("job")
                                                                                .input(
                                                                                        Map.of(
                                                                                                "value",
                                                                                                id
                                                                                                                .charAt(
                                                                                                                        0)
                                                                                                        - 'a'))
                                                                                .build())
                                                        .toList())
                                        .build());
                    }
                };
        var adapter = adapter(model, PermissionMode.DEFAULT, Map.of("job", "jobs"));
        var thread = new ThreadKey(key, "main");
        try (var backend = LocalBackend.open(directory.resolve("mixed-batch"))) {
            String turnId;
            try (var first = runtime(backend, adapter, executor)) {
                var turn = first.createSession(key, "agent").submit("start", "run three jobs");
                turnId = turn.turnId();
                first.tick(thread);
                assertNull(first.lastFailure(thread));
                var pending =
                        turn.pendingInteractions().stream()
                                .collect(
                                        Collectors.toMap(
                                                interaction ->
                                                        interaction
                                                                .call()
                                                                .path("arguments")
                                                                .path("value")
                                                                .asInt(),
                                                interaction -> interaction.id()));
                assertEquals(Set.of(0, 1, 2), pending.keySet());
                var awaiting = turn.getToolCall("b");
                assertEquals(ToolExecutionStatus.WAITING, awaiting.status());
                assertEquals("confirmation", awaiting.reason());
                assertNull(awaiting.executionId());
                assertFalse(awaiting.applied());
                turn.respond("allow-c", pending.get(2), true);
                turn.respond("deny-b", pending.get(1), false);
                assertEquals(
                        List.of(pending.get(0)),
                        turn.answerableInteractions().stream().map(i -> i.id()).toList());
                first.tick(thread);
                assertNull(first.lastFailure(thread));
                assertEquals(TurnStatus.WAITING, turn.status().status());
                assertTrue(
                        backend.events(key, null, 500).events().stream()
                                .noneMatch(event -> event.data().has("executionId")));
                assertTrue(submitted.isEmpty());
                turn.respond("allow-a", pending.get(0), true);
            }
            try (var second = runtime(backend, adapter, executor)) {
                second.tick(thread);
                second.tick(thread);
                assertNull(second.lastFailure(thread));
                assertEquals(
                        TurnStatus.WAITING,
                        second.getSession(key).getTurn(turnId).status().status());
            }
            var tools =
                    submitted.stream()
                            .collect(
                                    Collectors.toMap(
                                            request -> request.call().callId(),
                                            request -> request));
            assertEquals(Set.of("a", "c"), tools.keySet());
            assertEquals(0, tools.get("a").call().arguments().path("value").asInt());
            assertEquals(2, tools.get("c").call().arguments().path("value").asInt());
            String a = tools.get("a").executionId();
            String c = tools.get("c").executionId();
            backend.acceptResult(
                    thread,
                    c,
                    new ExecutionResult(ExecutionState.FAILED, c, null, "tool c failed"));
            try (var replacement = runtime(backend, adapter, executor)) {
                var turn = replacement.getSession(key).getTurn(turnId);
                replacement.tick(thread);
                assertNull(replacement.lastFailure(thread));
                assertEquals(TurnStatus.WAITING, turn.status().status());
                assertFalse(backend.execution(thread, c).applied());
                assertEquals(1, inputs.size());
                backend.acceptResult(
                        thread,
                        a,
                        new ExecutionResult(
                                ExecutionState.SUCCEEDED, a, DurableJson.value("output a"), null));
                replacement.tick(thread);
                assertNull(replacement.lastFailure(thread));
                assertEquals(TurnStatus.SUCCEEDED, turn.status().status());
                var denied = turn.getToolCall("b");
                assertEquals(ToolExecutionStatus.DENIED, denied.status());
                assertTrue(denied.applied());
                assertNull(denied.executionId());
                assertNotNull(denied.appliedAt());
                var completed = turn.getToolExecution(a);
                assertEquals(completed, turn.getToolCall("a"));
                assertEquals(ToolExecutionStatus.SUCCEEDED, completed.status());
                assertTrue(completed.applied());
                assertNotNull(completed.origin());
                assertNotNull(completed.appliedAt());
                replacement.tick(thread);
            }
            assertEquals(2, inputs.size());
            assertEquals(2, submitted.size());
            var messages =
                    inputs.get(1).stream()
                            .filter(message -> message.hasContentBlocks(ToolResultBlock.class))
                            .toList();
            var ordered =
                    messages.stream()
                            .flatMap(
                                    message ->
                                            message
                                                    .getContentBlocks(ToolResultBlock.class)
                                                    .stream())
                            .toList();
            assertEquals(
                    List.of("a", "b", "c"), ordered.stream().map(ToolResultBlock::getId).toList());
            assertEquals(1, messages.size());
            assertEquals(
                    List.of(ToolResultState.SUCCESS, ToolResultState.DENIED, ToolResultState.ERROR),
                    ordered.stream().map(ToolResultBlock::getState).toList());
            assertNotNull(backend.execution(thread, a).appliedAt());
            assertNotNull(backend.execution(thread, c).appliedAt());
            assertEquals(
                    List.of(a, c).stream().sorted().toList(),
                    backend.events(key, null, 500).events().stream()
                            .filter(event -> event.type().equals("tool.result.applied"))
                            .map(event -> event.data().path("executionId").asText())
                            .sorted()
                            .toList());
        }
    }

    @Test
    void hooksFreezeApprovedArgumentsAndReuseNormalizedHandsResultsAfterTakeover() {
        var policyCalls = new AtomicInteger();
        var normalizationCalls = new AtomicInteger();
        var failure = new AtomicBoolean();
        var model = new ScriptedModel(true);
        var adapter =
                adapter(model, PermissionMode.BYPASS, Map.of("job", "jobs"))
                        .withToolHooks(
                                new AgentScopeToolHooks(
                                        "policy-v1",
                                        Duration.ofSeconds(1),
                                        List.of(
                                                input -> {
                                                    policyCalls.incrementAndGet();
                                                    return new AgentScopeToolHooks.Decision(
                                                            AgentScopeToolHooks.Effect.CONFIRM,
                                                            DurableJson.value(Map.of("value", 9)));
                                                }),
                                        List.of(
                                                input -> {
                                                    normalizationCalls.incrementAndGet();
                                                    return List.of(
                                                            TextBlock.builder()
                                                                    .text("normalized output")
                                                                    .build());
                                                })));
        var thread = new ThreadKey(key, "main");
        try (var backend = LocalBackend.open(directory.resolve("hook-recovery"))) {
            String turnId;
            try (var first = runtime(backend, adapter, null)) {
                var turn = first.createSession(key, "agent").submit("initial", "run job");
                turnId = turn.turnId();
                first.tick(thread);
                assertEquals(TurnStatus.WAITING, turn.status().status());
                var pending = turn.pendingInteractions().get(0);
                assertEquals(9, pending.call().path("arguments").path("value").asInt());
            }
            try (var second = runtime(backend, adapter, null)) {
                var turn = second.getSession(key).getTurn(turnId);
                turn.respond("allow", turn.pendingInteractions().get(0).id(), true);
                second.tick(thread);
                assertEquals(TurnStatus.WAITING, turn.status().status());
            }
            var lease =
                    backend.claim(thread, "hands-fixture", Duration.ofSeconds(10)).orElseThrow();
            var tool = backend.frame(lease).tools().get(0);
            String execution = tool.request().executionId();
            assertEquals(9, tool.request().call().arguments().path("value").asInt());
            backend.beginDispatch(lease, execution);
            backend.acceptResult(
                    thread,
                    execution,
                    new ExecutionResult(
                            ExecutionState.SUCCEEDED,
                            "provider-handle",
                            DurableJson.value("provider output"),
                            null));
            backend.release(lease, Duration.ZERO);

            var interrupted = spy(backend);
            doAnswer(
                            invocation -> {
                                Commit command = invocation.getArgument(1);
                                if (command.journal() != null
                                        && command.journal().entries().stream()
                                                .anyMatch(
                                                        event ->
                                                                "run/start"
                                                                        .equals(
                                                                                event.path("type")
                                                                                        .asText()))) {
                                    failure.set(true);
                                    throw new DurableException(
                                            DurableException.Code.UNAVAILABLE,
                                            "Stop before applying result");
                                }
                                return invocation.callRealMethod();
                            })
                    .when(interrupted)
                    .commit(any(), any());
            try (var third = runtime(interrupted, adapter, null)) {
                third.tick(thread);
                assertTrue(failure.get());
                assertEquals(1, normalizationCalls.get());
                assertFalse(backend.execution(thread, execution).applied());
            }

            try (var replacement = runtime(backend, adapter, null)) {
                replacement.start();
                var finished =
                        replacement
                                .getSession(key)
                                .getTurn(turnId)
                                .await(TURN_DEADLINE)
                                .toCompletableFuture()
                                .join();
                assertEquals(TurnStatus.SUCCEEDED, finished.status(), finished.error());
            }
            assertEquals(1, policyCalls.get());
            assertEquals(1, normalizationCalls.get());
            var state = backend.execution(thread, execution);
            assertTrue(state.applied());
            assertEquals("provider output", state.result().result().asText());
            var outputInModel =
                    model.inputs.get(model.inputs.size() - 1).stream()
                            .flatMap(
                                    message ->
                                            message
                                                    .getContentBlocks(ToolResultBlock.class)
                                                    .stream())
                            .flatMap(result -> result.getOutput().stream())
                            .filter(TextBlock.class::isInstance)
                            .map(TextBlock.class::cast)
                            .map(TextBlock::getText)
                            .toList();
            assertEquals(List.of("normalized output"), outputInModel);
        }
    }

    @Test
    void localToolResultReusesItsNormalizationAfterTheCheckpointFails() {
        var calls = new AtomicInteger();
        var normalizations = new AtomicInteger();
        var recorded = new AtomicBoolean();
        var stopped = new AtomicBoolean();
        var thread = new ThreadKey(key, "main");
        var model = new ScriptedModel(true);
        var adapter =
                AgentScopeAdapter.forReAct(
                                binding -> {
                                    var toolkit = new Toolkit();
                                    toolkit.registerAgentTool(
                                            new ToolBase(
                                                    ToolBase.builder()
                                                            .name("job")
                                                            .description("Local fixture")
                                                            .inputSchema(
                                                                    Map.of("type", "object"))) {
                                                @Override
                                                public Mono<ToolResultBlock> callAsync(
                                                        ToolCallParam param) {
                                                    calls.incrementAndGet();
                                                    return Mono.just(ToolResultBlock.text("raw"));
                                                }
                                            });
                                    return ReActAgent.builder()
                                            .name("local-result-hook")
                                            .model(model)
                                            .toolkit(toolkit)
                                            .permissionContext(
                                                    PermissionContextState.builder()
                                                            .mode(PermissionMode.BYPASS)
                                                            .build());
                                },
                                Map.of())
                        .withToolHooks(
                                new AgentScopeToolHooks(
                                        "result-v1",
                                        Duration.ofSeconds(1),
                                        List.of(),
                                        List.of(
                                                input -> {
                                                    normalizations.incrementAndGet();
                                                    return List.of(
                                                            TextBlock.builder()
                                                                    .text("normalized")
                                                                    .build());
                                                })));
        try (var storage = LocalBackend.open(directory.resolve("local-hook-recovery"))) {
            var interrupt = spy(storage);
            doAnswer(
                            invocation -> {
                                Commit command = invocation.getArgument(1);
                                if (command.journal() != null && recorded.get()) {
                                    stopped.set(true);
                                    throw new DurableException(
                                            DurableException.Code.UNAVAILABLE,
                                            "Stop after the result normalization receipt");
                                }
                                Object receipt = invocation.callRealMethod();
                                if (command.journal() != null
                                        && command.journal().entries().stream()
                                                .anyMatch(
                                                        event ->
                                                                "durable/tool_normalized"
                                                                        .equals(
                                                                                event.path("type")
                                                                                        .asText())))
                                    recorded.set(true);
                                return receipt;
                            })
                    .when(interrupt)
                    .commit(any(), any());
            String turnId;
            try (var first = runtime(interrupt, adapter, null)) {
                var turn = first.createSession(key, "agent").submit("initial", "run job");
                turnId = turn.turnId();
                first.tick(thread);
                assertTrue(stopped.get());
                assertFalse(turn.status().status().terminal());
            }
            try (var second = runtime(storage, adapter, null)) {
                second.start();
                var turn =
                        second.getSession(key)
                                .getTurn(turnId)
                                .await(TURN_DEADLINE)
                                .toCompletableFuture()
                                .join();
                assertEquals(TurnStatus.SUCCEEDED, turn.status(), turn.error());
            }
            assertEquals(1, calls.get());
            assertEquals(1, normalizations.get());
            var modelResults =
                    model.inputs.get(model.inputs.size() - 1).stream()
                            .flatMap(
                                    message ->
                                            message
                                                    .getContentBlocks(ToolResultBlock.class)
                                                    .stream())
                            .flatMap(result -> result.getOutput().stream())
                            .filter(TextBlock.class::isInstance)
                            .map(TextBlock.class::cast)
                            .map(TextBlock::getText)
                            .toList();
            assertEquals(List.of("normalized"), modelResults);
        }
    }

    @Test
    void allowingToolInHookStillRequiresTheNativeConfirmation() {
        var model = new ScriptedModel(true);
        var adapter =
                adapter(model, PermissionMode.DEFAULT, Map.of())
                        .withToolHooks(
                                new AgentScopeToolHooks(
                                        "policy-v1",
                                        Duration.ofSeconds(1),
                                        List.of(input -> AgentScopeToolHooks.Decision.allow()),
                                        List.of()));
        try (var backend = LocalBackend.open(directory.resolve("hook-native-permission"));
                var runtime = runtime(backend, adapter, null)) {
            var turn = runtime.createSession(key, "agent").submit("initial", "run job");
            runtime.tick(new ThreadKey(key, "main"));
            assertEquals(TurnStatus.WAITING, turn.status().status());
            assertEquals("confirmation", turn.pendingInteractions().get(0).kind());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"unknown", "write", "read", "deny"})
    void routedMcpUsesFrozenPermissionsBeforeDispatch(String mode) {
        boolean readOnly = mode.equals("read") || mode.equals("deny");
        var descriptor =
                DurableJson.value(
                        Map.of(
                                "name",
                                "remote_job",
                                "annotations",
                                mode.equals("unknown")
                                        ? Map.of()
                                        : Map.of("readOnlyHint", readOnly)));
        var binding =
                new ToolBinding(
                        "job",
                        "1",
                        "jobs",
                        DurableJson.value(
                                Map.of(
                                        "name",
                                        "job",
                                        "description",
                                        "External",
                                        "parameters",
                                        Map.of("type", "object"))),
                        DurableJson.value(
                                Map.of(
                                        "server",
                                        Map.of(),
                                        "tool",
                                        "remote_job",
                                        "descriptor",
                                        descriptor)));
        var policy = PermissionContextState.builder();
        if (mode.equals("deny"))
            policy.addDenyRule(
                    "job", new PermissionRule("job", null, PermissionBehavior.DENY, "test"));
        var model = new ScriptedModel(true);
        var adapter =
                AgentScopeAdapter.forReAct(
                        invocation ->
                                ReActAgent.builder()
                                        .name("routed")
                                        .model(model)
                                        .permissionContext(policy.build()),
                        List.of(binding));
        var executor = mock(Executor.class);
        doReturn(new Executor.Capabilities(true, true, true)).when(executor).capabilities();
        var starts = new AtomicInteger();
        doAnswer(
                        invocation -> {
                            ExecutionRequest request = invocation.getArgument(0);
                            binding.verify(request);
                            starts.incrementAndGet();
                            return new ExecutionResult(
                                    ExecutionState.SUCCEEDED,
                                    request.executionId(),
                                    DurableJson.value("done"),
                                    null);
                        })
                .when(executor)
                .startExecution(any());
        var thread = new ThreadKey(key, "main");
        try (var storage = LocalBackend.open(directory.resolve("mcp"))) {
            String turnId;
            try (var host = runtime(storage, adapter, executor)) {
                var turn = host.createSession(key, "agent").submit("request", "run");
                turnId = turn.turnId();
                host.tick(thread);
                assertNull(host.lastFailure(thread));
                if (!readOnly) {
                    assertEquals(0, starts.get());
                    var pending = turn.pendingInteractions().get(0);
                    assertEquals("confirmation", pending.kind());
                    turn.respond("approve", pending.id(), true);
                } else
                    assertTrue(
                            turn.pendingInteractions().stream()
                                    .noneMatch(i -> "confirmation".equals(i.kind())));
            }
            try (var host = runtime(storage, adapter, executor)) {
                host.start();
                var result =
                        host.getSession(key)
                                .getTurn(turnId)
                                .await(Duration.ofSeconds(10))
                                .toCompletableFuture()
                                .join();
                assertEquals(TurnStatus.SUCCEEDED, result.status(), result.error());
                assertEquals(mode.equals("deny") ? 0 : 1, starts.get());
            }
        }
    }

    @Test
    void confirmationIsDurableAndDoesNotBypassNativePermissions() throws Exception {
        var backend =
                new TransactionalSessionBackend(
                        JdbcRecordStore.sqlite(directory.resolve("permission.db")));
        var model = new ScriptedModel(true);
        try (var runtime =
                runtime(backend, adapter(model, PermissionMode.DEFAULT, Map.of()), null)) {
            runtime.createSession(key, "agent").mainThread().view().definition();
            var turn = runtime.getSession(key).submit("one", "run job");
            runtime.tick(new ThreadKey(key, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertEquals(
                    TurnStatus.WAITING,
                    backend.turn(new ThreadKey(key, "main"), turn.turnId()).status());
            assertEquals(
                    "interaction:call-1",
                    backend.turn(new ThreadKey(key, "main"), turn.turnId()).waiting().key());
            String interactionId = DurableJson.hash(List.of(turn.turnId(), "call-1"));
            var pending =
                    backend.snapshot(key).projection().path("interactions").path(interactionId);
            assertEquals("pending", pending.path("status").asText());
            assertEquals("confirmation", pending.path("kind").asText());
            assertEquals("job", pending.path("call").path("name").asText());
            assertFalse(pending.path("automatic").asBoolean());

            var source = runtime.getSession(key).mainThread();
            var waiting = source.checkpointHistory(0, 100);
            assertFalse(waiting.isEmpty());
            assertTrue(
                    waiting.stream()
                            .allMatch(
                                    item -> item.eligibility() == CheckpointEligibility.UNSETTLED));
            long unfinished = Long.parseLong(waiting.get(waiting.size() - 1).metadata().position());
            assertEquals(
                    DurableException.Code.CONFLICT,
                    assertThrows(
                                    DurableException.class,
                                    () ->
                                            source.fork(
                                                    unfinished,
                                                    new ThreadKey(key, "early"),
                                                    "early-fork"))
                            .code());
            var approval = runtime.getSession(key).getTurn(turn.turnId());
            var events = approval.listEvents(null, 200).events();
            var request =
                    events.stream()
                            .filter(event -> event.type().equals("interaction.requested"))
                            .findFirst()
                            .orElseThrow();
            var ended =
                    events.stream()
                            .filter(event -> event.type().equals("run.ended"))
                            .findFirst()
                            .orElseThrow();
            assertEquals(request.runId(), ended.runId());
            assertTrue(events.indexOf(request) < events.indexOf(ended));
            assertEquals(1, ended.data().path("interrupts").size());
            assertEquals(pending, ended.data().path("interrupts").get(0));
            var interaction = approval.pendingInteractions().get(0);
            approval.steer("focus", "use the blue notebook");
            approval.inject("drop-context", DurableMessages.Input.text("discard this"));
            approval.withdraw("withdraw-context", "drop-context");
            approval.pause("pause-approval");
            assertEquals(TurnStatus.PAUSED, approval.status().status());
            assertEquals(List.of(interaction), turn.answerableInteractions());
            approval.respond("first-response", interaction.id(), true);
            assertEquals(List.of(interaction), turn.pendingInteractions());
            assertTrue(turn.answerableInteractions().isEmpty());
            assertEquals(
                    DurableException.Code.CONFLICT,
                    assertThrows(
                                    DurableException.class,
                                    () -> turn.respond("second-response", interaction.id(), false))
                            .code());
            approval.withdraw("withdraw-answer", "first-response");
            assertEquals(List.of(interaction), turn.answerableInteractions());
            approval.respond("approval", interaction.id(), false);
            assertTrue(turn.answerableInteractions().isEmpty());
            approval.resume("resume-approval", approval.status().revision());
            assertEquals(
                    "accepted",
                    backend.snapshot(key)
                            .projection()
                            .path("signals")
                            .path(DurableJson.hash(List.of(turn.turnId(), "approval")))
                            .path("status")
                            .asText());
            runtime.tick(new ThreadKey(key, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertTrue(backend.turn(new ThreadKey(key, "main"), turn.turnId()).status().terminal());
            assertEquals(
                    ended,
                    approval.listEvents(null, 200).events().stream()
                            .filter(event -> event.eventId().equals(ended.eventId()))
                            .findFirst()
                            .orElseThrow());
            assertEquals(
                    "resolved",
                    backend.snapshot(key)
                            .projection()
                            .path("interactions")
                            .path(interactionId)
                            .path("status")
                            .asText());
            assertTrue(
                    model.inputs.get(model.inputs.size() - 1).stream()
                            .anyMatch(m -> "use the blue notebook".equals(m.getTextContent())));
            assertTrue(
                    model.inputs.stream()
                            .flatMap(List::stream)
                            .noneMatch(m -> "discard this".equals(m.getTextContent())));
            backend.events(key, null, 1000)
                    .events()
                    .forEach(event -> DurableProtocol.validate("event", event));
            assertEquals(
                    "applied",
                    backend.snapshot(key)
                            .projection()
                            .path("signals")
                            .path(DurableJson.hash(List.of(turn.turnId(), "approval")))
                            .path("status")
                            .asText());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exhaustedRecoverySettlesOriginalToolAndClearsNativeStateForTheNextTurn(
            boolean rejectSettlement) throws Exception {
        var model = new ScriptedModel(true);
        var thread = new ThreadKey(key, "main");
        try (var backend = LocalBackend.open(directory.resolve("failed-settlement"))) {
            var rejecting = new AtomicBoolean(rejectSettlement);
            var observed = spy(backend);
            doAnswer(
                            invocation -> {
                                Commit commit = invocation.getArgument(1);
                                if (rejecting.get()
                                        && commit.status() == TurnStatus.FAILED
                                        && commit.journal() != null)
                                    throw new DurableException(
                                            DurableException.Code.UNAVAILABLE,
                                            "settlement transaction unavailable");
                                return invocation.callRealMethod();
                            })
                    .when(observed)
                    .commit(any(), any());
            String turnId;
            try (var runtime =
                    runtime(
                            observed,
                            adapter(model, PermissionMode.BYPASS, Map.of("job", "jobs")),
                            null)) {
                var turn = runtime.createSession(key, "agent").submit("first", "run job");
                turnId = turn.turnId();
                runtime.tick(thread);
                assertEquals(TurnStatus.WAITING, turn.status().status());
                var owner =
                        backend.claim(thread, "failed-host", Duration.ofSeconds(5)).orElseThrow();
                var execution = backend.frame(owner).tools().get(0).request().executionId();
                backend.beginDispatch(owner, execution);
                backend.acceptResult(
                        thread,
                        execution,
                        new ExecutionResult(
                                ExecutionState.SUCCEEDED,
                                null,
                                DurableJson.value("settled original output"),
                                null));
                backend.recordFailure(
                        owner,
                        new Failure(
                                false, "unrecoverable host failure", new RecoveryPolicy(0, 1, 1)));
                backend.release(owner, Duration.ZERO);
                runtime.tick(thread);
                if (rejectSettlement) {
                    assertEquals(TurnStatus.WAITING, turn.status().status());
                    assertFalse(turn.pendingInteractions().isEmpty());
                    assertFalse(backend.execution(thread, execution).applied());
                    assertEquals(1, turn.status().recovery().failures());
                    rejecting.set(false);
                    Thread.sleep(5);
                    runtime.tick(thread);
                } else assertNull(runtime.lastFailure(thread));
                assertEquals(TurnStatus.FAILED, turn.status().status());
                assertTrue(turn.pendingInteractions().isEmpty());
                assertTrue(backend.execution(thread, execution).applied());
                assertNull(
                        backend.execution(thread, execution).appliedAt(),
                        "Host settlement does not fabricate an Agent invocation");
                assertNotNull(backend.execution(thread, execution).request().call().origin());
                assertEquals(1, model.inputs.size());
                assertEquals(
                        1,
                        turn.listRuns(null, 10).items().size(),
                        "Settlement does not create an Agent invocation");
                assertEquals(
                        1,
                        backend.events(key, null, 1000).events().stream()
                                .filter(event -> event.type().equals("tool.result.applied"))
                                .count());
            }
            var nextModel = new ScriptedModel(false);
            try (var runtime =
                    runtime(backend, adapter(nextModel, PermissionMode.BYPASS, Map.of()), null)) {
                var next = runtime.getSession(key).submit("next", "continue conversation");
                runtime.tick(thread);
                assertNull(runtime.lastFailure(thread));
                assertEquals(TurnStatus.SUCCEEDED, next.status().status());
                var results =
                        nextModel.inputs.get(0).stream()
                                .flatMap(
                                        message ->
                                                message
                                                        .getContentBlocks(ToolResultBlock.class)
                                                        .stream())
                                .filter(result -> "call-1".equals(result.getId()))
                                .toList();
                assertEquals(1, results.size());
                assertEquals(ToolResultState.SUCCESS, results.get(0).getState());
                assertTrue(
                        results.get(0).getOutput().stream()
                                .anyMatch(
                                        block ->
                                                block instanceof TextBlock text
                                                        && text.getText()
                                                                .contains(
                                                                        "settled original"
                                                                                + " output")));
            }
        }
    }

    @Test
    void trustedVerificationAppearsAlongsideTheSuccessfulExecution() {
        var report =
                new TaskVerification(
                        "check-1",
                        "columns",
                        "action-1",
                        "csv",
                        TaskVerification.Outcome.FAILED,
                        "private evidence details",
                        new EvidenceBinding("task", 1, "artifact@3"),
                        123);
        var adapter =
                AgentScopeAdapter.forReAct(
                        binding -> {
                            var toolkit = new Toolkit();
                            toolkit.registerAgentTool(
                                    new ToolBase(
                                            ToolBase.builder()
                                                    .name("job")
                                                    .description("fixture")
                                                    .inputSchema(Map.of("type", "object"))) {
                                        @Override
                                        public Mono<ToolResultBlock> callAsync(
                                                ToolCallParam param) {
                                            InvocationRecorder.from(param.getRuntimeContext())
                                                    .recordNow(
                                                            "verification/result",
                                                            Map.of("verification", report));
                                            return Mono.just(
                                                    ToolResultBlock.text("artifact generated")
                                                            .withMetadata(
                                                                    Map.of(
                                                                            "durable.usage",
                                                                            new TokenUsage(
                                                                                    12L, 3L,
                                                                                    Map.of()))));
                                        }
                                    });
                            return ReActAgent.builder()
                                    .name("verified")
                                    .toolkit(toolkit)
                                    .model(new ScriptedModel(true))
                                    .permissionContext(
                                            PermissionContextState.builder()
                                                    .mode(PermissionMode.BYPASS)
                                                    .build());
                        },
                        Map.of());
        try (var backend = LocalBackend.open(directory.resolve("verified-result"));
                var host = runtime(backend, adapter, null)) {
            var session = host.createSession(key, "agent");
            var turn = session.submit("check", "produce artifact");
            host.tick(turn.threadKey());
            assertNull(host.lastFailure(turn.threadKey()));
            assertEquals(TurnStatus.SUCCEEDED, turn.result().status());
            var check =
                    new VerificationView(
                            "check-1",
                            "columns",
                            "action-1",
                            "csv",
                            "FAILED",
                            "task",
                            1,
                            "artifact@3",
                            123);
            assertEquals(List.of(check), turn.progress().verifications());
            var usage = turn.usage();
            assertEquals(0, usage.total().knownTokens());
            var job = usage.tools().get("job");
            assertEquals(1, job.calls());
            assertEquals(1, job.reports());
            assertEquals(12, job.tokens().inputTokens());
            assertEquals(job, session.usage().tools().get("job"));
            assertEquals(
                    job,
                    turn.usage(turn.listRuns(null, 1).items().get(0).runId()).tools().get("job"));
            var events =
                    session.listEvents(null, 200).events().stream()
                            .filter(event -> event.type().equals(VerificationView.EVENT_TYPE))
                            .toList();
            assertEquals(1, events.size());
            assertEquals(check, DurableJson.convert(events.get(0).data(), VerificationView.class));
            assertFalse(events.get(0).data().has("reason"));
        }
    }

    @Test
    void nativeUnknownOutcomeWaitsForEvidenceWithoutRerunningTheEffect() {
        verifyNativeToolReconciliation(false);
    }

    @Test
    void cancellingANativeUnknownOutcomeWaitsForEvidenceBeforeAdvancingTheQueue() {
        verifyNativeToolReconciliation(true);
    }

    private void verifyNativeToolReconciliation(boolean cancel) {
        var calls = new AtomicInteger();
        var model = new ScriptedModel(true);
        var adapter =
                AgentScopeAdapter.forReAct(
                        binding -> {
                            var toolkit = new Toolkit();
                            toolkit.registerAgentTool(
                                    new ToolBase(
                                            ToolBase.builder()
                                                    .name("job")
                                                    .description("fixture")
                                                    .inputSchema(Map.of("type", "object"))) {
                                        @Override
                                        public Mono<ToolResultBlock> callAsync(
                                                ToolCallParam param) {
                                            calls.incrementAndGet();
                                            return Mono.just(
                                                    ToolResultBlock.error("provider exit unknown")
                                                            .withExecutionDetails(
                                                                    new ToolExecutionDetails(
                                                                            "fixture",
                                                                            ToolExecutionDetails
                                                                                    .Outcome
                                                                                    .UNKNOWN,
                                                                            null,
                                                                            false)));
                                        }
                                    });
                            return ReActAgent.builder()
                                    .name("unknown-tool")
                                    .toolkit(toolkit)
                                    .model(model)
                                    .permissionContext(
                                            PermissionContextState.builder()
                                                    .mode(PermissionMode.BYPASS)
                                                    .build());
                        },
                        Map.of());
        var thread = new ThreadKey(key, "main");
        try (var backend = LocalBackend.open(directory.resolve("native-unknown"))) {
            String turnId;
            var confirmed =
                    new NativeToolReconciliation(
                            "proof",
                            "audit://verified",
                            List.of(
                                    ToolResultBlock.text("verified output")
                                            .withIdAndName("call-1", "job")
                                            .withState(ToolResultState.SUCCESS)));
            try (var first = runtime(backend, adapter, null)) {
                var session = first.createSession(key, "agent");
                var turn = session.submit("initial", "perform effect");
                turnId = turn.turnId();
                assertEquals(
                        DurableException.Code.CONFLICT,
                        assertThrows(
                                        DurableException.class,
                                        () -> confirmed.submit(backend, thread, turn.turnId()))
                                .code());
                first.tick(thread);
                assertNull(first.lastFailure(thread));
                assertEquals(TurnStatus.WAITING, turn.status().status());
                assertEquals(ToolExecutionStatus.UNKNOWN, turn.getToolCall("call-1").status());
                assertEquals(
                        List.of(
                                new TurnBlocker(
                                        BlockerKind.NATIVE_TOOL_RECONCILIATION, "call-1", null)),
                        turn.progress().blockers());
                assertFalse(turn.getToolCall("call-1").applied());
                assertEquals(1, model.inputs.size());
                if (cancel) turn.cancel("cancel");
            }
            assertTrue(backend.pendingDispatch(thread).isEmpty());
            try (var replacement = runtime(backend, adapter, null)) {
                var session = replacement.getSession(key);
                var original = session.getTurn(turnId);
                var following = session.submit("following", "continue");
                var parked = cancel ? TurnStatus.CANCELLING : TurnStatus.WAITING;
                replacement.tick(thread);
                assertEquals(parked, original.status().status());
                assertEquals(TurnStatus.QUEUED, following.status().status());
                assertNull(original.status().recovery());
                var wrong =
                        new NativeToolReconciliation(
                                "wrong",
                                "audit://wrong",
                                List.of(
                                        ToolResultBlock.text("different invocation")
                                                .withIdAndName("different", "job")
                                                .withState(ToolResultState.SUCCESS)));
                wrong.submit(backend, thread, turnId);
                replacement.tick(thread);
                assertEquals(parked, original.status().status());
                assertTrue(backend.pendingDispatch(thread).isEmpty());
                assertEquals(ToolExecutionStatus.UNKNOWN, original.getToolCall("call-1").status());
                confirmed.submit(backend, thread, turnId);
                confirmed.submit(backend, thread, turnId);
                replacement.tick(thread);
                assertNull(replacement.lastFailure(thread));
                assertEquals(
                        cancel ? TurnStatus.CANCELLED : TurnStatus.SUCCEEDED,
                        original.status().status());
                assertEquals(
                        ToolExecutionStatus.SUCCEEDED, original.getToolCall("call-1").status());
                assertTrue(original.getToolCall("call-1").applied());
                assertEquals(cancel ? 1 : 2, model.inputs.size());
                confirmed.submit(backend, thread, turnId);
                assertEquals(
                        1,
                        backend.events(key, null, 100).events().stream()
                                .filter(event -> event.type().equals("signal.applied"))
                                .count());
                replacement.tick(thread);
                assertEquals(TurnStatus.SUCCEEDED, following.status().status());
                var supplied =
                        model.inputs.get(model.inputs.size() - 1).stream()
                                .flatMap(
                                        message ->
                                                message
                                                        .getContentBlocks(ToolResultBlock.class)
                                                        .stream())
                                .filter(block -> block.getId().equals("call-1"))
                                .toList();
                assertEquals(1, supplied.size());
                assertEquals(
                        "verified output",
                        assertInstanceOf(TextBlock.class, supplied.get(0).getOutput().get(0))
                                .getText());
                assertEquals(1, calls.get());
            }
        }
    }

    @Test
    void cancelPendingInteractionClearsNativeStateForNextTurn() throws Exception {
        var backend =
                new TransactionalSessionBackend(
                        JdbcRecordStore.sqlite(directory.resolve("cancel.db")));
        var model = new ScriptedModel(true);
        try (var runtime =
                runtime(backend, adapter(model, PermissionMode.BYPASS, Map.of()), null)) {
            runtime.createSession(key, "agent").mainThread().view().definition();
            var turn = runtime.getSession(key).submit("one", "run job");
            runtime.tick(new ThreadKey(key, "main"));
            backend.cancel(new ThreadKey(key, "main"), turn.turnId(), "cancel");
            runtime.tick(new ThreadKey(key, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertEquals(
                    TurnStatus.CANCELLED,
                    backend.turn(new ThreadKey(key, "main"), turn.turnId()).status());
            var thread = new ThreadKey(key, "main");
            var checkpoints = backend.checkpoints(thread, 0, 1000);
            long position = Long.parseLong(checkpoints.get(checkpoints.size() - 1).position());
            var checkpoint = backend.checkpoint(thread, position);
            assertTrue(checkpoint.settled());
            long cursor = checkpoint.journalAnchor() - 1;
            assertTrue(cursor > 0);
            var first = backend.checkpointJournal(thread, position, cursor, 1).get(0);
            assertEquals("state/checkpoint", first.required("type").asText());
            assertEquals(turn.turnId(), first.required("turnId").asText());
        }
        var nextModel = new ScriptedModel(false);
        try (var runtime =
                runtime(backend, adapter(nextModel, PermissionMode.BYPASS, Map.of()), null)) {
            var turn = runtime.getSession(key).submit("two", "next turn");
            runtime.tick(new ThreadKey(key, "main"));
            assertNull(runtime.lastFailure(new ThreadKey(key, "main")));
            assertEquals(
                    TurnStatus.SUCCEEDED,
                    backend.turn(new ThreadKey(key, "main"), turn.turnId()).status());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellingAfterAResultWasReceivedPreservesItsNormalization(boolean automatic) {
        var thread = new ThreadKey(key, "main");
        var model = new ScriptedModel(true);
        var normalizations = new AtomicInteger();
        var hooks =
                new AgentScopeToolHooks(
                        "redact-v1",
                        Duration.ofSeconds(1),
                        List.of(),
                        List.of(
                                input -> {
                                    normalizations.incrementAndGet();
                                    return List.of(
                                            TextBlock.builder().text("normalized result").build());
                                }));
        var routes = automatic ? Map.of("job", "jobs") : Map.<String, String>of();
        var adapter = adapter(model, PermissionMode.BYPASS, routes).withToolHooks(hooks);
        try (var backend = LocalBackend.open(directory.resolve("cancel-received-result"))) {
            String turnId;
            try (var first = runtime(backend, adapter, null)) {
                var turn = first.createSession(key, "agent").submit("first", "run job");
                turnId = turn.turnId();
                first.tick(thread);
                assertEquals(TurnStatus.WAITING, turn.status().status());
                var ended =
                        turn.listEvents(null, 200).events().stream()
                                .filter(event -> event.type().equals("run.ended"))
                                .findFirst()
                                .orElseThrow();
                if (automatic) {
                    assertFalse(ended.data().has("interrupts"));
                    var lease =
                            backend.claim(thread, "fixture", Duration.ofSeconds(5)).orElseThrow();
                    var execution = backend.frame(lease).tools().get(0).request().executionId();
                    backend.beginDispatch(lease, execution);
                    backend.acceptResult(
                            thread,
                            execution,
                            new ExecutionResult(
                                    ExecutionState.SUCCEEDED,
                                    "provider",
                                    DurableJson.value("raw result"),
                                    null));
                    backend.release(lease, Duration.ZERO);
                } else {
                    var pending = turn.pendingInteractions().get(0);
                    assertEquals(
                            pending.id(),
                            ended.data().path("interrupts").get(0).path("id").asText());
                    turn.respond("manual-result", pending.id(), DurableJson.value("raw result"));
                }
                turn.cancel("cancel-before-application");
            }
            var followingModel = new ScriptedModel(false);
            try (var replacement =
                    runtime(
                            backend,
                            adapter(followingModel, PermissionMode.BYPASS, routes)
                                    .withToolHooks(hooks),
                            null)) {
                var session = replacement.getSession(key);
                var turn = session.getTurn(turnId);
                replacement.tick(thread);
                assertNull(replacement.lastFailure(thread));
                assertEquals(TurnStatus.CANCELLED, turn.status().status());
                assertEquals(ToolExecutionStatus.SUCCEEDED, turn.getToolCall("call-1").status());
                assertTrue(turn.getToolCall("call-1").applied());
                assertTrue(followingModel.inputs.isEmpty());
                var following = session.submit("following", "continue");
                replacement.tick(thread);
                assertNull(replacement.lastFailure(thread));
                assertEquals(TurnStatus.SUCCEEDED, following.status().status());
                var results =
                        followingModel.inputs.get(0).stream()
                                .flatMap(
                                        message ->
                                                message
                                                        .getContentBlocks(ToolResultBlock.class)
                                                        .stream())
                                .filter(result -> result.getId().equals("call-1"))
                                .toList();
                assertEquals(1, results.size());
                assertEquals(
                        "normalized result",
                        assertInstanceOf(TextBlock.class, results.get(0).getOutput().get(0))
                                .getText());
                assertEquals(1, normalizations.get());
                if (!automatic)
                    assertTrue(
                            backend.events(key, null, 500).events().stream()
                                    .anyMatch(
                                            event ->
                                                    event.type().equals("signal.applied")
                                                            && event.data()
                                                                    .path("signalId")
                                                                    .asText()
                                                                    .equals("manual-result")));
            }
        }
    }
}
