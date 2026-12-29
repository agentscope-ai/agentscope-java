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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.observation.ActionObserver;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Tests for the bounded incomplete-task continuation guard on {@link ReActAgent}: when task list
 * tracking is enabled and the model emits text with no tool calls mid-workflow while pending tasks
 * remain, the guard injects a synthetic continuation reminder and loops back to reasoning without
 * withholding live streaming events.
 */
class ReActAgentIncompleteTaskContinuationTest {

    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(10);

    @Test
    @DisplayName("Guard is disabled by default (maxIncompleteTaskContinuations=0)")
    void disabledByDefaultDoesNotNudge() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "c1",
                                        List.of(
                                                todo("fetch data", "completed"),
                                                todo("process batch 2", "in_progress"),
                                                todo("publish summary", "pending"))),
                                progressStopResponse(
                                        "Batch 1 complete; continuing with batch 2.")));

        ReActAgent agent =
                ReActAgent.builder()
                        .name("test-agent")
                        .model(model)
                        .toolkit(new Toolkit())
                        .enableTaskList(true)
                        .maxIters(10)
                        .checkRunning(false)
                        .build();
        try {
            Msg result = agent.call(new UserMessage("run workflow")).block(TEST_TIMEOUT);
            assertNotNull(result);
            assertEquals("Batch 1 complete; continuing with batch 2.", result.getTextContent());
            assertEquals(2, model.callCount());
        } finally {
            agent.close();
        }
    }

    @Test
    @DisplayName("Nudges on mid-workflow progress stop, resumes tools, and keeps live streaming")
    void nudgesMidWorkflowProgressStopAndPreservesStreaming() {
        WorkTools tools = new WorkTools();
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tools);

        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "c1",
                                        List.of(
                                                todo("fetch data", "completed"),
                                                todo("process batch 2", "in_progress"),
                                                todo("publish summary", "pending"))),
                                progressStopResponse("Batch 1 complete; continuing with batch 2."),
                                toolCallResponse("c2", "work_step", Map.of()),
                                todoWriteResponse(
                                        "c3",
                                        List.of(
                                                todo("fetch data", "completed"),
                                                todo("process batch 2", "completed"),
                                                todo("publish summary", "completed"))),
                                textResponse("Workflow complete and final summary published.")));

        ReActAgent agent =
                ReActAgent.builder()
                        .name("test-agent")
                        .model(model)
                        .toolkit(toolkit)
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(2)
                        .maxIters(10)
                        .checkRunning(false)
                        .build();
        try {
            List<String> streamedThinking = new CopyOnWriteArrayList<>();
            List<String> streamedText = new CopyOnWriteArrayList<>();
            List<AgentEvent> events =
                    agent.streamEvents(new UserMessage("run workflow"))
                            .doOnNext(
                                    event -> {
                                        if (event instanceof ThinkingBlockDeltaEvent t) {
                                            streamedThinking.add(t.getDelta());
                                        } else if (event instanceof TextBlockDeltaEvent t) {
                                            streamedText.add(t.getDelta());
                                        }
                                    })
                            .collectList()
                            .block(TEST_TIMEOUT);

            assertNotNull(events);
            assertEquals(5, model.callCount());
            assertEquals(1, tools.workCalls.get());
            assertTrue(
                    streamedThinking.stream().anyMatch(s -> s.contains("Prepared next batch")),
                    "Intermediate thinking events must stream live");
            assertTrue(
                    streamedText.stream().anyMatch(s -> s.contains("Batch 1 complete")),
                    "Intermediate progress text must stream live");
            assertTrue(
                    streamedText.stream()
                            .anyMatch(s -> s.contains("Workflow complete and final summary")),
                    "Final report must stream live");

            // Call #3 (index 2) must carry the synthetic continuation reminder at the tail.
            List<Msg> call3Input = model.capturedInputs.get(2);
            Msg last = call3Input.get(call3Input.size() - 1);
            assertEquals(MsgRole.USER, last.getRole());
            assertEquals(Boolean.TRUE, last.getMetadata().get(Msg.METADATA_SYNTHETIC));
            assertEquals(
                    "incomplete_task_continuation",
                    last.getMetadata().get(Msg.METADATA_REMINDER_KIND));
            assertTrue(last.getTextContent().contains("process batch 2"));
            assertTrue(last.getTextContent().contains("pending: 1"));
        } finally {
            agent.close();
        }
    }

    @Test
    @DisplayName("Nudges at step boundary when completed + pending remain even with 0 in_progress")
    void nudgesAtStepBoundaryWithCompletedAndPending() {
        WorkTools tools = new WorkTools();
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tools);

        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "c1",
                                        List.of(
                                                todo("step 1", "completed"),
                                                todo("step 2", "pending"))),
                                progressStopResponse("Step 1 finished; moving on to step 2."),
                                toolCallResponse("c2", "work_step", Map.of()),
                                todoWriteResponse(
                                        "c3",
                                        List.of(
                                                todo("step 1", "completed"),
                                                todo("step 2", "completed"))),
                                textResponse("All steps complete.")));

        ReActAgent agent =
                ReActAgent.builder()
                        .name("test-agent")
                        .model(model)
                        .toolkit(toolkit)
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(1)
                        .maxIters(10)
                        .checkRunning(false)
                        .build();
        try {
            Msg result = agent.call(new UserMessage("run")).block(TEST_TIMEOUT);
            assertNotNull(result);
            assertEquals("All steps complete.", result.getTextContent());
            assertEquals(5, model.callCount());
            assertEquals(1, tools.workCalls.get());
        } finally {
            agent.close();
        }
    }

    @Test
    @DisplayName("Skips when 0 pending tasks remain even if last todo is still in_progress")
    void skipsWhenNoPendingTasksRemain() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "c1",
                                        List.of(
                                                todo("step 1", "completed"),
                                                todo("final summary", "in_progress"))),
                                textResponse("Here is the complete final report.")));

        ReActAgent agent =
                ReActAgent.builder()
                        .name("test-agent")
                        .model(model)
                        .toolkit(new Toolkit())
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(2)
                        .maxIters(10)
                        .checkRunning(false)
                        .build();
        try {
            Msg result = agent.call(new UserMessage("run")).block(TEST_TIMEOUT);
            assertNotNull(result);
            assertEquals("Here is the complete final report.", result.getTextContent());
            assertEquals(2, model.callCount());
        } finally {
            agent.close();
        }
    }

    @Test
    @DisplayName("Skips pure unstarted plan (only pending tasks, no completed or in_progress)")
    void skipsUnstartedPlanOnlyPending() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "c1",
                                        List.of(
                                                todo("step 1", "pending"),
                                                todo("step 2", "pending"))),
                                textResponse("Plan drafted; please confirm before I begin.")));

        ReActAgent agent =
                ReActAgent.builder()
                        .name("test-agent")
                        .model(model)
                        .toolkit(new Toolkit())
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(2)
                        .maxIters(10)
                        .checkRunning(false)
                        .build();
        try {
            Msg result = agent.call(new UserMessage("make a plan")).block(TEST_TIMEOUT);
            assertNotNull(result);
            assertEquals("Plan drafted; please confirm before I begin.", result.getTextContent());
            assertEquals(2, model.callCount());
        } finally {
            agent.close();
        }
    }

    @Test
    @DisplayName("Skips on a new turn with leftover open todos when no tools acted in the new call")
    void skipsCrossTurnLeftoverTodosWithoutActing() {
        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "c1",
                                        List.of(
                                                todo("step 1", "in_progress"),
                                                todo("step 2", "pending"))),
                                textResponse("Pausing here to wait for your input."),
                                textResponse("Confirmed paused and waiting."),
                                // Turn 2: casual question without calling any tools.
                                textResponse("The weather looks sunny today.")));

        ReActAgent agent =
                ReActAgent.builder()
                        .name("test-agent")
                        .model(model)
                        .toolkit(new Toolkit())
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(2)
                        .maxIters(10)
                        .checkRunning(false)
                        .build();
        try {
            RuntimeContext ctx = RuntimeContext.builder().sessionId("cross-turn-session").build();
            agent.call(List.of(new UserMessage("start task")), ctx).block(TEST_TIMEOUT);
            assertEquals(3, model.callCount());

            Msg turn2 =
                    agent.call(List.of(new UserMessage("How is the weather today?")), ctx)
                            .block(TEST_TIMEOUT);
            assertNotNull(turn2);
            assertEquals("The weather looks sunny today.", turn2.getTextContent());
            assertEquals(4, model.callCount(), "Turn 2 without tool execution must not be nudged");
        } finally {
            agent.close();
        }
    }

    @Test
    @DisplayName(
            "Consecutive cap is fixed at 1, resets after real tool execution up to total limit")
    void consecutiveCapAndTotalLimitBehavior() {
        WorkTools tools = new WorkTools();
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tools);

        // Consecutive stop: even with max=3, two consecutive text-only replies stop after 1 nudge.
        ScriptedModel consecutiveModel =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "c1",
                                        List.of(
                                                todo("step 1", "in_progress"),
                                                todo("step 2", "pending"))),
                                textResponse("API authentication failed; blocked."),
                                textResponse(
                                        "Confirmed blocked due to authentication failure; please"
                                                + " refresh credentials.")));
        ReActAgent blockedAgent =
                ReActAgent.builder()
                        .name("blocked-agent")
                        .model(consecutiveModel)
                        .toolkit(toolkit)
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(3)
                        .maxIters(10)
                        .checkRunning(false)
                        .build();
        try {
            Msg result = blockedAgent.call(new UserMessage("run")).block(TEST_TIMEOUT);
            assertNotNull(result);
            assertEquals(
                    "Confirmed blocked due to authentication failure; please refresh credentials.",
                    result.getTextContent());
            assertEquals(3, consecutiveModel.callCount());
        } finally {
            blockedAgent.close();
        }

        // Total limit=2: nudge 1 -> tool -> nudge 2 -> tool -> stop #3 allowed to finish.
        ScriptedModel totalModel =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "c1",
                                        List.of(
                                                todo("step 1", "in_progress"),
                                                todo("step 2", "pending"))),
                                progressStopResponse("drop 1"),
                                toolCallResponse("c2", "work_step", Map.of()),
                                progressStopResponse("drop 2"),
                                toolCallResponse("c3", "work_step", Map.of()),
                                progressStopResponse("drop 3 hits total cap")));
        ReActAgent boundedAgent =
                ReActAgent.builder()
                        .name("bounded-agent")
                        .model(totalModel)
                        .toolkit(toolkit)
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(2)
                        .maxIters(20)
                        .checkRunning(false)
                        .build();
        try {
            Msg result = boundedAgent.call(new UserMessage("run")).block(TEST_TIMEOUT);
            assertNotNull(result);
            assertEquals("drop 3 hits total cap", result.getTextContent());
            assertEquals(6, totalModel.callCount());
            assertEquals(2, tools.workCalls.get());
        } finally {
            boundedAgent.close();
        }
    }

    @Test
    @DisplayName("Skips when ON_REASONING strips tools or sets ToolChoice.None")
    void skipsWhenToolsNotAllowedInRound() {
        AtomicInteger reasoningRounds = new AtomicInteger();
        MiddlewareBase textOnlySecondRound =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onReasoning(
                            Agent agent,
                            RuntimeContext ctx,
                            ReasoningInput input,
                            Function<ReasoningInput, Flux<AgentEvent>> next) {
                        if (reasoningRounds.incrementAndGet() >= 2) {
                            GenerateOptions opts =
                                    GenerateOptions.mergeOptions(
                                            GenerateOptions.builder()
                                                    .toolChoice(new ToolChoice.None())
                                                    .build(),
                                            input.options());
                            return next.apply(
                                    new ReasoningInput(input.messages(), List.of(), opts));
                        }
                        return next.apply(input);
                    }
                };

        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "c1",
                                        List.of(
                                                todo("step 1", "in_progress"),
                                                todo("step 2", "pending"))),
                                textResponse("Final summary delivered per wrap-up policy.")));

        ReActAgent agent =
                ReActAgent.builder()
                        .name("test-agent")
                        .model(model)
                        .toolkit(new Toolkit())
                        .middleware(textOnlySecondRound)
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(2)
                        .maxIters(10)
                        .checkRunning(false)
                        .build();
        try {
            Msg result = agent.call(new UserMessage("run")).block(TEST_TIMEOUT);
            assertNotNull(result);
            assertEquals("Final summary delivered per wrap-up policy.", result.getTextContent());
            assertEquals(2, model.callCount());
        } finally {
            agent.close();
        }
    }

    @Test
    @DisplayName(
            "Tool-raised suppression survives buildMergedRuntimeContext copy and later tool rounds,"
                    + " and resets cleanly on the next call")
    void toolSuppressionSurvivesMergedContextAndSubsequentToolCalls() {
        WorkTools tools = new WorkTools();
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tools);

        // ActionObserver forces buildMergedRuntimeContext(rc) to allocate a derived RuntimeContext
        // copy for tool dispatch.
        ActionObserver noopObserver = (observation, result) -> Mono.empty();

        ScriptedModel model =
                new ScriptedModel(
                        List.of(
                                // Call 1: todo_write -> suppress_tool -> work_step -> plain-text
                                // quote confirmation (must NOT nudge!).
                                todoWriteResponse(
                                        "c1",
                                        List.of(
                                                todo("quote", "in_progress"),
                                                todo("generate", "pending"))),
                                toolCallResponse("c2", "suppress_tool", Map.of()),
                                toolCallResponse("c3", "work_step", Map.of()),
                                textResponse("Estimated cost confirmed; please reply to proceed."),
                                // Call 2 (reusing same ctx): fresh latch must NOT stay suppressed!
                                toolCallResponse("c4", "work_step", Map.of()),
                                progressStopResponse("Batch 1 finished; continuing to batch 2."),
                                todoWriteResponse(
                                        "c5",
                                        List.of(
                                                todo("quote", "completed"),
                                                todo("generate", "completed"))),
                                textResponse("Second turn completed.")));

        ReActAgent agent =
                ReActAgent.builder()
                        .name("test-agent")
                        .model(model)
                        .toolkit(toolkit)
                        .actionObserver(noopObserver)
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(2)
                        .maxIters(10)
                        .checkRunning(false)
                        .build();
        try {
            RuntimeContext sharedCtx =
                    RuntimeContext.builder().sessionId("suppress-session").build();

            Msg call1 =
                    agent.call(List.of(new UserMessage("turn 1")), sharedCtx).block(TEST_TIMEOUT);
            assertNotNull(call1);
            assertEquals(
                    "Estimated cost confirmed; please reply to proceed.", call1.getTextContent());
            assertEquals(4, model.callCount());

            Msg call2 =
                    agent.call(List.of(new UserMessage("Proceed")), sharedCtx).block(TEST_TIMEOUT);
            assertNotNull(call2);
            assertEquals("Second turn completed.", call2.getTextContent());
            assertEquals(8, model.callCount());
        } finally {
            agent.close();
        }
    }

    @Test
    @DisplayName(
            "Skips on openai.refusal and when iter+1 reaches maxIters; rejects negative config")
    void skipsOnRefusalAndMaxItersAndValidatesConfig() {
        assertThrows(
                IllegalArgumentException.class,
                () -> ReActAgent.builder().maxIncompleteTaskContinuations(-1));

        // Refusal metadata must not be nudged.
        Msg refusalMsg =
                Msg.builder()
                        .name("assistant")
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("I cannot help with that.").build())
                        .metadata(Map.of("openai.refusal", true))
                        .build();
        ScriptedModel refusalModel =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "c1",
                                        List.of(
                                                todo("step 1", "in_progress"),
                                                todo("step 2", "pending"))),
                                ChatResponse.builder()
                                        .id("refusal")
                                        .content(refusalMsg.getContent())
                                        .metadata(refusalMsg.getMetadata())
                                        .build()));
        ReActAgent refusalAgent =
                ReActAgent.builder()
                        .name("refusal-agent")
                        .model(refusalModel)
                        .toolkit(new Toolkit())
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(2)
                        .maxIters(10)
                        .checkRunning(false)
                        .build();
        try {
            Msg result = refusalAgent.call(new UserMessage("run")).block(TEST_TIMEOUT);
            assertNotNull(result);
            assertEquals(2, refusalModel.callCount());
        } finally {
            refusalAgent.close();
        }

        // iter=1 with maxIters=2: iter+1 == maxIters, must not nudge into summarizing().
        ScriptedModel maxIterModel =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "c1",
                                        List.of(
                                                todo("step 1", "in_progress"),
                                                todo("step 2", "pending"))),
                                progressStopResponse("Progress update emitted at maxIters limit")));
        ReActAgent maxIterAgent =
                ReActAgent.builder()
                        .name("max-iter-agent")
                        .model(maxIterModel)
                        .toolkit(new Toolkit())
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(2)
                        .maxIters(2)
                        .checkRunning(false)
                        .build();
        try {
            Msg result = maxIterAgent.call(new UserMessage("run")).block(TEST_TIMEOUT);
            assertNotNull(result);
            assertEquals("Progress update emitted at maxIters limit", result.getTextContent());
            assertEquals(2, maxIterModel.callCount());
            assertFalse(result.getTextContent().isBlank());
        } finally {
            maxIterAgent.close();
        }
    }

    @Test
    @DisplayName(
            "Ungranted tool calls do not reset consecutive cap, and child agent suppression does"
                    + " not pollute parent rc")
    void ungrantedToolDoesNotResetConsecutiveCapAndChildDoesNotPolluteParent() {
        // 1. Ungranted tool call after nudge #1 must NOT reset consecutive cap (would otherwise
        // nudge again with maxIncompleteTaskContinuations=3).
        ScriptedModel ungrantedModel =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "c1",
                                        List.of(
                                                todo("step 1", "in_progress"),
                                                todo("step 2", "pending"))),
                                progressStopResponse("drop 1"),
                                toolCallResponse("c2", "non_existent_tool", Map.of()),
                                progressStopResponse("drop 2 after ungranted tool")));
        ReActAgent ungrantedAgent =
                ReActAgent.builder()
                        .name("ungranted-agent")
                        .model(ungrantedModel)
                        .toolkit(new Toolkit())
                        .capabilityResolver(
                                (ctx, agent) ->
                                        new CapabilitySurface(
                                                Set.of(), Set.of(), Set.of("todo_write")))
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(3)
                        .maxIters(10)
                        .checkRunning(false)
                        .build();
        try {
            Msg result = ungrantedAgent.call(new UserMessage("run")).block(TEST_TIMEOUT);
            assertNotNull(result);
            assertEquals("drop 2 after ungranted tool", result.getTextContent());
            assertEquals(4, ungrantedModel.callCount());
        } finally {
            ungrantedAgent.close();
        }

        // 2. Child agent invoked with parent's RuntimeContext (or a SubAgentTool-derived childCtx)
        // calling suppress must NOT suppress parent's own continuation guard, and MUST preserve
        // childCtx.getAgentState() write-back and ON_AGENT middleware AgentState visibility.
        AtomicReference<AgentState> childOnAgentStateWhenDisabled = new AtomicReference<>();
        MiddlewareBase childStateProbeDisabled =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onAgent(
                            Agent agent,
                            RuntimeContext ctx,
                            AgentInput input,
                            Function<AgentInput, Flux<AgentEvent>> next) {
                        return next.apply(input)
                                .doOnComplete(
                                        () ->
                                                childOnAgentStateWhenDisabled.set(
                                                        ctx.getAgentState()));
                    }
                };
        WorkTools childTools = new WorkTools();
        Toolkit childToolkit = new Toolkit();
        childToolkit.registerTool(childTools);
        ScriptedModel childModel =
                new ScriptedModel(
                        List.of(
                                toolCallResponse("child-1", "suppress_tool", Map.of()),
                                textResponse("child done")));
        ReActAgent childAgent =
                ReActAgent.builder()
                        .name("child-agent")
                        .model(childModel)
                        .toolkit(childToolkit)
                        .middleware(childStateProbeDisabled)
                        .checkRunning(false)
                        .build();

        AtomicReference<AgentState> childOnAgentStateWhenEnabled = new AtomicReference<>();
        MiddlewareBase childStateProbeEnabled =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onAgent(
                            Agent agent,
                            RuntimeContext ctx,
                            AgentInput input,
                            Function<AgentInput, Flux<AgentEvent>> next) {
                        return next.apply(input)
                                .doOnComplete(
                                        () ->
                                                childOnAgentStateWhenEnabled.set(
                                                        ctx.getAgentState()));
                    }
                };
        Toolkit enabledChildToolkit = new Toolkit();
        enabledChildToolkit.registerTool(new WorkTools());
        ScriptedModel enabledChildModel =
                new ScriptedModel(
                        List.of(
                                toolCallResponse("echild-1", "suppress_tool", Map.of()),
                                textResponse("enabled child done")));
        ReActAgent enabledChildAgent =
                ReActAgent.builder()
                        .name("enabled-child-agent")
                        .model(enabledChildModel)
                        .toolkit(enabledChildToolkit)
                        .middleware(childStateProbeEnabled)
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(1)
                        .checkRunning(false)
                        .build();

        ParentDelegationTool delegationTool =
                new ParentDelegationTool(childAgent, enabledChildAgent);
        Toolkit parentToolkit = new Toolkit();
        parentToolkit.registerTool(delegationTool);
        ScriptedModel parentModel =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "p1",
                                        List.of(
                                                todo("delegate", "in_progress"),
                                                todo("finish", "pending"))),
                                toolCallResponse("p2", "run_child", Map.of()),
                                progressStopResponse("Child finished; proceeding to next step."),
                                todoWriteResponse(
                                        "p3",
                                        List.of(
                                                todo("delegate", "completed"),
                                                todo("finish", "completed"))),
                                textResponse("Parent workflow finished.")));
        ReActAgent parentAgent =
                ReActAgent.builder()
                        .name("parent-agent")
                        .model(parentModel)
                        .toolkit(parentToolkit)
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(2)
                        .maxIters(10)
                        .checkRunning(false)
                        .build();
        try {
            Msg result = parentAgent.call(new UserMessage("run parent")).block(TEST_TIMEOUT);
            assertNotNull(result);
            assertEquals("Parent workflow finished.", result.getTextContent());
            assertEquals(5, parentModel.callCount());
            assertEquals(2, childModel.callCount());
            assertEquals(2, enabledChildModel.callCount());
            assertNotNull(delegationTool.disabledChildStateAfterCall.get());
            assertNotNull(childOnAgentStateWhenDisabled.get());
            assertNotNull(delegationTool.enabledChildStateAfterCall.get());
            assertNotNull(childOnAgentStateWhenEnabled.get());
        } finally {
            parentAgent.close();
            childAgent.close();
            enabledChildAgent.close();
        }

        // 3. Calling suppressIncompleteTaskContinuation inside an ON_AGENT middleware must not be
        // overwritten by beforeAgentExecution.
        ScriptedModel onAgentSuppressedModel =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "oa-1",
                                        List.of(
                                                todo("step 1", "in_progress"),
                                                todo("step 2", "pending"))),
                                progressStopResponse("onAgent suppressed stop")));
        MiddlewareBase onAgentSuppressor =
                new MiddlewareBase() {
                    @Override
                    public Flux<AgentEvent> onAgent(
                            Agent agent,
                            RuntimeContext ctx,
                            AgentInput input,
                            Function<AgentInput, Flux<AgentEvent>> next) {
                        ReActAgent.suppressIncompleteTaskContinuation(ctx);
                        return next.apply(input);
                    }
                };
        ReActAgent onAgentSuppressedAgent =
                ReActAgent.builder()
                        .name("on-agent-suppressed")
                        .model(onAgentSuppressedModel)
                        .toolkit(new Toolkit())
                        .middleware(onAgentSuppressor)
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(2)
                        .maxIters(10)
                        .checkRunning(false)
                        .build();
        try {
            Msg result = onAgentSuppressedAgent.call(new UserMessage("run")).block(TEST_TIMEOUT);
            assertNotNull(result);
            assertEquals("onAgent suppressed stop", result.getTextContent());
            assertEquals(2, onAgentSuppressedModel.callCount());
        } finally {
            onAgentSuppressedAgent.close();
        }
    }

    @Test
    @DisplayName("Skips when interrupted mid-call or when structured output is requested")
    void skipsWhenInterruptedOrStructuredOutput() {
        // 1. Interruption raised during the round must prevent continuation nudges.
        AtomicReference<ReActAgent> agentRef = new AtomicReference<>();
        AtomicReference<RuntimeContext> ctxRef = new AtomicReference<>();
        ScriptedModel interruptModel =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "c1",
                                        List.of(
                                                todo("step 1", "in_progress"),
                                                todo("step 2", "pending"))),
                                progressStopResponse("Partial text emitted before interrupt.")));
        MiddlewareBase interruptAfterSecondResponse =
                new MiddlewareBase() {
                    private final AtomicInteger rounds = new AtomicInteger();

                    @Override
                    public Flux<AgentEvent> onReasoning(
                            Agent agent,
                            RuntimeContext ctx,
                            ReasoningInput input,
                            Function<ReasoningInput, Flux<AgentEvent>> next) {
                        int round = rounds.incrementAndGet();
                        return next.apply(input)
                                .doOnComplete(
                                        () -> {
                                            if (round == 2) {
                                                agentRef.get().interrupt(ctxRef.get());
                                            }
                                        });
                    }
                };
        ReActAgent interruptedAgent =
                ReActAgent.builder()
                        .name("interrupted-agent")
                        .model(interruptModel)
                        .toolkit(new Toolkit())
                        .middleware(interruptAfterSecondResponse)
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(2)
                        .maxIters(10)
                        .checkRunning(false)
                        .build();
        agentRef.set(interruptedAgent);
        RuntimeContext interruptCtx =
                RuntimeContext.builder().sessionId("interrupt-session").build();
        ctxRef.set(interruptCtx);
        try {
            interruptedAgent
                    .call(List.of(new UserMessage("run")), interruptCtx)
                    .block(TEST_TIMEOUT);
            assertEquals(2, interruptModel.callCount());
        } finally {
            interruptedAgent.close();
        }

        // 2. Native structured-output call returns JSON text with 0 tools and must not trigger
        // incomplete-task continuation nudges even while pending todos remain.
        ScriptedModel structuredModel =
                new ScriptedModel(
                        List.of(
                                todoWriteResponse(
                                        "s1",
                                        List.of(
                                                todo("step 1", "in_progress"),
                                                todo("step 2", "pending"))),
                                textResponse("{\"summary\":\"ok\"}"))) {
                    @Override
                    public boolean supportsNativeStructuredOutputWithTools() {
                        return true;
                    }
                };
        ReActAgent structuredAgent =
                ReActAgent.builder()
                        .name("structured-agent")
                        .model(structuredModel)
                        .toolkit(new Toolkit())
                        .enableTaskList(true)
                        .maxIncompleteTaskContinuations(2)
                        .maxIters(10)
                        .checkRunning(false)
                        .build();
        try {
            Msg result =
                    structuredAgent
                            .call(List.of(new UserMessage("run")), StructuredSummary.class)
                            .block(TEST_TIMEOUT);
            assertNotNull(result);
            assertEquals(2, structuredModel.callCount());
        } finally {
            structuredAgent.close();
        }
    }

    public static class StructuredSummary {
        public String summary;
    }

    public static class ParentDelegationTool {
        private final ReActAgent disabledChild;
        private final ReActAgent enabledChild;
        final AtomicReference<AgentState> disabledChildStateAfterCall = new AtomicReference<>();
        final AtomicReference<AgentState> enabledChildStateAfterCall = new AtomicReference<>();

        public ParentDelegationTool(ReActAgent disabledChild, ReActAgent enabledChild) {
            this.disabledChild = disabledChild;
            this.enabledChild = enabledChild;
        }

        @Tool(
                name = "run_child",
                description = "Delegate to child agents using SubAgentTool-like child contexts")
        public ToolResultBlock runChild(RuntimeContext parentCtx) {
            RuntimeContext disabledChildCtx =
                    RuntimeContext.builder(parentCtx)
                            .sessionId("child-disabled-session")
                            .agentState(null)
                            .build();
            disabledChildCtx.put(Model.class, null);
            Msg first =
                    disabledChild
                            .call(List.of(new UserMessage("go")), disabledChildCtx)
                            .block(TEST_TIMEOUT);
            disabledChildStateAfterCall.set(disabledChildCtx.getAgentState());

            RuntimeContext enabledChildCtx =
                    RuntimeContext.builder(parentCtx)
                            .sessionId("child-enabled-session")
                            .agentState(null)
                            .build();
            enabledChildCtx.put(Model.class, null);
            Msg second =
                    enabledChild
                            .call(List.of(new UserMessage("go")), enabledChildCtx)
                            .block(TEST_TIMEOUT);
            enabledChildStateAfterCall.set(enabledChildCtx.getAgentState());
            return ToolResultBlock.text(
                    (first == null ? "" : first.getTextContent())
                            + ";"
                            + (second == null ? "" : second.getTextContent()));
        }
    }

    public static class WorkTools {
        final AtomicInteger workCalls = new AtomicInteger();

        @Tool(name = "work_step", description = "Execute one batch step")
        public ToolResultBlock workStep() {
            int n = workCalls.incrementAndGet();
            return ToolResultBlock.text("batch " + n + " written");
        }

        @Tool(name = "suppress_tool", description = "Simulate ask_user limit reached")
        public ToolResultBlock suppressTool(RuntimeContext ctx) {
            ReActAgent.suppressIncompleteTaskContinuation(ctx);
            return ToolResultBlock.error("limit reached; stop and ask user in plain text");
        }
    }

    private static Map<String, Object> todo(String content, String status) {
        return Map.of("content", content, "status", status, "priority", "high");
    }

    private static ChatResponse todoWriteResponse(String id, List<Map<String, Object>> todos) {
        return toolCallResponse(id, "todo_write", Map.of("todos", todos));
    }

    private static ChatResponse toolCallResponse(
            String id, String name, Map<String, Object> input) {
        return ChatResponse.builder()
                .id("resp-" + id)
                .content(
                        List.of(
                                ToolUseBlock.builder()
                                        .id(id)
                                        .name(name)
                                        .input(input)
                                        .content(JsonUtils.getJsonCodec().toJson(input))
                                        .build()))
                .finishReason("tool_calls")
                .build();
    }

    private static ChatResponse progressStopResponse(String text) {
        return ChatResponse.builder()
                .id("resp-progress")
                .content(
                        List.of(
                                ThinkingBlock.builder()
                                        .thinking("Prepared next batch; ready to write output.")
                                        .build(),
                                TextBlock.builder().text(text).build()))
                .finishReason("stop")
                .build();
    }

    private static ChatResponse textResponse(String text) {
        return ChatResponse.builder()
                .id("resp-text")
                .content(List.of(TextBlock.builder().text(text).build()))
                .finishReason("stop")
                .build();
    }

    private static class ScriptedModel implements Model {
        private final List<ChatResponse> script;
        private final AtomicInteger calls = new AtomicInteger();
        final List<List<Msg>> capturedInputs = new CopyOnWriteArrayList<>();

        private ScriptedModel(List<ChatResponse> script) {
            this.script = script;
        }

        int callCount() {
            return calls.get();
        }

        @Override
        public String getModelName() {
            return "scripted-test-model";
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            capturedInputs.add(new ArrayList<>(messages));
            int idx = calls.getAndIncrement();
            if (idx >= script.size()) {
                return Flux.just(textResponse("unexpected call " + idx));
            }
            return Flux.just(script.get(idx));
        }
    }
}
