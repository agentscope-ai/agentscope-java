/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.agui.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agui.adapter.AguiAdapterConfig;
import io.agentscope.core.agui.adapter.AguiAgentAdapter;
import io.agentscope.core.agui.event.AguiEvent;
import io.agentscope.core.agui.middleware.InputMessageDeduplicationMiddleware.InputDelta;
import io.agentscope.core.agui.model.AguiFunctionCall;
import io.agentscope.core.agui.model.AguiMessage;
import io.agentscope.core.agui.model.AguiResume;
import io.agentscope.core.agui.model.AguiTool;
import io.agentscope.core.agui.model.AguiToolCall;
import io.agentscope.core.agui.model.MessageContent;
import io.agentscope.core.agui.model.RunAgentInput;
import io.agentscope.core.agui.processor.AgentResolver;
import io.agentscope.core.agui.processor.AguiRequestProcessor;
import io.agentscope.core.agui.runtime.AguiRuntimeContextRequest;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequestStopEvent;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.ThreadHistory;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.FileIdSource;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.Source;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.FinalAnswerDecision;
import io.agentscope.core.middleware.FinalAnswerInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.ToolSuspendException;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.MessageUtils;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Tests for {@link InputMessageDeduplicationMiddleware}: the rules that find the overlap in a
 * resent transcript, the middleware hook, a stateful agent that serves a front end resending its
 * whole transcript, a resume through the AG-UI request processor, and properties on random input.
 */
@DisplayName("InputMessageDeduplicationMiddleware")
class InputMessageDeduplicationMiddlewareTest {

    @Nested
    @DisplayName("delta against the persisted conversation")
    class Delta {

        @Test
        @DisplayName("a reply behind a newer message is the anchor only when the input lines up")
        void needsWhatComesInFrontOfItToLineUp() {
            List<Msg> persisted =
                    List.of(user("u1", "q"), assistant("p-a1", "reply"), user("u2", "later"));

            // Nothing in front of the copy repeats the conversation, so nothing shows a resend.
            List<Msg> unrelated =
                    List.of(user("x0", "first"), assistant("c-a1", "reply"), user("x1", "next"));
            assertEquals(unrelated, delta(persisted, unrelated));
            // The question in front of the reply is repeated as well: the input is a resend.
            assertEquals(
                    List.of("x1"),
                    ids(
                            delta(
                                    persisted,
                                    List.of(
                                            user("u1", "q"),
                                            assistant("c-a1", "reply"),
                                            user("x1", "next")))));
        }

        @Test
        @DisplayName("an empty conversation or input leaves the input unchanged")
        void emptyConversationOrInput() {
            List<Msg> incoming = List.of(user("u1", "hello"));

            assertEquals(incoming, delta(List.of(), incoming));
            assertTrue(delta(List.of(user("u1", "hello")), List.of()).isEmpty());
            assertTrue(delta(null, null).isEmpty());
        }

        @Test
        @DisplayName("a resent transcript is cut after the copy of the last reply")
        void cutsAfterTheLastReply() {
            List<Msg> persisted = List.of(user("u1", "hello"), assistant("p-a1", "hi"));
            List<Msg> incoming =
                    List.of(
                            user("u1", "hello"),
                            assistant("reply-1-text", "hi"),
                            user("u2", "again"));

            InputDelta.Result result = InputDelta.extract(persisted, incoming);

            assertEquals(List.of("u2"), ids(result.messages()));
            assertTrue(result.overlapFound());
        }

        @Test
        @DisplayName("the reply matches by text although its id, thinking and text blocks differ")
        void matchesByTextAcrossDifferentShapes() {
            List<Msg> persisted =
                    List.of(
                            user("u1", "q"),
                            message(
                                    "3f9c2b",
                                    MsgRole.ASSISTANT,
                                    thinking("plan"),
                                    text("part 1"),
                                    text("part 2")));
            List<Msg> incoming =
                    List.of(
                            user("u1", "q"),
                            reasoning("client-r", "plan"),
                            message("7d1e40-text", MsgRole.ASSISTANT, text("part 1\npart  2")),
                            user("u2", "next"));

            assertNotEquals(persisted.get(1).getId(), incoming.get(2).getId());
            assertEquals(List.of("u2"), ids(delta(persisted, incoming)));
        }

        @Test
        @DisplayName("a reasoning message resent after the reply is not new input")
        void dropsReasoningResentAfterTheReply() {
            List<Msg> persisted = List.of(user("u1", "q"), assistant("p-a1", "done"));
            List<Msg> incoming =
                    List.of(
                            user("u1", "q"),
                            assistant("client-a1", "done"),
                            reasoning("client-r", "plan"));

            List<Msg> result = delta(persisted, incoming);

            // Without the reasoning message nothing new was sent, so the last question is re-asked.
            assertEquals(1, result.size());
            assertEquals("q", result.get(0).getTextContent());
            assertNotEquals("client-r", result.get(0).getId());
        }

        @Test
        @DisplayName("a pending tool call is found by its tool call id")
        void findsAPendingToolCallByToolCallId() {
            List<Msg> persisted = List.of(user("u1", "hello"), toolCall("p-a1", "call_1"));
            List<Msg> incoming =
                    List.of(
                            user("u1", "hello"),
                            toolCall("client-a1", "call_1"),
                            toolResult("c-t1", "call_1"));

            InputDelta.Result result = InputDelta.extract(persisted, incoming);

            assertEquals(List.of("c-t1"), ids(result.messages()));
            assertTrue(result.overlapFound());
        }

        @Test
        @DisplayName("the tool call in front of a tool result at the end of the conversation")
        void findsTheToolCallInFrontOfAResult() {
            List<Msg> persisted =
                    List.of(
                            user("u1", "q"),
                            toolCall("p-a1", "checking", "call_1"),
                            toolResult("p-t1", "call_1"));
            List<Msg> incoming =
                    List.of(
                            user("u1", "q"),
                            toolCall("client-a1", "checking", "call_1"),
                            toolResult("client-t1", "call_1"),
                            user("u2", "next"));

            assertEquals(List.of("u2"), ids(delta(persisted, incoming)));
        }

        @Test
        void keepsOtherBlocksAlongsideAReplayedToolCall() {
            List<Msg> persisted =
                    List.of(
                            toolCall("reply:use:old", "old"),
                            toolResult("result", "old"),
                            assistant("reply", "done"));
            Msg mixed = toolCall("old:use:old", "more", "old", "new");
            List<Msg> effective = delta(persisted, List.of(assistant("copy", "done"), mixed));

            assertEquals(List.of("old:use:old"), ids(effective));
            assertEquals(List.of("more"), texts(effective));
            assertEquals(List.of("new"), toolCallIds(effective));
            assertEquals(List.of("old", "new"), toolCallIds(List.of(mixed)));
        }

        @Test
        @DisplayName("the second resume of a front-end tool carries no result from the first")
        void secondFrontEndToolResumeDropsEarlierResults() {
            List<Msg> persisted =
                    List.of(
                            user("u1", "hello"),
                            toolCall("p-a1", "call_1"),
                            toolResult("p-t1", "call_1"),
                            toolCall("p-a2", "call_2"));
            List<Msg> incoming =
                    List.of(
                            user("u1", "hello"),
                            toolCall("client-a1", "call_1"),
                            toolResult("client-t1", "call_1"),
                            toolCall("client-a2", "call_2"),
                            toolResult("client-t2", "call_2"));

            assertEquals(List.of("client-t2"), ids(delta(persisted, incoming)));
        }

        @Test
        @DisplayName("while the agent waits for results, results it is not waiting for are dropped")
        void dropsResultsTheAgentIsNotWaitingFor() {
            List<Msg> persisted = List.of(user("u1", "hello"), toolCall("p-a1", "call_1"));
            List<Msg> incoming =
                    List.of(toolResult("c-old", "call_0"), toolResult("c-t1", "call_1"));

            assertEquals(List.of("c-t1"), ids(delta(persisted, incoming)));
        }

        @Test
        @DisplayName(
                "a stale result is removed from a message that also carries a waited-for result")
        void removesAStaleResultFromAMixedMessage() {
            List<Msg> persisted = List.of(user("u1", "hello"), toolCall("p-a1", "call_1"));
            List<Msg> incoming =
                    List.of(
                            message(
                                    "c-mixed",
                                    MsgRole.TOOL,
                                    resultBlock("call_0"),
                                    resultBlock("call_1")),
                            toolResult("c-old", "call_0"));

            List<Msg> result = delta(persisted, incoming);

            assertEquals(1, result.size());
            assertEquals(
                    List.of("call_1"),
                    result.get(0).getContentBlocks(ToolResultBlock.class).stream()
                            .map(ToolResultBlock::getId)
                            .toList());
        }

        @Test
        @DisplayName("messages the client never shows are skipped when locating the overlap")
        void skipsPersistedMessagesTheClientDoesNotHave() {
            List<Msg> persisted =
                    List.of(
                            user("u1", "q"),
                            toolCall("p-a1", "checking", "call_1"),
                            toolResult("p-t1", "call_1"));
            List<Msg> incoming =
                    List.of(
                            user("u1", "q"),
                            assistant("client-a1", "checking"),
                            user("u2", "next"));

            assertEquals(List.of("u2"), ids(delta(persisted, incoming)));
        }

        @Test
        @DisplayName(
                "a resume sent without the tool call message keeps only what the agent waits for")
        void resumeWithoutTheToolCallMessage() {
            List<Msg> persisted = List.of(user("u1", "q"), toolCall("p-a1", "call_1"));
            List<Msg> incoming = List.of(user("u1", "q"), toolResult("c-t1", "call_1"));

            assertEquals(List.of("c-t1"), ids(delta(persisted, incoming)));
        }

        @Test
        @DisplayName("an approval answer sent without the tool call message is kept")
        void keepsAnApprovalAnswer() {
            List<Msg> persisted = List.of(user("u1", "q"), askingToolCall("p-a1", "call_1"));
            List<Msg> incoming = List.of(user("u1", "q"), user("c-confirm", "approved"));

            assertEquals(List.of("c-confirm"), ids(delta(persisted, incoming)));
        }

        @Test
        @DisplayName("an incremental message that repeats an older one is not taken for a resend")
        void keepsAnIncrementalMessageThatRepeatsAnOlderOne() {
            List<Msg> persisted =
                    List.of(
                            user("u1", "hi"),
                            assistant("p-a1", "hello"),
                            user("u2", "q"),
                            assistant("p-a2", "answer"));
            List<Msg> incoming = List.of(user("u9", "hi"));

            InputDelta.Result result = InputDelta.extract(persisted, incoming);

            assertEquals(incoming, result.messages());
            assertTrue(!result.overlapFound());
        }

        @Test
        @DisplayName("among identical messages the one whose context lines up is the anchor")
        void picksTheDuplicateWhoseContextLinesUp() {
            List<Msg> persisted =
                    List.of(
                            user("u1", "hi"),
                            assistant("p-a1", "ok"),
                            user("u2", "hi"),
                            assistant("p-a2", "ok"));
            List<Msg> incoming =
                    List.of(
                            user("u1", "hi"),
                            assistant("client-a1", "ok"),
                            user("u2", "hi"),
                            assistant("client-a2", "ok"),
                            user("u3", "go"));

            assertEquals(List.of("u3"), ids(delta(persisted, incoming)));
        }

        @Test
        @DisplayName("an empty remainder re-answers the last user message under a new id")
        void emptyRemainderReanswersTheLastUserMessage() {
            List<Msg> persisted = List.of(user("u1", "hello"), assistant("p-a1", "hi"));
            List<Msg> incoming = List.of(user("u1", "hello"), assistant("client-a1", "hi"));

            List<Msg> result = delta(persisted, incoming);

            assertEquals(1, result.size());
            assertEquals(MsgRole.USER, result.get(0).getRole());
            assertEquals("hello", result.get(0).getTextContent());
            assertNotEquals("u1", result.get(0).getId());
        }

        @Test
        @DisplayName(
                "a resend of an earlier question alone hands over the latest one, not that one")
        void aResendOfAnEarlierQuestionHandsOverTheLatestOne() {
            List<Msg> persisted =
                    List.of(
                            user("u1", "first"),
                            assistant("p-a1", "one"),
                            user("u2", "second"),
                            assistant("p-a2", "two"));

            List<Msg> result = delta(persisted, List.of(user("u1", "first")));

            assertEquals(List.of("second"), result.stream().map(Msg::getTextContent).toList());
        }

        @Test
        @DisplayName("a resent question that got no answer is not handed over again")
        void leavesAnUnansweredQuestionAlone() {
            List<Msg> persisted =
                    List.of(user("u1", "hello"), assistant("p-a1", "hi"), user("u2", "again"));
            List<Msg> incoming =
                    List.of(user("u1", "hello"), assistant("client-a1", "hi"), user("u2", "again"));

            // The conversation ends with the question: the agent answers it without new input.
            assertTrue(delta(persisted, incoming).isEmpty());
            // A reminder behind the question does not count as an answer.
            List<Msg> unanswered =
                    List.of(
                            user("u1", "q"),
                            reminder("<system-reminder>A task is done.</system-reminder>"));
            assertTrue(delta(unanswered, List.of(user("u1", "q"))).isEmpty());
        }

        @Test
        @DisplayName("with no user message to re-answer, an empty remainder stays empty")
        void emptyRemainderWithoutAUserMessage() {
            assertTrue(
                    delta(List.of(assistant("p-a1", "hi")), List.of(assistant("client-a1", "hi")))
                            .isEmpty());
        }

        @Test
        @DisplayName("a reminder the framework added is not taken for the last user message")
        void skipsAFrameworkReminderWhenReanswering() {
            List<Msg> persisted =
                    List.of(
                            user("u1", "hello"),
                            reminder(
                                    "<system-reminder>Your last reply was"
                                            + " empty.</system-reminder>"),
                            assistant("p-a1", "hi"));
            List<Msg> incoming = List.of(user("u1", "hello"), assistant("client-a1", "hi"));

            List<Msg> result = delta(persisted, incoming);

            assertEquals(1, result.size());
            assertEquals("hello", result.get(0).getTextContent());
            assertNotEquals("u1", result.get(0).getId());
        }

        @Test
        @DisplayName("with nothing but reminders where the user messages would be, nothing is sent")
        void emptyRemainderWithOnlyRemindersStaysEmpty() {
            List<Msg> persisted =
                    List.of(
                            reminder("<system-reminder>A task finished.</system-reminder>"),
                            assistant("p-a1", "hi"));
            List<Msg> incoming = List.of(assistant("client-a1", "hi"));

            assertTrue(delta(persisted, incoming).isEmpty());
        }

        @Test
        @DisplayName("an empty remainder while the agent waits for results stays empty")
        void emptyRemainderWhileWaitingStaysEmpty() {
            List<Msg> persisted = List.of(user("u1", "hello"), toolCall("p-a1", "call_1"));
            List<Msg> incoming = List.of(user("u1", "hello"), toolCall("client-a1", "call_1"));

            assertTrue(delta(persisted, incoming).isEmpty());
        }

        @Test
        @DisplayName("input that shares nothing with the conversation is passed through")
        void passesThroughWhenNothingLinesUp() {
            List<Msg> persisted = List.of(user("u1", "a"), assistant("p-a1", "b"));
            List<Msg> incoming = List.of(user("u2", "c"));

            InputDelta.Result result = InputDelta.extract(persisted, incoming);

            assertEquals(incoming, result.messages());
            assertTrue(!result.overlapFound());
        }

        @Test
        @DisplayName("a message without text is recognized by its id")
        void recognizesATextlessMessageById() {
            Msg image = message("u-img", MsgRole.USER, image());
            List<Msg> persisted = List.of(user("u1", "q"), image);

            assertEquals(
                    List.of("u2"),
                    ids(delta(persisted, List.of(user("u1", "q"), image, user("u2", "x")))));
            List<Msg> otherImage = List.of(message("other-img", MsgRole.USER, image()));
            assertEquals(
                    otherImage,
                    delta(persisted, otherImage),
                    "a different id on a textless message is a different message");
        }

        @Test
        @DisplayName("repeated extraction is stable and leaves both lists unchanged")
        void stableAndNonMutating() {
            List<Msg> persisted =
                    List.of(
                            user("u1", "hello"),
                            assistant("p-a1", "hi"),
                            user("u2", "q"),
                            assistant("p-a2", "ok"));
            List<Msg> incoming =
                    List.of(
                            user("u1", "hello"),
                            assistant("client-a1", "hi"),
                            user("u2", "q"),
                            assistant("client-a2", "ok"),
                            user("u3", "go"));

            InputDelta.Result first = InputDelta.extract(persisted, incoming);

            assertEquals(first, InputDelta.extract(persisted, incoming));
            assertEquals(5, incoming.size());
            assertEquals(4, persisted.size());
        }
    }

    @Nested
    @DisplayName("middleware hook")
    class Hook {

        private final InputMessageDeduplicationMiddleware middleware =
                new InputMessageDeduplicationMiddleware();

        @Test
        @DisplayName("a cancelled result carries the agent's name")
        void namesACancelledResultAfterTheAgent() {
            ReActAgent agent = mock(ReActAgent.class);
            when(agent.getName()).thenReturn("asst");
            when(agent.isPendingToolRecoveryEnabled()).thenReturn(true);
            AgentState state = stateWith(user("u1", "q"), toolCall("p-a1", "call_1"));
            List<Msg> input = new ArrayList<>(List.of(user("c-1", "forget it, just answer")));

            middleware.onAgentStateReady(agent, RuntimeContext.builder().build(), state, input);

            assertEquals(2, input.size());
            assertIsCancelledResult(input.get(0), "call_1");
            assertEquals("asst", input.get(0).getName());
            assertEquals("c-1", input.get(1).getId());
        }

        @Test
        @DisplayName("a waiting call is cancelled only on an agent that recovers pending calls")
        void cancelsOnlyWhereTheAgentRecoversPendingCalls() {
            ReActAgent agent = mock(ReActAgent.class);
            when(agent.isPendingToolRecoveryEnabled()).thenReturn(false);
            AgentState state = stateWith(user("u1", "q"), toolCall("p-a1", "call_1"));
            List<Msg> input = new ArrayList<>(List.of(user("c-1", "forget it, just answer")));

            middleware.onAgentStateReady(agent, RuntimeContext.builder().build(), state, input);

            assertEquals(List.of("c-1"), ids(input), "nothing stands in for the result");
        }

        @Test
        @DisplayName(
                "participates when the call's state is ready, in acting and around the call, before"
                        + " default-order middlewares")
        void participation() {
            assertEquals(
                    EnumSet.of(
                            MiddlewareBase.ExtensionPoint.ON_AGENT,
                            MiddlewareBase.ExtensionPoint.ON_AGENT_STATE_READY,
                            MiddlewareBase.ExtensionPoint.ON_ACTING),
                    middleware.activePoints());
            assertTrue(middleware.order() > 1);
        }

        @Test
        @DisplayName(
                "a replay that leaves nothing while a call waits hands acting no tool call; a call"
                        + " without input still does")
        void handsActingNoToolCallAfterAReplay() {
            AgentState state = stateWith(user("u1", "q"), toolCall("p-a1", "call_1"));
            RuntimeContext ctx = RuntimeContext.builder().build();
            List<ActingInput> delegated = new ArrayList<>();
            Function<ActingInput, Flux<AgentEvent>> next =
                    input -> {
                        delegated.add(input);
                        return Flux.empty();
                    };
            ActingInput acting = new ActingInput(List.of(use("call_1", Map.of())));

            middleware.onAgentStateReady(
                    null, ctx, state, new ArrayList<>(List.of(clientToolCall("c-a1", "call_1"))));
            List<AgentEvent> events =
                    middleware.onActing(null, ctx, acting, next).collectList().block();

            assertTrue(delegated.isEmpty(), "the waiting call is not handed over again");
            assertEquals(1, events.size());
            assertEquals(
                    GenerateReason.TOOL_SUSPENDED,
                    ((RequestStopEvent) events.get(0)).getGenerateReason());

            // The same context on a call without input: the agent resumes as before.
            middleware.onAgentStateReady(null, ctx, state, new ArrayList<>());
            middleware.onActing(null, ctx, acting, next).blockLast();
            assertEquals(1, delegated.size(), "a call without input resumes the waiting call");
        }

        @Test
        @DisplayName(
                "the empty suspension a replay ends with names the calls the agent waits for;"
                        + " other results are left alone")
        void namesTheWaitingCallsInTheResult() {
            Agent agent = mock(Agent.class);
            when(agent.getName()).thenReturn("asst");
            // With a thread journal the agent hands this hook a copy of the context of its own, so
            // the hook goes by the call's state and by the shape of the result alone.
            RuntimeContext ctx = RuntimeContext.builder().build();
            ctx.setAgentState(stateWith(user("u1", "q"), toolCall("p-a1", "call_1")));
            Msg empty =
                    AssistantMessage.builder()
                            .name("asst")
                            .content(List.of())
                            .generateReason(GenerateReason.TOOL_SUSPENDED)
                            .build();
            Msg answer = AssistantMessage.builder().name("asst").textContent("done").build();
            AgentEndEvent end = new AgentEndEvent("reply");

            List<AgentEvent> events =
                    middleware
                            .onAgent(
                                    agent,
                                    ctx,
                                    new AgentInput(List.of()),
                                    ignored ->
                                            Flux.just(
                                                    new AgentResultEvent(empty),
                                                    new AgentResultEvent(answer),
                                                    end))
                            .collectList()
                            .block();

            Msg result = ((AgentResultEvent) events.get(0)).getResult();
            assertEquals(GenerateReason.TOOL_SUSPENDED, result.getGenerateReason());
            assertEquals("asst", result.getName());
            assertEquals(List.of("call_1"), toolCallIds(List.of(result)));
            assertTrue(result.getContentBlocks(ToolResultBlock.class).get(0).isSuspended());
            assertSame(answer, ((AgentResultEvent) events.get(1)).getResult());
            assertSame(end, events.get(2));
        }

        @Test
        @DisplayName("replaces the input in place and leaves the state alone")
        void replacesInputInPlace() {
            AgentState state = stateWith(user("u1", "hello"), assistant("p-a1", "hi"));
            List<Msg> input =
                    new ArrayList<>(
                            List.of(
                                    user("u1", "hello"),
                                    assistant("client-a1", "hi"),
                                    user("u2", "again")));

            middleware.onAgentStateReady(null, RuntimeContext.builder().build(), state, input);

            assertEquals(List.of("u2"), ids(input));
            assertEquals(2, state.getContext().size());
        }

        @Test
        @DisplayName("an empty conversation or input is left alone")
        void leavesAnEmptyConversationAlone() {
            AgentState state = stateWith();
            List<Msg> input = new ArrayList<>(List.of(user("u1", "hello")));

            middleware.onAgentStateReady(null, RuntimeContext.builder().build(), state, input);

            assertEquals(List.of("u1"), ids(input));
            assertTrue(state.getContext().isEmpty());

            List<Msg> empty = new ArrayList<>();
            middleware.onAgentStateReady(
                    null, RuntimeContext.builder().build(), stateWith(user("u1", "hello")), empty);
            assertTrue(empty.isEmpty());
        }
    }

    @Nested
    @DisplayName("a stateful agent serving a front end that resends its transcript")
    class StatefulAgent {

        @Test
        @DisplayName("new messages are kept behind a tool call that still waits")
        void keepsNewMessagesBehindAToolCall() {
            ScriptedModel model =
                    new ScriptedModel(
                            List.of(
                                    () -> Flux.just(textResponse("ok")),
                                    () -> Flux.just(textResponse("ok")),
                                    () -> Flux.just(toolUse("call_9"))));
            ReActAgent agent = recoveringAgent(model, frontEndToolkit());
            agent.call(List.of(user("show me the list")), CONTEXT).block(TIMEOUT);
            agent.call(List.of(user("yes")), CONTEXT).block(TIMEOUT);
            agent.call(List.of(user("rename the file")), CONTEXT).block(TIMEOUT);

            // The client resends the last reply as a reasoning message and a text message, then
            // writes two new messages, the second with the text of an older question.
            agent.call(
                            List.of(
                                    reasoning("c-r", "plan"),
                                    assistant("ok"),
                                    user("and now?"),
                                    user("yes")),
                            CONTEXT)
                    .block(TIMEOUT);

            List<String> texts = texts(model.rounds.get(3));
            assertEquals("and now?", texts.get(texts.size() - 2));
            assertEquals("yes", texts.get(texts.size() - 1));
            assertEquals(
                    1, toolResults(conversation(agent)), "the waiting call got a cancelled result");
        }

        @Test
        @DisplayName("a result the client sends with other content does not cancel its call twice")
        void aResultSentWithOtherContentIsNotAnsweredTwice() {
            ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(toolUse("call_1"))));
            ReActAgent agent = agent(model, frontEndToolkit(), true);
            agent.call(List.of(user("hello")), CONTEXT).block(TIMEOUT);

            // A client that builds its messages itself puts the result next to a text block.
            List<Msg> withText =
                    List.of(
                            message(
                                    "c-mix",
                                    MsgRole.TOOL,
                                    text("the tool could only partly run"),
                                    resultBlock("call_1")));

            assertEquals(
                    GenerateReason.MODEL_STOP,
                    agent.call(withText, CONTEXT).block(TIMEOUT).getGenerateReason());
            assertEquals(1, toolResults(conversation(agent)));
        }

        private static final Duration TIMEOUT = Duration.ofSeconds(10);
        private static final RuntimeContext CONTEXT =
                RuntimeContext.builder().userId("user").sessionId("session").build();

        @Test
        @DisplayName("a resent transcript reaches the model once per message")
        void resentTranscriptReachesTheModelOnce() {
            ScriptedModel model = new ScriptedModel();
            ReActAgent agent = agent(model, new Toolkit(), true);
            agent.call(List.of(user("hello")), CONTEXT).block(TIMEOUT);

            agent.call(List.of(user("hello"), assistant("ok"), user("again")), CONTEXT)
                    .block(TIMEOUT);

            assertEquals(List.of("hello", "ok", "again"), texts(model.rounds.get(1)));
        }

        @Test
        @DisplayName("without the middleware a resent transcript reaches the model twice")
        void withoutTheMiddlewareTheTranscriptIsDuplicated() {
            ScriptedModel model = new ScriptedModel();
            ReActAgent agent = agent(model, new Toolkit(), false);
            agent.call(List.of(user("hello")), CONTEXT).block(TIMEOUT);

            agent.call(List.of(user("hello"), assistant("ok"), user("again")), CONTEXT)
                    .block(TIMEOUT);

            assertEquals(
                    List.of("hello", "ok", "hello", "ok", "again"), texts(model.rounds.get(1)));
        }

        @Test
        @DisplayName("a front-end tool resumes twice while the client resends every earlier result")
        void frontEndToolResumesTwice() {
            ScriptedModel model =
                    new ScriptedModel(
                            List.of(
                                    () -> Flux.just(toolUse("call_1")),
                                    () -> Flux.just(textResponse("done")),
                                    () -> Flux.just(toolUse("call_2")),
                                    () -> Flux.just(textResponse("done"))));
            ReActAgent agent = agent(model, frontEndToolkit(), true);
            List<Msg> transcript = new ArrayList<>(List.of(user("hello")));
            transcript.add(call("call_1"));
            transcript.add(result("call_1"));
            transcript.add(assistant("done"));

            assertEquals(
                    GenerateReason.TOOL_SUSPENDED,
                    agent.call(List.of(user("hello")), CONTEXT).block(TIMEOUT).getGenerateReason());
            assertEquals(
                    GenerateReason.MODEL_STOP,
                    agent.call(List.of(user("hello"), call("call_1"), result("call_1")), CONTEXT)
                            .block(TIMEOUT)
                            .getGenerateReason());

            transcript.add(user("again"));
            assertEquals(
                    GenerateReason.TOOL_SUSPENDED,
                    agent.call(transcript, CONTEXT).block(TIMEOUT).getGenerateReason());

            // The transcript now carries the result of the first tool call, which the agent
            // answered a turn ago and is not waiting for any more.
            transcript.add(call("call_2"));
            transcript.add(result("call_2"));
            assertEquals(
                    GenerateReason.MODEL_STOP,
                    agent.call(transcript, CONTEXT).block(TIMEOUT).getGenerateReason());

            List<Msg> conversation = agent.getAgentState(CONTEXT).getContext();
            assertEquals(
                    1,
                    conversation.stream().filter(m -> "hello".equals(m.getTextContent())).count());
            assertEquals(2, toolResults(conversation));
        }

        @Test
        @DisplayName("without the middleware the second resume fails on the earlier result")
        void withoutTheMiddlewareTheSecondResumeFails() {
            ScriptedModel model =
                    new ScriptedModel(
                            List.of(
                                    () -> Flux.just(toolUse("call_1")),
                                    () -> Flux.just(textResponse("done")),
                                    () -> Flux.just(toolUse("call_2"))));
            ReActAgent agent = agent(model, frontEndToolkit(), false);
            agent.call(List.of(user("hello")), CONTEXT).block(TIMEOUT);
            agent.call(List.of(user("hello"), call("call_1"), result("call_1")), CONTEXT)
                    .block(TIMEOUT);

            List<Msg> transcript =
                    new ArrayList<>(
                            List.of(
                                    user("hello"),
                                    call("call_1"),
                                    result("call_1"),
                                    assistant("done"),
                                    user("again")));
            assertEquals(
                    GenerateReason.TOOL_SUSPENDED,
                    agent.call(transcript, CONTEXT).block(TIMEOUT).getGenerateReason());

            transcript.add(call("call_2"));
            transcript.add(result("call_2"));
            assertThrows(
                    IllegalStateException.class,
                    () -> agent.call(transcript, CONTEXT).block(TIMEOUT),
                    "the first tool result is no longer waited for");
        }

        @Test
        @DisplayName("through the AG-UI adapter a resent transcript reaches the model once")
        void resentTranscriptThroughTheAdapterReachesTheModelOnce() {
            ScriptedModel model = new ScriptedModel();
            AguiAgentAdapter adapter =
                    new AguiAgentAdapter(
                            agent(model, new Toolkit(), true), AguiAdapterConfig.defaultConfig());
            String thread = "thread";

            adapter.run(input(thread, AguiMessage.userMessage("u1", "hello")))
                    .collectList()
                    .block(TIMEOUT);

            List<AguiEvent> events =
                    adapter.run(
                                    input(
                                            thread,
                                            AguiMessage.userMessage("u1", "hello"),
                                            AguiMessage.assistantMessage("a1", "ok"),
                                            AguiMessage.userMessage("u2", "again")))
                            .collectList()
                            .block(TIMEOUT);

            assertEquals(List.of("hello", "ok", "again"), texts(model.rounds.get(1)));
            assertEquals(0, events.stream().filter(AguiEvent.RunError.class::isInstance).count());
        }

        @Test
        void fullHistoryWithASplitToolCallIsRecordedOnce() {
            ChatResponse firstReply =
                    ChatResponse.builder()
                            .content(List.of(text("ok"), use("call-1", Map.of())))
                            .build();
            var model = new ScriptedModel(List.of(() -> Flux.just(firstReply)));
            var toolkit = new Toolkit();
            toolkit.registerTool(
                    new Object() {
                        @Tool(description = "Looks up an item")
                        public String lookup() {
                            return "found";
                        }
                    });
            var builder =
                    ReActAgent.builder()
                            .name("asst")
                            .model(model)
                            .toolkit(toolkit)
                            .threadJournalStore(new InMemoryThreadJournalStore())
                            .middleware(new InputMessageDeduplicationMiddleware());
            List<AguiMessage> history = new ArrayList<>();
            for (int turn = 1; turn <= 3; turn++) {
                // A fresh agent must recover the conversation from this thread's journal.
                var agent = builder.build();
                var adapter = new AguiAgentAdapter(agent, AguiAdapterConfig.defaultConfig());
                history.add(AguiMessage.userMessage("u" + turn, "question " + turn));
                var events =
                        adapter.run(
                                        input(
                                                CONTEXT.getSessionId(),
                                                history.toArray(AguiMessage[]::new)),
                                        CONTEXT)
                                .collectList()
                                .block(TIMEOUT);
                assertTrue(
                        events.stream().noneMatch(AguiEvent.RunError.class::isInstance),
                        () -> "run failed: " + events);

                var log = agent.threadJournal(CONTEXT);
                for (List<Msg> messages :
                        List.of(
                                agent.inspectThreadState(CONTEXT).state().getContext(),
                                ThreadHistory.transcript(log).messages())) {
                    assertEquals(
                            turn,
                            messages.stream().filter(m -> m.getRole() == MsgRole.USER).count());
                    assertEquals(List.of("call-1"), toolCallIds(messages));
                    assertEquals(List.of("call-1"), toolResultIds(messages));
                    assertEquals(2 * turn + 2, messages.size());
                }
                if (turn == 1) {
                    // The client received the text and call separately and missed the final "ok".
                    history.add(AguiMessage.assistantMessage("streamed-text", "ok"));
                    var call = new AguiToolCall("call-1", new AguiFunctionCall("lookup", "{}"));
                    history.add(
                            AguiMessage.textMessage(
                                    "call-1:use:call-1", "assistant", null, List.of(call), null));
                    history.add(AguiMessage.toolMessage("client-result", "call-1", "found"));
                } else {
                    history.add(AguiMessage.assistantMessage("a" + turn, "ok"));
                }
            }
        }

        @Test
        @DisplayName("a new message with the text of the unanswered question reaches the model")
        void aNewMessageWithTheTextOfAnUnansweredQuestionReachesTheModel() {
            ScriptedModel model =
                    new ScriptedModel(
                            List.of(() -> Flux.error(new RuntimeException("provider 503"))));
            ReActAgent agent = agent(model, new Toolkit(), true);
            // The run fails after the question was kept, so nothing has answered it.
            callIgnoringFailure(agent, List.of(user("u1", "continue")));

            // The client resends its question under its id, then the user writes the same words
            // again.
            agent.call(
                            List.of(
                                    user("u1", "continue"),
                                    user("continue"),
                                    user("and enable dark mode")),
                            CONTEXT)
                    .block(TIMEOUT);

            assertEquals(
                    List.of("continue", "continue", "and enable dark mode"),
                    texts(model.rounds.get(1)));
        }

        @Test
        @DisplayName(
                "a new message with the same words and another picture reaches the model when the"
                        + " client has no copy of the stored question")
        void aNewPictureBehindTheSameWordsReachesTheModel() {
            ScriptedModel model =
                    new ScriptedModel(
                            List.of(
                                    () -> Flux.just(textResponse("A cat.")),
                                    () -> Flux.error(new RuntimeException("provider 503")),
                                    () -> Flux.just(textResponse("A dog."))));
            ReActAgent agent = agent(model, new Toolkit(), true);
            String a = "https://example.com/a.png";
            String b = "https://example.com/b.png";
            String c = "https://example.com/c.png";
            agent.call(List.of(pictured("u1", "what is this?", a)), CONTEXT).block(TIMEOUT);
            // The second question was kept, but its run failed, so the client rolled it back.
            callIgnoringFailure(agent, List.of(pictured("u2", "what is this?", b)));

            // The client resends what it holds, under other ids, and writes the same words with
            // another picture.
            agent.call(
                            List.of(
                                    pictured("x1", "what is this?", a),
                                    assistant("A cat."),
                                    pictured("n1", "what is this?", c)),
                            CONTEXT)
                    .block(TIMEOUT);

            assertEquals(List.of(a, b, c), pictures(model.rounds.get(2)));
        }

        @Test
        @DisplayName("a retry of the question that got no answer does not repeat it")
        void aRetryOfAnUnansweredQuestionDoesNotRepeatIt() {
            ScriptedModel model =
                    new ScriptedModel(
                            List.of(() -> Flux.error(new RuntimeException("provider 503"))));
            ReActAgent agent = agent(model, new Toolkit(), true);
            callIgnoringFailure(agent, List.of(user("u1", "continue")));

            agent.call(List.of(user("u1", "continue")), CONTEXT).block(TIMEOUT);

            // The agent answers the question it holds: the model sees it once.
            assertEquals(List.of("continue"), texts(model.rounds.get(1)));
            assertEquals(
                    List.of("continue"),
                    conversation(agent).stream()
                            .filter(message -> message.getRole() == MsgRole.USER)
                            .map(Msg::getTextContent)
                            .toList());
        }

        @Test
        @DisplayName("a reply that never reached the client does not make the client's copy new")
        void aReplyTheClientNeverReceivedIsNotDuplicated() {
            ScriptedModel model = new ScriptedModel();
            ReActAgent agent = agent(model, new Toolkit(), true);
            agent.call(List.of(user("u1", "hello")), CONTEXT).block(TIMEOUT);

            agent.call(List.of(user("u1", "hello"), user("next")), CONTEXT).block(TIMEOUT);

            assertEquals(List.of("hello", "ok", "next"), texts(model.rounds.get(1)));
        }

        @Test
        @DisplayName(
                "a tool call the client hides: the question reaches the model once, with the"
                        + " result")
        void aHiddenToolCallLeavesOneQuestion() {
            ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(toolUse("call_1"))));
            ReActAgent agent = agent(model, frontEndToolkit(), true);
            agent.call(List.of(user("u1", "hello")), CONTEXT).block(TIMEOUT);

            agent.call(List.of(user("u1", "hello"), result("call_1")), CONTEXT).block(TIMEOUT);

            assertEquals(List.of("hello"), texts(model.rounds.get(1)));
            assertEquals(
                    1,
                    conversation(agent).stream()
                            .filter(message -> "hello".equals(message.getTextContent()))
                            .count());
        }

        @Test
        @DisplayName(
                "a result delivered again after it was answered is not added to the conversation")
        void aResultDeliveredAgainIsNotAdded() {
            ScriptedModel model =
                    new ScriptedModel(
                            List.of(
                                    () -> Flux.just(toolUse("call_1")),
                                    () -> Flux.just(textResponse("done")),
                                    () -> Flux.just(toolUse("call_2"))));
            ReActAgent agent = agent(model, frontEndToolkit(), true);
            agent.call(List.of(user("hello")), CONTEXT).block(TIMEOUT);
            agent.call(List.of(call("call_1"), result("call_1")), CONTEXT).block(TIMEOUT);

            agent.call(List.of(user("again"), result("call_1")), CONTEXT).block(TIMEOUT);

            List<Msg> conversation = conversation(agent);
            assertEquals(1, toolResults(conversation));
            assertEquals(
                    List.of("hello", "again"),
                    conversation.stream()
                            .filter(message -> message.getRole() == MsgRole.USER)
                            .map(Msg::getTextContent)
                            .toList());
        }

        @Test
        @DisplayName("a new message while a front-end tool waits for its result lets the run go on")
        void aNewMessageWhileAToolWaitsLetsTheRunGoOn() {
            ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(toolUse("call_1"))));
            ReActAgent agent = recoveringAgent(model, frontEndToolkit());
            assertEquals(
                    GenerateReason.TOOL_SUSPENDED,
                    agent.call(List.of(user("hello")), CONTEXT).block(TIMEOUT).getGenerateReason());

            assertEquals(
                    GenerateReason.MODEL_STOP,
                    agent.call(List.of(user("forget it, just answer")), CONTEXT)
                            .block(TIMEOUT)
                            .getGenerateReason());

            assertEquals(List.of("hello", "forget it, just answer"), texts(model.rounds.get(1)));
            List<Msg> conversation = conversation(agent);
            assertEquals(1, toolResults(conversation));
            assertEquals(
                    List.of(MsgRole.USER, MsgRole.ASSISTANT, MsgRole.TOOL, MsgRole.USER),
                    conversation.stream().limit(4).map(Msg::getRole).toList(),
                    "the cancelled result sits between the tool call and the new message");
        }

        @Test
        @DisplayName(
                "a new message while a front-end tool waits for its result fails unless the agent"
                        + " recovers pending calls")
        void aNewMessageWhileAToolWaitsFailsWithoutRecovery() {
            ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(toolUse("call_1"))));
            ReActAgent agent = agent(model, frontEndToolkit(), true);
            assertEquals(
                    GenerateReason.TOOL_SUSPENDED,
                    agent.call(List.of(user("hello")), CONTEXT).block(TIMEOUT).getGenerateReason());

            List<Msg> message = List.of(user("forget it, just answer"));
            IllegalStateException failure =
                    assertThrows(
                            IllegalStateException.class,
                            () -> agent.call(message, CONTEXT).block(TIMEOUT));

            // The agent refuses the message as it does without the middleware: nothing stands in
            // for the result, and the message is not kept.
            assertTrue(
                    failure.getMessage().contains("Pending tool calls exist without results"),
                    failure.getMessage());
            assertEquals(1, model.rounds.size());
            List<Msg> conversation = conversation(agent);
            assertEquals(0, toolResults(conversation));
            assertEquals(List.of("hello"), texts(conversation));

            // The call still waits, so its result is accepted afterwards.
            assertEquals(
                    GenerateReason.MODEL_STOP,
                    agent.call(List.of(result("call_1")), CONTEXT)
                            .block(TIMEOUT)
                            .getGenerateReason());
        }

        @Test
        @DisplayName(
                "a resent transcript with consumed results, while a front-end tool waits, does not"
                        + " request the call again")
        void aReplayWhileAFrontEndToolWaitsDoesNotRequestTheCallAgain() {
            ScriptedModel model =
                    new ScriptedModel(
                            List.of(
                                    () -> Flux.just(toolUse("call_1")),
                                    () -> Flux.just(textResponse("done")),
                                    () -> Flux.just(toolUse("call_2")),
                                    () -> Flux.just(textResponse("done"))));
            ReActAgent agent = agent(model, frontEndToolkit(), true);
            List<Msg> transcript =
                    new ArrayList<>(
                            List.of(
                                    user("hello"),
                                    call("call_1"),
                                    result("call_1"),
                                    assistant("done"),
                                    user("again")));
            agent.call(List.of(user("hello")), CONTEXT).block(TIMEOUT);
            agent.call(List.of(user("hello"), call("call_1"), result("call_1")), CONTEXT)
                    .block(TIMEOUT);

            List<AgentEvent> first =
                    agent.streamEvents(List.of(user("again")), CONTEXT)
                            .collectList()
                            .block(TIMEOUT);
            assertEquals(1, requests(first));
            transcript.add(call("call_2"));

            // The client resends everything it holds, twice before the result is ready.
            for (int replay = 0; replay < 2; replay++) {
                List<AgentEvent> events =
                        agent.streamEvents(transcript, CONTEXT).collectList().block(TIMEOUT);
                Msg result = resultOf(events);
                assertEquals(GenerateReason.TOOL_SUSPENDED, result.getGenerateReason());
                assertEquals(
                        List.of("call_2"),
                        toolCallIds(List.of(result)),
                        "the waiting call is named");
                assertEquals(0, requests(events), "the call is not requested again");
            }
            assertEquals(6, conversation(agent).size());
            assertEquals(3, model.rounds.size(), "the model is not asked again");

            transcript.add(result("call_2"));
            assertEquals(
                    GenerateReason.MODEL_STOP,
                    agent.call(transcript, CONTEXT).block(TIMEOUT).getGenerateReason());
            assertEquals(2, toolResults(conversation(agent)));
            assertEquals(
                    List.of("call_1", "call_2"),
                    toolResultIds(model.rounds.get(3)),
                    "the result reaches the model");
        }

        @Test
        @DisplayName("a call without input still resumes the waiting call")
        void aCallWithoutInputStillResumesTheWaitingCall() {
            ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(toolUse("call_1"))));
            ReActAgent agent = agent(model, frontEndToolkit(), true);
            agent.call(List.of(user("hello")), CONTEXT).block(TIMEOUT);

            List<AgentEvent> events =
                    agent.streamEvents(List.of(), CONTEXT).collectList().block(TIMEOUT);

            assertEquals(GenerateReason.TOOL_SUSPENDED, resultOf(events).getGenerateReason());
            assertEquals(1, requests(events));
        }

        @Test
        @DisplayName("with a thread journal the result of such a replay names the waiting call too")
        void aReplayWithAThreadJournalNamesTheWaitingCall() {
            ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(toolUse("call_1"))));
            // Built here and not with agent(..): a thread journal changes how core hands the
            // context to the hooks, and HarnessAgent turns one on by default.
            ReActAgent agent =
                    ReActAgent.builder()
                            .name("asst")
                            .model(model)
                            .toolkit(frontEndToolkit())
                            .stateStore(new InMemoryAgentStateStore())
                            .threadJournalStore(new InMemoryThreadJournalStore())
                            .middleware(new InputMessageDeduplicationMiddleware())
                            .build();
            List<Msg> transcript = new ArrayList<>(List.of(user("hello")));
            assertEquals(
                    GenerateReason.TOOL_SUSPENDED,
                    agent.call(List.of(user("hello")), CONTEXT).block(TIMEOUT).getGenerateReason());
            transcript.add(call("call_1"));

            List<AgentEvent> events =
                    agent.streamEvents(transcript, CONTEXT).collectList().block(TIMEOUT);

            Msg result = resultOf(events);
            assertEquals(GenerateReason.TOOL_SUSPENDED, result.getGenerateReason());
            assertEquals(
                    List.of("call_1"), toolCallIds(List.of(result)), "the waiting call is named");
            assertEquals(0, requests(events), "the call is not requested again");
        }

        @Test
        @DisplayName(
                "a resend with nothing new answers the last question again, whether it ends with"
                        + " the question or with the reply")
        void aResendWithNothingNewAnswersAgain() {
            ScriptedModel model = new ScriptedModel();
            ReActAgent agent = agent(model, new Toolkit(), true);
            agent.call(List.of(user("u1", "hello")), CONTEXT).block(TIMEOUT);

            // A regenerate drops the reply; a retry of the finished run still holds it.
            agent.call(List.of(user("u1", "hello")), CONTEXT).block(TIMEOUT);
            agent.call(List.of(user("u1", "hello"), assistant("ok")), CONTEXT).block(TIMEOUT);

            assertEquals(3, model.rounds.size());
            List<Msg> conversation = conversation(agent);
            assertEquals(
                    List.of(
                            MsgRole.USER,
                            MsgRole.ASSISTANT,
                            MsgRole.USER,
                            MsgRole.ASSISTANT,
                            MsgRole.USER,
                            MsgRole.ASSISTANT),
                    conversation.stream().map(Msg::getRole).toList(),
                    "the first answer stays in the conversation");
            assertEquals(
                    List.of("hello", "hello", "hello"),
                    conversation.stream()
                            .filter(message -> message.getRole() == MsgRole.USER)
                            .map(Msg::getTextContent)
                            .toList());
        }

        @Test
        @DisplayName(
                "a regenerate after a gate retry asks the question again, not the gate's"
                        + " feedback")
        void aRegenerateAfterAGateRetryAsksTheQuestionAgain() {
            ScriptedModel model = new ScriptedModel();
            AtomicInteger consultations = new AtomicInteger();
            // Vetoes the first answer it is shown; the next one passes.
            MiddlewareBase gate =
                    new MiddlewareBase() {
                        @Override
                        public Mono<FinalAnswerDecision> onFinalAnswer(
                                RuntimeContext ctx, FinalAnswerInput input) {
                            return Mono.just(
                                    consultations.getAndIncrement() == 0
                                            ? FinalAnswerDecision.retry(
                                                    user("rewrite: cite a source"))
                                            : FinalAnswerDecision.accept());
                        }
                    };
            ReActAgent agent =
                    ReActAgent.builder()
                            .name("asst")
                            .model(model)
                            .toolkit(new Toolkit())
                            .stateStore(new InMemoryAgentStateStore())
                            .middleware(new InputMessageDeduplicationMiddleware())
                            .middleware(gate)
                            .build();

            agent.call(List.of(user("u1", "hello")), CONTEXT).block(TIMEOUT);

            assertEquals(
                    List.of("hello", "ok", "rewrite: cite a source"),
                    texts(model.rounds.get(1)),
                    "the retry round saw the rejected draft and the gate's feedback");
            assertEquals(
                    List.of("hello", "ok"),
                    texts(conversation(agent)),
                    "the conversation holds what was delivered; nothing of the retry enters it");

            // A front end regenerates: the finished run comes back as the client holds it.
            agent.call(List.of(user("u1", "hello"), assistant("ok")), CONTEXT).block(TIMEOUT);

            assertEquals(
                    List.of("hello", "ok", "hello", "ok"),
                    texts(conversation(agent)),
                    "the question is handed over again, never the gate's feedback");
        }

        @Test
        @DisplayName(
                "a failed gate call leaves nothing behind: the conversation holds the question"
                        + " only, and a re-run of it starts over")
        void aFailedGateCallLeavesNothingBehind() {
            ScriptedModel model = new ScriptedModel();
            MiddlewareBase neverPassing =
                    new MiddlewareBase() {
                        @Override
                        public Mono<FinalAnswerDecision> onFinalAnswer(
                                RuntimeContext ctx, FinalAnswerInput input) {
                            return Mono.just(
                                    FinalAnswerDecision.retry(user("rewrite: cite a source")));
                        }
                    };
            ReActAgent agent =
                    ReActAgent.builder()
                            .name("asst")
                            .model(model)
                            .toolkit(new Toolkit())
                            .stateStore(new InMemoryAgentStateStore())
                            .middleware(new InputMessageDeduplicationMiddleware())
                            .middleware(neverPassing)
                            .build();

            assertThrows(
                    IllegalStateException.class,
                    () -> agent.call(List.of(user("u1", "hello")), CONTEXT).block(TIMEOUT));
            assertEquals(
                    List.of("hello"),
                    texts(conversation(agent)),
                    "nothing of the failed episode is in the conversation");
            assertNull(
                    agent.getAgentState(CONTEXT).getFinalAnswerRetry(), "nor pending on the state");

            // The front end resends the question. It is still unanswered, so the middleware
            // hands over nothing new: the agent reasons again, from the saved state.
            assertThrows(
                    IllegalStateException.class,
                    () -> agent.call(List.of(user("u1", "hello")), CONTEXT).block(TIMEOUT));

            assertEquals(
                    List.of("hello"),
                    texts(model.rounds.get(11)),
                    "the re-run starts over: nothing of the failed call reaches the model");
        }

        @Test
        @DisplayName("a new message with the text of a reminder reaches the model")
        void aNewMessageWithTheTextOfAReminderReachesTheModel() {
            String text = "<system-reminder>A task finished.</system-reminder>";
            ScriptedModel model = new ScriptedModel();
            ReActAgent agent = agent(model, new Toolkit(), true);
            agent.call(List.of(user("u1", "hello")), CONTEXT).block(TIMEOUT);
            // A reminder the framework wrote behind the reply, as the harness does.
            agent.getAgentState(CONTEXT).contextMutable().add(reminder(text));

            agent.call(List.of(user(text)), CONTEXT).block(TIMEOUT);

            List<String> seen = texts(model.rounds.get(1));
            assertEquals(2, seen.stream().filter(text::equals).count(), "reminder and new message");
            assertEquals(text, seen.get(seen.size() - 1));
        }

        @Test
        @DisplayName("the middleware runs before a middleware of default order")
        void runsBeforeADefaultOrderMiddleware() {
            List<Integer> sizes = new CopyOnWriteArrayList<>();
            MiddlewareBase business =
                    new MiddlewareBase() {
                        @Override
                        public void onAgentStateReady(
                                Agent agent,
                                RuntimeContext ctx,
                                AgentState state,
                                List<Msg> input) {
                            sizes.add(input.size());
                        }
                    };
            ScriptedModel model = new ScriptedModel();
            ReActAgent agent =
                    ReActAgent.builder()
                            .name("ordered")
                            .model(model)
                            .toolkit(new Toolkit())
                            .stateStore(new InMemoryAgentStateStore())
                            .middleware(new InputMessageDeduplicationMiddleware())
                            .middleware(business)
                            .build();
            agent.call(List.of(user("hello")), CONTEXT).block(TIMEOUT);

            agent.call(List.of(user("hello"), assistant("ok"), user("again")), CONTEXT)
                    .block(TIMEOUT);

            assertEquals(
                    List.of(1, 1),
                    sizes,
                    "the second call hands the business middleware one message");
        }

        private static void callIgnoringFailure(ReActAgent agent, List<Msg> messages) {
            agent.call(messages, CONTEXT).onErrorResume(error -> Mono.empty()).block(TIMEOUT);
        }

        private static List<Msg> conversation(ReActAgent agent) {
            return agent.getAgentState(CONTEXT).getContext();
        }
    }

    @Nested
    @DisplayName("new input that reaches the agent")
    class NewInput {

        @Test
        @DisplayName("new messages after the last reply, behind a tool call that still waits")
        void keepsNewMessagesBehindAHiddenTail() {
            List<Msg> conversation =
                    List.of(
                            user("u0", "show me the list"),
                            assistant("p-a0", "ok"),
                            user("u1", "yes"),
                            user("u2", "rename the file"),
                            message("p-r2", MsgRole.ASSISTANT, thinking("plan")),
                            toolCall("p-a2", "ok", "call_9"));
            // The client does not show the tool call. It resends the last reply as a reasoning
            // message and a text message, then writes two new messages, the second with the text
            // of an older one.
            List<Msg> incoming =
                    List.of(
                            reasoning("c-r2", "plan"),
                            assistant("c-a2", "ok"),
                            user("n1", "and now?"),
                            user("n2", "yes"));

            List<Msg> result = deltaWithRecovery(conversation, incoming);

            // The tool call is still waiting: it gets its cancelled result, the new messages are
            // kept.
            assertEquals(3, result.size());
            assertIsCancelledResult(result.get(0), "call_9");
            assertEquals(List.of("n1", "n2"), ids(result.subList(1, 3)));
        }

        @Test
        @DisplayName("many new messages with the text of the unanswered question")
        void keepsManyNewMessagesWithTheSameText() {
            List<Msg> conversation = List.of(user("u1", "next"));
            List<Msg> incoming = new ArrayList<>();
            for (int i = 1; i <= 40; i++) {
                incoming.add(user("n" + i, "next"));
            }

            assertEquals(incoming, InputDelta.extract(conversation, incoming).messages());
        }

        @Test
        @DisplayName("a transcript with the same texts in every turn, under other ids")
        void cutsATranscriptOfAlikeTurns() {
            List<Msg> conversation = new ArrayList<>();
            List<Msg> incoming = new ArrayList<>();
            for (int turn = 0; turn < 6; turn++) {
                conversation.add(user("u" + turn, "next"));
                conversation.add(assistant("p-a" + turn, "ok"));
                incoming.add(user("c" + turn, "next"));
                incoming.add(assistant("c-a" + turn, "ok"));
            }
            conversation.add(user("u-last", "next"));
            incoming.add(user("c-last", "next"));
            incoming.add(user("n1", "please go on"));

            assertEquals(List.of("n1"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("a transcript of one turn under other ids is cut up to its last message")
        void cutsALikeTranscriptUnderOtherIds() {
            List<Msg> conversation =
                    List.of(user("u0", "x"), assistant("p-a0", "ok"), user("u1", "continue"));
            List<Msg> incoming =
                    List.of(
                            user("x0", "x"),
                            assistant("c-a0", "ok"),
                            user("x1", "continue"),
                            user("n1", "go"));

            assertEquals(List.of("n1"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("a message written again is kept when the client keeps its ids")
        void keepsAMessageWrittenAgainUnderKeptIds() {
            List<Msg> conversation =
                    List.of(user("u0", "x"), assistant("p-a0", "ok"), user("u1", "continue"));
            List<Msg> incoming =
                    List.of(
                            user("u0", "x"),
                            assistant("c-a0", "ok"),
                            user("n1", "continue"),
                            user("n2", "and now?"));

            assertEquals(
                    List.of("n1", "n2"),
                    ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName(
                "a new message with the text of the unanswered question, when the client rewrites"
                        + " ids")
        void keepsANewMessageWithTheTextOfTheUnansweredQuestion() {
            List<Msg> conversation = List.of(user("u1", "continue"));
            List<Msg> incoming =
                    List.of(
                            user("c-1", "continue"),
                            user("n1", "continue"),
                            user("n2", "and now?"));

            // Nothing tells the copy from a new message, so nothing is cut.
            assertEquals(
                    List.of("c-1", "n1", "n2"),
                    ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName(
                "a new message with the text of the unanswered question, after a resend that keeps"
                        + " its id")
        void keepsANewMessageWithTheTextOfTheUnansweredQuestionAfterAResend() {
            List<Msg> conversation = List.of(user("u1", "continue"));
            List<Msg> incoming =
                    List.of(user("u1", "continue"), user("n1", "continue"), user("n2", "and now?"));

            assertEquals(
                    List.of("n1", "n2"),
                    ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("two new messages in a row with the texts of older user messages")
        void keepsNewMessagesWithTheTextsOfOlderOnes() {
            List<Msg> conversation =
                    List.of(user("u0", "x"), assistant("a0", "y"), user("u1", "continue"));
            List<Msg> incoming = List.of(user("n1", "x"), user("n2", "continue"));

            assertEquals(incoming, InputDelta.extract(conversation, incoming).messages());
        }

        @Test
        @DisplayName("a new message with the text of an older one, sent together with a result")
        void keepsANewMessageSentWithAResult() {
            List<Msg> conversation =
                    List.of(
                            user("u1", "yes"),
                            assistant("a1", "ok"),
                            user("u2", "run"),
                            toolCall("p-a2", "call_1"));
            List<Msg> incoming = List.of(user("n1", "yes"), clientToolResult("c-t1", "call_1"));

            assertEquals(
                    List.of("n1", "c-t1"),
                    ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("a result delivered again at the end does not cut the new messages in front")
        void aResultDeliveredAgainDoesNotCutNewMessages() {
            List<Msg> conversation =
                    List.of(
                            toolCall("p-a1", "call_1"),
                            toolResult("p-t1", "call_1"),
                            assistant("p-a2", "done"));
            List<Msg> incoming =
                    List.of(
                            user("n1", "first"),
                            user("n2", "second"),
                            clientToolResult("c-resume", "call_1"));

            assertEquals(
                    List.of("n1", "n2"),
                    ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("an edited message that keeps the id of the persisted one")
        void keepsAnEditedMessage() {
            List<Msg> conversation = List.of(user("u2", "run the report"));
            List<Msg> incoming = List.of(user("u2", "run the report for March"));

            assertEquals(incoming, InputDelta.extract(conversation, incoming).messages());
        }

        @Test
        @DisplayName(
                "ids that repeat all over the conversation, as with a client that numbers them")
        void keepsANewMessageUnderARepeatedId() {
            List<Msg> conversation =
                    List.of(user("1", "q1"), assistant("2", "r1"), user("1", "q2"));
            List<Msg> incoming = List.of(user("1", "q2"), user("3", "next"));

            assertEquals(incoming, InputDelta.extract(conversation, incoming).messages());
        }
    }

    @Nested
    @DisplayName("attachments of a user message")
    class Attachments {

        private static final String QUESTION = "what is this?";
        private static final String A = "https://example.com/a.png";
        private static final String C = "https://example.com/c.png";

        @Test
        @DisplayName(
                "the same words with another attachment, under other ids, when the client has no"
                        + " copy of the stored question")
        void keepsANewMessageWithAnotherAttachment() {
            List<List<String>> kept = List.of(List.of("n1"), List.of("n1"));

            assertEquals(kept, handedOver(Attachments::picture), "another picture");
            assertEquals(kept, handedOver(Attachments::data), "other data behind a picture");
            assertEquals(kept, handedOver(Attachments::document), "another document");
            assertEquals(kept, handedOver(Attachments::sound), "another recording");
            assertEquals(kept, handedOver(Attachments::clip), "another video");
            assertEquals(kept, handedOver(Attachments::file), "other data behind a data block");
        }

        @Test
        @DisplayName("the same attachment under other ids is still a copy of the stored question")
        void stillTakesTheSameAttachmentForACopy() {
            List<Msg> conversation =
                    List.of(
                            attached("u1", "a", Attachments::picture),
                            assistant("p-a1", "A cat."),
                            attached("u2", "b", Attachments::picture));

            // A retry of the question: nothing is handed over, the agent answers what it holds.
            assertTrue(
                    delta(
                                    conversation,
                                    List.of(
                                            attached("x1", "a", Attachments::picture),
                                            assistant("c-a1", "A cat."),
                                            attached("x2", "b", Attachments::picture)))
                            .isEmpty());
        }

        @Test
        @DisplayName("a message that keeps its id but carries another attachment is new input")
        void keepsAMessageThatKeepsItsIdWithAnotherAttachment() {
            List<Msg> conversation =
                    List.of(attached("u1", "a", Attachments::picture), assistant("p-a1", "A cat."));

            assertEquals(
                    List.of("u1"),
                    ids(delta(conversation, List.of(attached("u1", "c", Attachments::picture)))),
                    "with text: the stored question is not handed over again");
            // The client resends the stored question under its id and writes a new one under the
            // same id: only the new picture is handed over.
            assertEquals(
                    List.of("https://example.com/c"),
                    pictures(
                            delta(
                                    List.of(attached("u1", "a", Attachments::picture)),
                                    List.of(
                                            attached("u1", "a", Attachments::picture),
                                            attached("u1", "c", Attachments::picture)))));
            // Without text the copy is known by its id alone, but the attachment has to be the
            // same one.
            List<Msg> textless =
                    List.of(user("u0", "hi"), image("img", A), assistant("p-a0", "done"));
            assertEquals(
                    List.of("img", "n1"),
                    ids(delta(textless, List.of(image("img", C), user("n1", "next")))));
        }

        @Test
        @DisplayName(
                "a message that keeps its id and words but sends its attachment in another way is"
                        + " new input")
        void keepsAMessageThatKeepsItsIdWithAnAttachmentOfAnotherKind() {
            List<Msg> byAddress =
                    List.of(attached("u1", "a", Attachments::picture), assistant("p-a1", "A cat."));
            List<Msg> byData =
                    List.of(attached("u1", "a", Attachments::data), assistant("p-a1", "A cat."));

            assertEquals(
                    List.of("u1"),
                    ids(delta(byAddress, List.of(attached("u1", "a", Attachments::data)))),
                    "a picture by address is sent again as data");
            assertEquals(
                    List.of("u1"),
                    ids(delta(byData, List.of(attached("u1", "a", Attachments::picture)))),
                    "the other way round");
        }

        @Test
        @DisplayName("an attachment of a source kind the middleware does not know")
        void goesByEqualityWhereTheSourceKindIsUnknown() {
            Function<String, ContentBlock> opaque =
                    name -> ImageBlock.builder().source(new OpaqueSource(name)).build();
            List<Msg> conversation =
                    List.of(
                            attached("u1", "a", opaque),
                            assistant("p-a1", "A cat."),
                            attached("u2", "b", opaque));

            // Equal sources are the same attachment; where they are not, nothing tells them
            // apart, so the new message is kept.
            assertTrue(
                    delta(
                                    conversation,
                                    List.of(
                                            attached("x1", "a", opaque),
                                            assistant("c-a1", "A cat."),
                                            attached("x2", "b", opaque)))
                            .isEmpty());
            assertEquals(
                    List.of("n1"),
                    ids(
                            delta(
                                    conversation,
                                    List.of(
                                            attached("x1", "a", opaque),
                                            assistant("c-a1", "A cat."),
                                            attached("n1", "c", opaque)))));
            // Under the same id the id decides, whether the sources are equal or not.
            List<Msg> first = List.of(attached("u1", "a", opaque), assistant("p-a1", "A cat."));
            assertEquals(
                    List.of("n1"),
                    ids(delta(first, List.of(attached("u1", "a", opaque), user("n1", "next")))));
            assertEquals(
                    List.of("n1"),
                    ids(delta(first, List.of(attached("u1", "c", opaque), user("n1", "next")))));
        }

        /**
         * What reaches the agent when a client that has no copy of the stored question resends
         * what it holds and then writes the same words with another attachment: first while the
         * stored question is unanswered, then after an answer the client never got.
         */
        private static List<List<String>> handedOver(Function<String, ContentBlock> attachment) {
            List<List<String>> handed = new ArrayList<>();
            for (String answer : Arrays.<String>asList(null, "A dog.")) {
                List<Msg> conversation =
                        new ArrayList<>(
                                List.of(
                                        attached("u1", "a", attachment),
                                        assistant("p-a1", "A cat."),
                                        attached("u2", "b", attachment)));
                if (answer != null) {
                    conversation.add(assistant("p-a2", answer));
                }
                handed.add(
                        ids(
                                delta(
                                        conversation,
                                        List.of(
                                                attached("x1", "a", attachment),
                                                assistant("c-a1", "A cat."),
                                                attached("n1", "c", attachment)))));
            }
            return handed;
        }

        /** The question with an attachment named by a letter of its own. */
        private static Msg attached(
                String id, String name, Function<String, ContentBlock> attachment) {
            return message(id, MsgRole.USER, text(QUESTION), attachment.apply(name));
        }

        private static ContentBlock picture(String name) {
            return ImageBlock.builder()
                    .source(new URLSource("https://example.com/" + name))
                    .build();
        }

        private static ContentBlock data(String name) {
            return ImageBlock.builder()
                    .source(new Base64Source("image/png", "data-" + name))
                    .build();
        }

        private static ContentBlock document(String name) {
            return DocumentBlock.builder().source(new FileIdSource("agui", "file-" + name)).build();
        }

        private static ContentBlock sound(String name) {
            return AudioBlock.builder()
                    .source(new URLSource("https://example.com/" + name + ".wav"))
                    .build();
        }

        private static ContentBlock clip(String name) {
            return VideoBlock.builder()
                    .source(new URLSource("https://example.com/" + name + ".mp4"))
                    .build();
        }

        private static ContentBlock file(String name) {
            return DataBlock.builder().source(new FileIdSource("agui", "file-" + name)).build();
        }
    }

    @Nested
    @DisplayName("messages the client does not show")
    class HiddenMessages {

        @Test
        @DisplayName("a message of the client in front of the resent question")
        void findsTheQuestionBehindAMessageInFront() {
            List<Msg> conversation = List.of(user("u1", "hello"), assistant("p-a1", "answer"));
            List<Msg> incoming =
                    List.of(
                            message("s1", MsgRole.SYSTEM, text("be brief")),
                            user("u1", "hello"),
                            user("u2", "next"));

            assertEquals(List.of("u2"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("an old tool result in front of the resent question")
        void findsTheQuestionBehindAnOldToolResult() {
            List<Msg> conversation =
                    List.of(
                            user("u1", "q"),
                            toolCall("p-a1", "call_0"),
                            toolResult("p-t1", "call_0"),
                            user("u4", "no"),
                            assistant("p-a4", "ok"));
            List<Msg> incoming =
                    List.of(toolResult("c-old", "call_0"), user("u4", "no"), user("c-5", "next"));

            assertEquals(
                    List.of("c-5"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("a reminder the framework added, resent as a plain user message")
        void dropsAResentReminder() {
            List<Msg> conversation =
                    List.of(
                            user("u1", "hello"),
                            assistant("p-a1", "done"),
                            reminder("<system-reminder>A task finished.</system-reminder>"));
            // A transcript rebuilt from the conversation holds the reminder without its marker.
            Msg copy =
                    message(
                            "agui-reminder",
                            MsgRole.USER,
                            text("<system-reminder>A task finished.</system-reminder>"));
            List<Msg> incoming =
                    List.of(
                            user("u1", "hello"),
                            assistant("c-a1", "done"),
                            copy,
                            user("c-2", "next"));

            assertEquals(
                    List.of("c-2"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("a new message with the text of a reminder is kept when nothing is repeated")
        void keepsAFreshMessageWithTheTextOfAReminder() {
            String text = "<system-reminder>A task finished.</system-reminder>";
            List<Msg> conversation =
                    List.of(user("u1", "hello"), assistant("p-a1", "done"), reminder(text));
            List<Msg> incoming = List.of(user("c-1", text));

            InputDelta.Result result = InputDelta.extract(conversation, incoming);

            assertEquals(incoming, result.messages());
            assertTrue(!result.overlapFound());
        }

        @Test
        @DisplayName(
                "a new message with the text of a reminder is kept when it does not stand where the"
                        + " conversation has the reminder")
        void keepsAFreshMessageWithTheTextOfAReminderBehindANewMessage() {
            String text = "<system-reminder>A task finished.</system-reminder>";
            List<Msg> conversation =
                    List.of(user("u1", "hello"), assistant("p-a1", "done"), reminder(text));

            List<Msg> result =
                    delta(
                            conversation,
                            List.of(
                                    user("u1", "hello"),
                                    assistant("c-a1", "done"),
                                    user("c-1", "next"),
                                    user("c-2", text)));

            assertEquals(List.of("c-1", "c-2"), ids(result));
        }

        @Test
        @DisplayName("a copy of a reminder behind the copy of a waiting tool call is left out")
        void leavesACopyOfAReminderOutWhileACallWaits() {
            String text = "<system-reminder>A task finished.</system-reminder>";
            List<Msg> conversation =
                    List.of(user("u1", "hello"), toolCall("p-a1", "call_1"), reminder(text));
            List<Msg> incoming =
                    List.of(
                            user("u1", "hello"),
                            clientToolCall("c-a1", "call_1"),
                            user("c-2", text));

            InputDelta.Result result = InputDelta.extract(conversation, incoming, null, true);

            assertTrue(
                    result.messages().isEmpty(),
                    "the copy neither reaches the agent nor cancels the waiting call");
            assertEquals(
                    List.of("call_1"),
                    result.leftWaiting().stream().map(ToolUseBlock::getId).toList());
        }

        @Test
        @DisplayName(
                "the text of a reminder that comes with a picture is new input while a call waits")
        void keepsTheTextOfAReminderThatComesWithAPicture() {
            String text = "<system-reminder>A task finished.</system-reminder>";
            List<Msg> conversation =
                    List.of(user("u1", "hello"), toolCall("p-a1", "call_1"), reminder(text));
            // The stored reminder has no picture, so this message is not a copy of it.
            Msg withPicture = written("c-2", text, "c.png");
            List<Msg> incoming =
                    List.of(user("u1", "hello"), clientToolCall("c-a1", "call_1"), withPicture);

            InputDelta.Result result = InputDelta.extract(conversation, incoming, null, true);

            List<Msg> messages = result.messages();
            assertEquals(2, messages.size(), "a cancelled result, then the message");
            assertIsCancelledResult(messages.get(0), "call_1");
            assertSame(withPicture, messages.get(1));
            assertTrue(result.leftWaiting().isEmpty());
        }

        @Test
        @DisplayName("the text of a reminder with another picture than the stored one is new input")
        void keepsTheTextOfAReminderWithAnotherPicture() {
            String text = "<system-reminder>A task finished.</system-reminder>";
            List<Msg> conversation =
                    List.of(
                            user("u1", "hello"),
                            assistant("p-a1", "done"),
                            reminderWithPicture(text, "a.png"));
            List<Msg> incoming =
                    List.of(
                            user("u1", "hello"),
                            assistant("c-a1", "done"),
                            written("c-1", text, "b.png"),
                            user("c-2", "next"));

            assertEquals(List.of("c-1", "c-2"), ids(delta(conversation, incoming)));
        }

        @Test
        @DisplayName("a copy of a reminder carries the same picture as the stored one")
        void leavesACopyOfAReminderWithTheSamePictureOut() {
            String text = "<system-reminder>A task finished.</system-reminder>";
            List<Msg> conversation =
                    List.of(
                            user("u1", "hello"),
                            assistant("p-a1", "done"),
                            reminderWithPicture(text, "a.png"));
            List<Msg> incoming =
                    List.of(
                            user("u1", "hello"),
                            assistant("c-a1", "done"),
                            written("c-1", text, "a.png"),
                            user("c-2", "next"));

            assertEquals(List.of("c-2"), ids(delta(conversation, incoming)));
        }

        @Test
        @DisplayName("the text of a reminder is new input when the stored one has a picture")
        void keepsTheTextOfAReminderWhenItsPictureIsMissing() {
            String text = "<system-reminder>A task finished.</system-reminder>";
            List<Msg> conversation =
                    List.of(
                            user("u1", "hello"),
                            assistant("p-a1", "done"),
                            reminderWithPicture(text, "a.png"));
            // The stored reminder has a picture, so a message of its text alone is not a copy.
            List<Msg> incoming =
                    List.of(
                            user("u1", "hello"),
                            assistant("c-a1", "done"),
                            user("c-1", text),
                            user("c-2", "next"));

            assertEquals(List.of("c-1", "c-2"), ids(delta(conversation, incoming)));
        }

        @Test
        @DisplayName("a copy of a reminder the harness wrote as two text blocks is left out as one")
        void leavesACopyOfAReminderOfTwoTextBlocksOut() {
            String provenance = "Automated background event from scheduler. This is context.";
            String hint = "The export finished.";
            // The harness writes a provenance sentence and the hint as two text blocks.
            Msg stored =
                    Msg.builder()
                            .role(MsgRole.USER)
                            .name("system")
                            .content(List.of(text(provenance), text(hint)))
                            .metadata(Map.of("synthetic", true))
                            .build();
            List<Msg> conversation =
                    List.of(user("u1", "hello"), toolCall("p-a1", "call_1"), stored);
            // A rebuilt transcript joins them into one text block.
            List<Msg> incoming =
                    List.of(
                            user("u1", "hello"),
                            clientToolCall("c-a1", "call_1"),
                            user("c-2", provenance + "\n" + hint));

            InputDelta.Result result = InputDelta.extract(conversation, incoming, null, true);

            assertTrue(
                    result.messages().isEmpty(),
                    "the copy neither reaches the agent nor cancels the waiting call");
            assertEquals(
                    List.of("call_1"),
                    result.leftWaiting().stream().map(ToolUseBlock::getId).toList());
        }

        @Test
        @DisplayName("a copy of a reminder the client splits into two text blocks is left out")
        void leavesACopyOfAReminderSplitInTwoTextBlocksOut() {
            List<Msg> conversation =
                    List.of(
                            user("u1", "hello"),
                            toolCall("p-a1", "call_1"),
                            reminder("First line.\nSecond line."));
            Msg split = message("c-2", MsgRole.USER, text("First line."), text("Second line."));
            List<Msg> incoming =
                    List.of(user("u1", "hello"), clientToolCall("c-a1", "call_1"), split);

            InputDelta.Result result = InputDelta.extract(conversation, incoming, null, true);

            assertTrue(
                    result.messages().isEmpty(),
                    "the copy neither reaches the agent nor cancels the waiting call");
            assertEquals(
                    List.of("call_1"),
                    result.leftWaiting().stream().map(ToolUseBlock::getId).toList());
        }

        @Test
        @DisplayName("a copy of a reminder with the picture in front of the text is left out")
        void leavesACopyOfAReminderWithThePictureFirstOut() {
            String text = "<system-reminder>A task finished.</system-reminder>";
            List<Msg> conversation =
                    List.of(
                            user("u1", "hello"),
                            toolCall("p-a1", "call_1"),
                            reminderWithPicture(text, "a.png"));
            // The converter sends the attachments of a message in front of its text.
            Msg copy = message("c-2", MsgRole.USER, picture("a.png"), text(text));
            List<Msg> incoming =
                    List.of(user("u1", "hello"), clientToolCall("c-a1", "call_1"), copy);

            InputDelta.Result result = InputDelta.extract(conversation, incoming, null, true);

            assertTrue(
                    result.messages().isEmpty(),
                    "the copy neither reaches the agent nor cancels the waiting call");
            assertEquals(
                    List.of("call_1"),
                    result.leftWaiting().stream().map(ToolUseBlock::getId).toList());
        }

        /** A user message with a text and a picture. */
        private static Msg written(String id, String text, String picture) {
            return message(id, MsgRole.USER, text(text), picture(picture));
        }

        /** A picture, as a block. */
        private static ContentBlock picture(String name) {
            return image("i-" + name, "https://example.com/" + name).getContent().get(0);
        }

        /** A reminder the framework added, with a picture behind its text. */
        private static Msg reminderWithPicture(String text, String picture) {
            return Msg.builder()
                    .role(MsgRole.USER)
                    .name("system")
                    .content(List.of(text(text), picture(picture)))
                    .metadata(Map.of(Msg.METADATA_SYNTHETIC, true))
                    .build();
        }

        @Test
        @DisplayName("a copy of a reminder behind a resume entry is left out")
        void leavesACopyOfAReminderOutBehindAResumeEntry() {
            String text = "<system-reminder>A task finished.</system-reminder>";
            List<Msg> conversation =
                    List.of(user("u1", "hello"), toolCall("p-a1", "call_1"), reminder(text));
            // A client that keeps the tool call and its result together puts the copy behind it.
            List<Msg> incoming =
                    List.of(
                            user("u1", "hello"),
                            clientToolCall("c-a1", "call_1"),
                            clientToolResult("c-t1", "call_1"),
                            user("c-2", text));

            assertEquals(
                    List.of("c-t1"),
                    ids(InputDelta.extract(conversation, incoming, null, true).messages()));
        }

        @Test
        @DisplayName("an approval in front of a copy of a reminder reaches the agent, the copy not")
        void keepsAnApprovalAheadOfACopyOfAReminder() {
            String text = "<system-reminder>A task finished.</system-reminder>";
            List<Msg> conversation =
                    List.of(user("u1", "hello"), askingToolCall("p-a1", "call_1"), reminder(text));
            List<Msg> incoming =
                    List.of(
                            user("u1", "hello"),
                            approval("c-confirm", "lookup", "call_1"),
                            user("c-2", text));

            assertEquals(List.of("c-confirm"), ids(delta(conversation, incoming)));
        }

        @Test
        @DisplayName("an approval is kept also when a reminder has the text it carries")
        void keepsAnApprovalWithTheTextOfAReminder() {
            List<Msg> conversation =
                    List.of(
                            user("u1", "hello"),
                            askingToolCall("p-a1", "call_1"),
                            reminder("approved"));
            List<Msg> incoming =
                    List.of(user("u1", "hello"), approval("c-confirm", "lookup", "call_1"));

            assertEquals(List.of("c-confirm"), ids(delta(conversation, incoming)));
        }

        @Test
        @DisplayName("a copy of a reminder is left out also when the reply before it is not resent")
        void leavesACopyOfAReminderOutWhenTheReplyIsNotResent() {
            String text = "<system-reminder>A task finished.</system-reminder>";
            List<Msg> conversation =
                    List.of(user("u1", "hello"), assistant("p-a1", "done"), reminder(text));
            // A regenerate drops the reply but keeps what the client holds behind it.
            List<Msg> result = delta(conversation, List.of(user("u1", "hello"), user("c-1", text)));

            assertEquals(1, result.size());
            assertEquals("hello", result.get(0).getTextContent());
            assertNotEquals("c-1", result.get(0).getId());
        }

        @Test
        @DisplayName("copies of several reminders are left out in order")
        void leavesCopiesOfSeveralRemindersOutInOrder() {
            String first = "<system-reminder>A task finished.</system-reminder>";
            String second = "<system-reminder>Another task finished.</system-reminder>";
            List<Msg> conversation =
                    List.of(
                            user("u1", "hello"),
                            assistant("p-a1", "done"),
                            reminder(first),
                            reminder(second));
            List<Msg> incoming =
                    List.of(
                            user("u1", "hello"),
                            assistant("c-a1", "done"),
                            user("c-1", first),
                            user("c-2", second),
                            user("c-3", "next"));

            assertEquals(List.of("c-3"), ids(delta(conversation, incoming)));
        }

        @Test
        @DisplayName("a copy of a textless message that has text added was edited, not resent")
        void keepsAnEditedTextlessMessage() {
            List<Msg> conversation =
                    List.of(
                            user("u1", "look"),
                            message("u-img", MsgRole.USER, image()),
                            assistant("p-a1", "done"));
            Msg edited = message("u-img", MsgRole.USER, image(), text("what is in this picture?"));

            assertEquals(
                    List.of("u-img", "u2"),
                    ids(
                            InputDelta.extract(conversation, List.of(edited, user("u2", "next")))
                                    .messages()));
        }

        @Test
        @DisplayName("the same text with other attachments is another message")
        void keepsAMessageWithOtherAttachments() {
            Msg withPicture = message("u1", MsgRole.USER, text("look"), image());
            List<Msg> conversation = List.of(withPicture, assistant("p-a1", "seen"));
            Msg withoutPicture = message("u1", MsgRole.USER, text("look"));

            assertEquals(
                    List.of("u1"),
                    ids(InputDelta.extract(conversation, List.of(withoutPicture)).messages()));
        }

        @Test
        @DisplayName("the tool calls and results of a tool run between the question and the end")
        void stepsOverAToolRun() {
            List<Msg> conversation = new ArrayList<>(List.of(user("u1", "q")));
            for (int i = 0; i < 100; i++) {
                conversation.add(toolCall("p-a" + i, "call_" + i));
                conversation.add(toolResult("p-t" + i, "call_" + i));
            }
            List<Msg> incoming = List.of(user("u1", "q"), user("u2", "next"));

            assertEquals(List.of("u2"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("a tool run longer than what is passed over: the input is left alone")
        void stopsPassingOverToolRunsAtSomePoint() {
            List<Msg> conversation = new ArrayList<>(List.of(user("u1", "q")));
            for (int i = 0; i < 300; i++) {
                conversation.add(toolCall("p-a" + i, "call_" + i));
                conversation.add(toolResult("p-t" + i, "call_" + i));
            }
            List<Msg> incoming = List.of(user("u1", "q"), user("u2", "next"));

            assertEquals(incoming, InputDelta.extract(conversation, incoming).messages());
        }

        @Test
        @DisplayName("a reply that never reached the client")
        void findsTheQuestionBehindAReplyTheClientLacks() {
            List<Msg> conversation = List.of(user("u1", "hello"), assistant("p-a1", "answer"));

            assertEquals(
                    List.of("u2"),
                    ids(
                            InputDelta.extract(
                                            conversation,
                                            List.of(user("u1", "hello"), user("u2", "next")))
                                    .messages()));
            // With nothing new the question is answered again.
            List<Msg> again =
                    InputDelta.extract(conversation, List.of(user("u1", "hello"))).messages();
            assertEquals(1, again.size());
            assertEquals("hello", again.get(0).getTextContent());
            assertNotEquals("u1", again.get(0).getId());
        }

        @Test
        @DisplayName("the message the agent writes after the user interrupts it")
        void findsTheQuestionBehindTheRecoveryMessage() {
            List<Msg> conversation =
                    List.of(
                            user("u1", "hello"),
                            assistant("p-a1", "Hello wor"),
                            assistant("p-a2", "I noticed that you have interrupted me."));

            assertEquals(
                    List.of("u2"),
                    ids(
                            InputDelta.extract(
                                            conversation,
                                            List.of(user("u1", "hello"), user("u2", "a joke")))
                                    .messages()));
        }

        @Test
        @DisplayName("a conversation that ends with reasoning only")
        void findsTheQuestionBehindReasoning() {
            List<Msg> conversation = List.of(user("u1", "q"), reasoning("p-r1", "plan"));

            assertEquals(
                    List.of("u2"),
                    ids(
                            InputDelta.extract(
                                            conversation,
                                            List.of(
                                                    user("u1", "q"),
                                                    reasoning("client-r", "plan"),
                                                    user("u2", "next")))
                                    .messages()));
            // The resent reasoning is not new: without the new message the question is answered
            // again.
            List<Msg> again =
                    InputDelta.extract(
                                    conversation,
                                    List.of(user("u1", "q"), reasoning("client-r", "plan")))
                            .messages();
            assertEquals(1, again.size());
            assertEquals("q", again.get(0).getTextContent());
        }

        @Test
        @DisplayName("a reminder the harness adds under a key of its own")
        void skipsAReminderTheHarnessAdds() {
            Msg reminder =
                    Msg.builder()
                            .role(MsgRole.USER)
                            .name("scheduler")
                            .textContent("Automated background event from scheduler.")
                            .metadata(Map.of("synthetic", true))
                            .build();
            List<Msg> conversation =
                    List.of(user("u1", "hello"), assistant("p-a1", "done"), reminder);

            List<Msg> result =
                    InputDelta.extract(
                                    conversation,
                                    List.of(user("u1", "hello"), assistant("c-a1", "done")))
                            .messages();

            assertEquals(1, result.size());
            assertEquals("hello", result.get(0).getTextContent());
        }

        @Test
        @DisplayName("a part of the conversation older than the messages examined")
        void leavesAnEarlyPartAlone() {
            List<Msg> conversation = new ArrayList<>();
            List<Msg> incoming = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                conversation.add(user("u" + i, "turn " + i));
                conversation.add(assistant("p-a" + i, "answer " + i));
            }
            for (int i = 0; i < 3; i++) {
                incoming.add(user("u" + i, "turn " + i));
                incoming.add(assistant("c-a" + i, "answer " + i));
            }
            incoming.add(user("new", "go"));

            assertEquals(incoming, InputDelta.extract(conversation, incoming).messages());
        }
    }

    @Nested
    @DisplayName("tool results")
    class ToolResults {

        @Test
        @DisplayName("when a call is cancelled, the results come in front of the new message")
        void putsTheResultsInFrontOfTheNewMessage() {
            List<Msg> conversation = List.of(toolCall("p-a1", "", "call_1", "call_2"));
            List<Msg> incoming =
                    List.of(user("c-2", "skip the other one"), clientToolResult("c-t1", "call_1"));

            List<Msg> result = deltaWithRecovery(conversation, incoming);

            assertEquals(3, result.size());
            assertEquals("c-t1", result.get(0).getId());
            assertIsCancelledResult(result.get(1), "call_2");
            assertEquals("c-2", result.get(2).getId());
        }

        @Test
        @DisplayName("a result that shares its message with text, or sits in an assistant message")
        void addsNothingWhenTheResultArrivesInAnotherShape() {
            List<Msg> conversation = List.of(user("u1", "hello"), toolCall("p-a1", "call_1"));
            List<Msg> withText =
                    List.of(message("c-mix", MsgRole.TOOL, text("partly"), resultBlock("call_1")));
            List<Msg> inReply = List.of(message("c-a", MsgRole.ASSISTANT, resultBlock("call_1")));

            assertEquals(
                    List.of("c-mix"), ids(InputDelta.extract(conversation, withText).messages()));
            assertEquals(List.of("c-a"), ids(InputDelta.extract(conversation, inReply).messages()));
        }

        @Test
        @DisplayName("nothing is added while a call waits for the user's approval")
        void addsNothingWhileACallWaitsForApproval() {
            List<Msg> conversation = List.of(user("u1", "q"), askingToolCall("p-a1", "call_1"));
            List<Msg> incoming = List.of(user("c-1", "hello"));

            assertEquals(
                    List.of("c-1"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName(
                "a result the agent waits for reaches it in front of the copy of the tool call")
        void keepsAnAwaitedResultSentBeforeTheToolCallCopy() {
            List<Msg> conversation = List.of(user("u1", "hello"), toolCall("p-a1", "call_1"));
            List<Msg> incoming =
                    List.of(clientToolResult("c-t1", "call_1"), clientToolCall("c-a1", "call_1"));

            assertEquals(
                    List.of("c-t1"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("an approval the client sends in front of the transcript reaches the agent")
        void keepsAnApprovalSentInFrontOfTheTranscript() {
            List<Msg> conversation = List.of(user("u1", "q"), askingToolCall("p-a1", "call_1"));
            List<Msg> incoming =
                    List.of(approval("c-confirm", "lookup", "call_1"), user("u1", "q"));

            assertEquals(List.of("c-confirm"), ids(delta(conversation, incoming)));
        }

        @Test
        @DisplayName("an approval that no call needs is left out in front of the transcript")
        void leavesAnApprovalOutThatNoCallNeeds() {
            List<Msg> conversation = List.of(user("u1", "q"), toolCall("p-a1", "call_1"));
            List<Msg> incoming =
                    List.of(
                            approval("c-confirm", "lookup", "call_9"),
                            user("u1", "q"),
                            user("c-2", "later"));

            List<Msg> result = deltaWithRecovery(conversation, incoming);

            assertEquals(2, result.size());
            assertIsCancelledResult(result.get(0), "call_1");
            assertEquals("c-2", result.get(1).getId());
        }

        @Test
        @DisplayName("without recovery, a new message does not cancel a waiting call")
        void leavesACallWaitingUnderANewMessageWithoutRecovery() {
            List<Msg> conversation = List.of(user("u1", "q"), toolCall("p-a1", "call_1"));
            List<Msg> incoming = List.of(user("c-1", "forget it, just answer"));

            // Nothing stands in for the result, so the agent refuses the message as it does
            // without the middleware.
            assertEquals(incoming, InputDelta.extract(conversation, incoming).messages());
        }

        @Test
        @DisplayName("without recovery, nothing stands in for the second call's result")
        void addsNothingForTheSecondCallWithoutRecovery() {
            List<Msg> conversation = List.of(toolCall("p-a1", "", "call_1", "call_2"));
            List<Msg> incoming =
                    List.of(clientToolResult("c-t1", "call_1"), user("c-2", "skip the other one"));

            assertEquals(
                    List.of("c-t1", "c-2"),
                    ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("a new message while a tool call waits for its result cancels the call")
        void cancelsACallTheUserMovedPast() {
            List<Msg> conversation = List.of(user("u1", "q"), toolCall("p-a1", "call_1"));
            List<Msg> incoming = List.of(user("c-1", "forget it, just answer"));

            List<Msg> result = deltaWithRecovery(conversation, incoming);

            assertEquals(2, result.size());
            assertIsCancelledResult(result.get(0), "call_1");
            assertEquals("c-1", result.get(1).getId());
        }

        @Test
        @DisplayName("the cancelled result follows the tool call, so it comes first")
        void cancelsTheCallAfterAResendOfTheTranscript() {
            List<Msg> conversation = List.of(user("u1", "q"), toolCall("p-a1", "call_1"));
            List<Msg> incoming =
                    List.of(
                            user("u1", "q"),
                            clientToolCall("c-a1", "call_1"),
                            user("c-2", "later"));

            List<Msg> result = deltaWithRecovery(conversation, incoming);

            assertEquals(2, result.size());
            assertIsCancelledResult(result.get(0), "call_1");
            assertEquals("c-2", result.get(1).getId());
        }

        @Test
        @DisplayName("a call that got its result is not cancelled, wherever the result stands")
        void keepsACallThatGotItsResult() {
            List<Msg> conversation = List.of(user("u1", "q"), toolCall("p-a1", "call_1"));
            List<Msg> incoming =
                    List.of(user("c-1", "and also"), clientToolResult("c-t1", "call_1"));

            assertEquals(
                    List.of("c-1", "c-t1"),
                    ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("with results only, a call without its result is left waiting")
        void leavesACallWaitingWhenOnlyResultsArrive() {
            List<Msg> conversation = List.of(toolCall("p-a1", "", "call_1", "call_2"));
            List<Msg> incoming = List.of(clientToolResult("c-t1", "call_1"));

            assertEquals(
                    List.of("c-t1"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("with a new message, a second call without its result is cancelled")
        void cancelsTheCallThatGotNoResultNextToANewMessage() {
            List<Msg> conversation = List.of(toolCall("p-a1", "", "call_1", "call_2"));
            List<Msg> incoming =
                    List.of(clientToolResult("c-t1", "call_1"), user("c-2", "skip the other one"));

            List<Msg> result = deltaWithRecovery(conversation, incoming);

            assertEquals(3, result.size());
            assertEquals("c-t1", result.get(0).getId());
            assertIsCancelledResult(result.get(1), "call_2");
            assertEquals("c-2", result.get(2).getId());
        }

        @Test
        @DisplayName("a call that waits for the user's approval is not cancelled")
        void doesNotCancelACallWaitingForApproval() {
            List<Msg> conversation = List.of(user("u1", "q"), askingToolCall("p-a1", "call_1"));
            List<Msg> incoming = List.of(user("c-1", "hello"));

            assertEquals(
                    List.of("c-1"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("a result of a call the conversation already holds the answer to")
        void dropsAResultThatWasAnswered() {
            List<Msg> conversation =
                    List.of(
                            user("u1", "hello"),
                            toolCall("p-a1", "call_1"),
                            toolResult("p-t1", "call_1"),
                            assistant("p-a2", "done"));
            List<Msg> incoming =
                    List.of(user("u2", "again"), clientToolResult("c-resume", "call_1"));

            assertEquals(List.of("u2"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("a result of a call the agent never made, while it waits for none")
        void dropsAResultOfAnUnknownCall() {
            List<Msg> conversation = List.of(user("u1", "hello"), assistant("p-a1", "done"));
            List<Msg> incoming =
                    List.of(clientToolResult("c-tx", "call_unknown"), user("u2", "next"));

            assertEquals(List.of("u2"), ids(InputDelta.extract(conversation, incoming).messages()));
        }
    }

    @Nested
    @DisplayName("several input messages that repeat one conversation message")
    class Counterparts {

        @Test
        @DisplayName("a transcript that ends in two user messages, under other ids")
        void cutsAlikeUserMessagesThatLineUp() {
            List<Msg> conversation =
                    List.of(
                            user("u3", "thanks"),
                            assistant("p-a3", "sure"),
                            user("u4", "and now?"),
                            user("u5", "continue"));
            List<Msg> incoming =
                    List.of(
                            user("c-2", "thanks"),
                            assistant("c-a3", "sure"),
                            user("c-4", "and now?"),
                            user("c-5", "continue"),
                            user("n1", "no"));

            assertEquals(List.of("n1"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("a reply the client splits into a text message and a tool call message")
        void takesTheLastPartOfASplitReply() {
            List<Msg> conversation =
                    List.of(user("u1", "hello"), toolCall("p-a1", "let me check", "call_1"));
            List<Msg> incoming =
                    List.of(
                            user("u1", "hello"),
                            assistant("c-text", "let me check"),
                            clientToolCall("c-call", "call_1"),
                            clientToolResult("c-t1", "call_1"));

            assertEquals(
                    List.of("c-t1"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("the same, with the tool call message in front of the text message")
        void takesTheLastPartOfASplitReplyTheOtherWayRound() {
            List<Msg> conversation =
                    List.of(user("u1", "hello"), toolCall("p-a1", "let me check", "call_1"));
            List<Msg> incoming =
                    List.of(
                            user("u1", "hello"),
                            clientToolCall("c-call", "call_1"),
                            assistant("c-text", "let me check"),
                            clientToolResult("c-t1", "call_1"));

            assertEquals(
                    List.of("c-t1"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName(
                "a resend that starts at a reply the client splits into reasoning and text, when"
                        + " the client has no copy of the question behind it")
        void takesTheTextOfASplitReplyThatStartsTheResend() {
            List<Msg> conversation =
                    List.of(
                            user("u1", "q"),
                            reasoning("p-r", "plan"),
                            assistant("p-a1", "done"),
                            user("u2", "later"));

            // The reasoning is no pair, so the text copy stands first: nothing is handed over and
            // the agent answers the question it holds.
            assertTrue(
                    delta(conversation, List.of(reasoning("c-r", "plan"), assistant("done")))
                            .isEmpty());
        }

        @Test
        @DisplayName("a message the client sends twice under its id")
        void takesTheLastCopyOfAMessageSentTwice() {
            List<Msg> conversation = List.of(user("m1", "m1"), user("m2", "m2"));
            List<Msg> incoming =
                    List.of(user("m2", "m2"), user("m3", "m3"), user("m2", "m2"), user("m4", "m4"));

            assertEquals(List.of("m4"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName(
                "among user messages that are alike, the copy that lines up is the counterpart")
        void takesTheCopyThatLinesUp() {
            List<Msg> conversation =
                    List.of(user("u1", "go"), assistant("p-a1", "OK"), user("u2", "go"));
            List<Msg> incoming =
                    List.of(
                            user("c-1", "go"),
                            assistant("c-a1", "OK"),
                            user("c-2", "go"),
                            user("n1", "go"),
                            user("n2", "stop"));

            assertEquals(
                    List.of("n1", "n2"),
                    ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("the same text under another role is not the same message")
        void doesNotMatchAnotherRole() {
            List<Msg> conversation = List.of(user("u1", "q"), assistant("p-a1", "done"));
            List<Msg> incoming = List.of(user("n1", "done"));

            assertEquals(incoming, InputDelta.extract(conversation, incoming).messages());
        }
    }

    @Nested
    @DisplayName("odd input")
    class OddInput {

        @Test
        @DisplayName("null entries")
        void skipsNullEntries() {
            List<Msg> conversation = List.of(user("u1", "hello"), assistant("p-a1", "done"));
            List<Msg> incoming = new ArrayList<>(List.of(user("u1", "hello"), user("u2", "again")));
            incoming.add(1, null);

            // What is passed on is not touched, the null entry included.
            assertEquals(
                    Arrays.asList(null, "u2"),
                    ids(InputDelta.extract(conversation, incoming).messages()));

            List<Msg> incomingAlone = List.of(user("n1", "again"));
            assertEquals(
                    incomingAlone,
                    InputDelta.extract(Arrays.asList(null, null), incomingAlone).messages());
            assertEquals(
                    List.of("u2"),
                    ids(
                            InputDelta.extract(
                                            Arrays.asList(
                                                    user("u1", "hello"),
                                                    assistant("p-a1", "done"),
                                                    null),
                                            List.of(
                                                    user("u1", "hello"),
                                                    assistant("c-a1", "done"),
                                                    user("u2", "next")))
                                    .messages()));
        }

        @Test
        @DisplayName("blank ids")
        void ignoresBlankIds() {
            List<Msg> conversation = List.of(user("", "q"), assistant(" ", "done"));
            List<Msg> incoming = List.of(user("", "q"), assistant("", "done"), user("", "next"));

            assertEquals(List.of(""), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("two textless messages that both come with a blank id")
        void keepsASecondTextlessMessageWithABlankId() {
            List<Msg> conversation = List.of(user("u1", "look"), image("", "a.png"));
            List<Msg> incoming =
                    List.of(user("u1", "look"), image("", "b.png"), user("u2", "next"));

            assertEquals(
                    List.of("", "u2"), ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("a conversation of a thousand turns")
        void handlesALongConversation() {
            List<Msg> conversation = new ArrayList<>();
            List<Msg> incoming = new ArrayList<>();
            for (int i = 0; i < 1000; i++) {
                conversation.add(user("h" + i, "turn " + i));
                conversation.add(assistant("p-a" + i, "answer " + i));
                incoming.add(user("h" + i, "turn " + i));
                incoming.add(assistant("c-a" + i, "answer " + i));
            }
            incoming.add(user("new-1", "first"));
            incoming.add(user("new-2", "second"));

            assertEquals(
                    List.of("new-1", "new-2"),
                    ids(InputDelta.extract(conversation, incoming).messages()));
        }

        @Test
        @DisplayName("the result is not changed by extracting again")
        void isStableWhenAppliedToItsOwnResult() {
            List<Msg> conversation =
                    List.of(
                            user("u1", "hello"),
                            assistant("p-a1", "hi"),
                            user("u2", "again"),
                            assistant("p-a2", "ok"));
            List<List<Msg>> inputs =
                    List.of(
                            List.of(
                                    user("u1", "hello"),
                                    assistant("c-a1", "hi"),
                                    user("u2", "again"),
                                    assistant("c-a2", "ok"),
                                    user("u3", "go")),
                            List.of(
                                    user("u1", "hello"),
                                    assistant("c-a1", "hi"),
                                    user("u2", "again"),
                                    assistant("c-a2", "ok")),
                            List.of(user("u9", "continue")),
                            List.of(user("u2", "again"), reasoning("c-r", "plan")));

            for (List<Msg> input : inputs) {
                List<Msg> once = InputDelta.extract(conversation, input).messages();

                assertEquals(
                        once,
                        InputDelta.extract(conversation, once).messages(),
                        "for the input " + ids(input));
            }
        }

        @Test
        @DisplayName("the message handed over again carries the fields of the original")
        void copiesTheFieldsOfTheReansweredPrompt() {
            ChatUsage usage = ChatUsage.builder().inputTokens(11).outputTokens(7).build();
            Msg persistedUser =
                    Msg.builder()
                            .id("u1")
                            .role(MsgRole.USER)
                            .name("alice")
                            .content(TextBlock.builder().text("what is the weather?").build())
                            .metadata(Map.of("source", "test"))
                            .timestamp("2026-10-05 12:00:00.000")
                            .usage(usage)
                            .build();
            List<Msg> conversation = List.of(persistedUser, assistant("p-a1", "it is sunny"));

            List<Msg> result =
                    InputDelta.extract(
                                    conversation,
                                    List.of(
                                            user("u1", "what is the weather?"),
                                            assistant("c-a1", "it is sunny")))
                            .messages();

            assertEquals(1, result.size());
            Msg restored = result.get(0);
            assertTrue(restored instanceof UserMessage, "the role's own type is kept");
            assertEquals("what is the weather?", restored.getTextContent());
            // The persisted message keeps its id: ids are keys in the journal and the transcript.
            assertNotEquals("u1", restored.getId());
            assertNotSame(persistedUser, restored);
            assertSame(usage, restored.getUsage());
            assertEquals("alice", restored.getName());
            assertEquals(Map.of("source", "test"), restored.getMetadata());
            assertNotSame(persistedUser.getMetadata(), restored.getMetadata());
            assertEquals("2026-10-05 12:00:00.000", restored.getTimestamp());
            assertEquals(List.of("u1", "p-a1"), ids(conversation), "the conversation is read-only");
        }
    }

    @Nested
    @DisplayName("properties on random input")
    class RandomInput {

        private static final long SEED = 20261201L;
        private static final int CASES = 1500;

        /** The seed of the pictures, drawn apart so that the cases keep their shape. */
        private static final long PICTURE_SEED = 20261202L;

        /** A small vocabulary, so that identical texts collide often. */
        private static final String[] WORDS = {
            "hi", "ok", "continue", "yes", "done", "no", "thanks"
        };

        @Test
        @DisplayName("no new message is lost when a new message cancels the waiting calls")
        void noNewMessageIsLostWhenWaitingCallsAreCancelled() {
            for (Case generated : cases()) {
                List<Msg> effective = deltaWithRecovery(generated.conversation, generated.input);

                for (Msg expected : generated.expected()) {
                    assertTrue(
                            contains(effective, expected),
                            () ->
                                    "case "
                                            + generated.id
                                            + " lost "
                                            + describe(expected)
                                            + "\n"
                                            + generated);
                }
            }
        }

        @Test
        @DisplayName("no new message is lost, whatever the client leaves out or rewrites")
        void noNewMessageIsLost() {
            for (Case generated : cases()) {
                List<Msg> effective = generated.extract();

                for (Msg expected : generated.expected()) {
                    assertTrue(
                            contains(effective, expected),
                            () ->
                                    "case "
                                            + generated.id
                                            + " lost "
                                            + describe(expected)
                                            + "\n"
                                            + generated);
                }
            }
        }

        @Test
        @DisplayName("nothing the client resends under its own id is handed over again")
        void nothingResentUnderItsIdIsRepeated() {
            for (Case generated : cases()) {
                if (!generated.idsKept) {
                    continue;
                }
                List<Msg> effective = generated.extract();

                for (int index : generated.resent) {
                    Msg resent = generated.input.get(index);
                    assertFalse(
                            contains(effective, resent),
                            () ->
                                    "case "
                                            + generated.id
                                            + " repeated "
                                            + describe(resent)
                                            + "\n"
                                            + generated);
                }
            }
        }

        @Test
        @DisplayName(
                "the arguments are left alone and the result does not change when extracted again")
        void argumentsAndResultAreStable() {
            for (Case generated : cases()) {
                List<Msg> conversation = List.copyOf(generated.conversation);
                List<Msg> input = List.copyOf(generated.input);
                List<Msg> effective = generated.extract();

                assertEquals(conversation, generated.conversation, () -> "case " + generated.id);
                assertEquals(input, generated.input, () -> "case " + generated.id);
                assertEquals(
                        effective,
                        InputDelta.extract(generated.conversation, effective).messages(),
                        () -> "case " + generated.id + "\n" + generated);
            }
        }

        /** One generated input with what the generator knows about it. */
        private record Case(
                int id,
                List<Msg> conversation,
                List<Msg> input,
                Set<Integer> resent,
                List<Msg> expected,
                boolean idsKept) {

            List<Msg> extract() {
                return InputDelta.extract(conversation, input).messages();
            }

            @Override
            public String toString() {
                return "conversation " + describe(conversation) + "\ninput " + describe(input);
            }
        }

        private static List<Case> cases() {
            Random random = new Random(SEED);
            List<Case> cases = new ArrayList<>();
            for (int id = 0; id < CASES; id++) {
                cases.add(generate(random, id));
            }
            return cases;
        }

        private static Case generate(Random random, int id) {
            // Whether a message comes with a picture is drawn from a source of its own, so that
            // the cases keep the shape they had before pictures were added
            Random pictures = new Random(PICTURE_SEED + id);
            List<Msg> conversation = new ArrayList<>();
            int calls = 0;
            int turns = 1 + random.nextInt(6);
            for (int turn = 0; turn < turns; turn++) {
                String question = pick(random);
                String reply = pick(random);
                int kind = random.nextInt(10);
                // Every third question comes with a picture of its own
                conversation.add(
                        pictures.nextInt(3) == 0
                                ? pictured("u" + turn, question, "picture-" + id + "-" + turn)
                                : user("u" + turn, question));
                if (kind <= 3) {
                    // A reply, sometimes with reasoning
                    conversation.add(
                            reply(
                                    "p" + turn,
                                    reply,
                                    random.nextBoolean() ? thinking(pick(random)) : null));
                } else if (kind == 4 || kind == 5 || (kind == 6 && turn < turns - 1)) {
                    // A tool call the agent runs itself, unless the client runs it
                    boolean serverTool = kind != 6;
                    String call = "call_" + calls++;
                    conversation.add(toolCall("p" + turn + "-call", call, serverTool));
                    conversation.add(toolResult("p" + turn + "-result", call));
                    conversation.add(reply("p" + turn, reply, null));
                } else if (kind == 7) {
                    // Reasoning as a message of its own, before the reply
                    conversation.add(
                            reply("p" + turn + "-reasoning", null, thinking(pick(random))));
                    conversation.add(reply("p" + turn, reply, null));
                } else if (kind == 8) {
                    conversation.add(
                            message(
                                    "p" + turn,
                                    MsgRole.ASSISTANT,
                                    text(reply),
                                    text(pick(random))));
                }
            }
            // Every fourth conversation ends in a tool call the client has to answer
            boolean pending = random.nextInt(4) == 0;
            if (pending) {
                conversation.add(toolCall("p-last", "call_" + calls++, false));
            }

            // The client's copy of the end of the conversation
            boolean idsKept = random.nextInt(3) != 0;
            boolean dropsTools = random.nextInt(3) == 0;
            boolean padsTexts = random.nextInt(3) == 0;
            boolean splitsReasoning = random.nextInt(3) == 0;
            List<Msg> input = new ArrayList<>();
            Set<Integer> resent = new HashSet<>();
            int sequence = 1;
            String lastThinking = null;
            int from = conversation.size() - 1 - random.nextInt(conversation.size());
            for (int i = from; i < conversation.size(); i++) {
                Msg message = conversation.get(i);
                if (dropsTools && isToolTraffic(message, conversation, i)) {
                    continue;
                }
                String clientId =
                        message.getRole() == MsgRole.USER && idsKept
                                ? message.getId()
                                : "c" + sequence;
                sequence++;
                List<ThinkingBlock> reasoningBlocks = message.getContentBlocks(ThinkingBlock.class);
                boolean hasToolCall = !message.getContentBlocks(ToolUseBlock.class).isEmpty();
                if (!reasoningBlocks.isEmpty()) {
                    lastThinking = reasoningBlocks.get(0).getThinking();
                }
                if (splitsReasoning && !reasoningBlocks.isEmpty() && !hasToolCall) {
                    // The client shows the reasoning as a message of its own, before or after the
                    // rest
                    boolean reasoningFirst = random.nextBoolean();
                    Msg reasoning =
                            message(clientId + "r", MsgRole.ASSISTANT, thinking(lastThinking));
                    Msg rest = copy(message, clientId, padsTexts, true);
                    input.add(reasoningFirst ? reasoning : rest);
                    input.add(reasoningFirst ? rest : reasoning);
                    resent.add(input.size() - 2);
                    resent.add(input.size() - 1);
                } else {
                    input.add(copy(message, clientId, padsTexts, false));
                    resent.add(input.size() - 1);
                }
            }
            if (lastThinking != null && random.nextInt(4) == 0) {
                // A reasoning message after the last reply
                input.add(message("c" + sequence++, MsgRole.ASSISTANT, thinking(lastThinking)));
                resent.add(input.size() - 1);
            }

            // Every fourth client lost the copy of a question that got no reply
            String lostQuestion = null;
            boolean lostPictured = false;
            if (random.nextInt(4) == 0
                    && !input.isEmpty()
                    && input.get(input.size() - 1).getRole() == MsgRole.USER
                    && conversation.get(conversation.size() - 1).getRole() == MsgRole.USER) {
                lostQuestion = input.get(input.size() - 1).getTextContent();
                lostPictured =
                        !input.get(input.size() - 1).getContentBlocks(ImageBlock.class).isEmpty();
                input.remove(input.size() - 1);
                resent.remove(input.size());
            }

            // New messages
            Set<String> pendingIds = MessageUtils.pendingToolUseIds(conversation);
            List<Msg> expected = new ArrayList<>();
            int newMessages = random.nextInt(4);
            if (pending && newMessages > 0 && random.nextInt(3) != 0) {
                for (String callId : pendingIds) {
                    input.add(toolResult("n-result-" + callId, callId));
                    expected.add(input.get(input.size() - 1));
                }
                newMessages--;
            }
            for (int n = 0; n < newMessages; n++) {
                int kind = random.nextInt(10);
                if (kind == 7) {
                    input.add(
                            message(
                                    "n-reasoning" + n,
                                    MsgRole.ASSISTANT,
                                    thinking("new thought " + id)));
                } else if (kind == 9 && !pendingIds.isEmpty() && random.nextBoolean()) {
                    input.add(toolResult("n-result-more", pendingIds.iterator().next()));
                    expected.add(input.get(input.size() - 1));
                } else {
                    String text = random.nextBoolean() ? pick(random) : "question " + id + "-" + n;
                    // Every third new message comes with a picture of its own, which tells it
                    // from the lost question when that had one too
                    boolean withPicture = pictures.nextInt(3) == 0;
                    if (text.equals(lostQuestion) && !(withPicture && lostPictured)) {
                        // Nothing can tell the same words as the question the client lost from a
                        // copy of it, so they are not used here.
                        text = "question " + id + "-" + n;
                    }
                    input.add(
                            withPicture
                                    ? pictured("n" + n, text, "new-picture-" + id + "-" + n)
                                    : user("n" + n, text));
                    expected.add(input.get(input.size() - 1));
                }
            }
            if (!pending && calls > 1 && random.nextInt(8) == 0) {
                // A resume entry for a call that was answered long ago, appended after everything
                // else
                input.add(toolResult("n-resume", "call_" + random.nextInt(calls)));
            }
            return new Case(
                    id, List.copyOf(conversation), List.copyOf(input), resent, expected, idsKept);
        }

        /** Tells whether the message is a server tool call, or the result of the one in front of it. */
        private static boolean isToolTraffic(Msg message, List<Msg> conversation, int index) {
            for (ToolUseBlock call : message.getContentBlocks(ToolUseBlock.class)) {
                if (call.isServerTool()) {
                    return true;
                }
            }
            return message.getRole() == MsgRole.TOOL
                    && index > 0
                    && !conversation.get(index - 1).getContentBlocks(ToolUseBlock.class).isEmpty();
        }

        /**
         * The copy a client holds of a message: every block is kept, the text may be padded with
         * whitespace, and the reasoning may be left out because it is shown as a message of its own.
         */
        private static Msg copy(
                Msg message, String id, boolean padsTexts, boolean withoutReasoning) {
            List<ContentBlock> blocks = new ArrayList<>();
            for (ContentBlock block : message.getContent()) {
                if (block instanceof TextBlock textBlock) {
                    String text = textBlock.getText();
                    blocks.add(text(padsTexts ? " " + text + "  " : text));
                } else if (!(withoutReasoning && block instanceof ThinkingBlock)) {
                    blocks.add(block);
                }
            }
            return Msg.builder().id(id).role(message.getRole()).content(blocks).build();
        }

        private static String pick(Random random) {
            return WORDS[random.nextInt(WORDS.length)];
        }

        private static boolean contains(List<Msg> messages, Msg message) {
            for (Msg candidate : messages) {
                if (candidate == message) {
                    return true;
                }
            }
            return false;
        }

        private static String describe(Msg message) {
            StringBuilder out =
                    new StringBuilder(message.getRole().name().charAt(0) + "{" + message.getId());
            String text = message.getTextContent();
            if (!text.isEmpty()) {
                out.append(" text=\"").append(text).append('"');
            }
            for (ToolUseBlock call : message.getContentBlocks(ToolUseBlock.class)) {
                out.append(" call=").append(call.getId());
            }
            for (ToolResultBlock result : message.getContentBlocks(ToolResultBlock.class)) {
                out.append(" result=").append(result.getId());
            }
            if (!message.getContentBlocks(ThinkingBlock.class).isEmpty()) {
                out.append(" reasoning");
            }
            for (ImageBlock picture : message.getContentBlocks(ImageBlock.class)) {
                out.append(" picture=").append(((URLSource) picture.getSource()).getUrl());
            }
            return out.append('}').toString();
        }

        private static String describe(List<Msg> messages) {
            StringBuilder out = new StringBuilder("[");
            for (Msg message : messages) {
                out.append(describe(message)).append(", ");
            }
            return out.append(']').toString();
        }

        /** An assistant message with text and reasoning, either of which may be absent. */
        private static Msg reply(String id, String text, ThinkingBlock thinking) {
            List<ContentBlock> blocks = new ArrayList<>();
            if (thinking != null) {
                blocks.add(thinking);
            }
            if (text != null) {
                blocks.add(text(text));
            }
            return Msg.builder().id(id).role(MsgRole.ASSISTANT).content(blocks).build();
        }

        private static Msg toolCall(String id, String callId, boolean serverTool) {
            return message(
                    id,
                    MsgRole.ASSISTANT,
                    ToolUseBlock.builder()
                            .id(callId)
                            .name("lookup")
                            .input(Map.of())
                            .metadata(
                                    serverTool
                                            ? Map.of(ToolUseBlock.METADATA_SERVER_TOOL, true)
                                            : Map.of())
                            .build());
        }
    }

    @Nested
    @DisplayName("a resume through the AG-UI request processor")
    class Resume {

        private static final Duration TIMEOUT = Duration.ofSeconds(20);
        private static final String THREAD = "thread";
        private static final RuntimeContext CONTEXT =
                RuntimeContext.builder().userId("user").sessionId(THREAD).build();

        /**
         * A server-side tool that suspends the run until the client answers, and counts how often
         * it runs.
         */
        static final class SuspendingTool {

            final AtomicInteger runs = new AtomicInteger();

            @Tool(name = "lookup", description = "Looks something up and needs the client for it")
            public ToolResultBlock lookup(
                    @ToolParam(name = "q", description = "What to look up") String query) {
                runs.incrementAndGet();
                throw new ToolSuspendException("waiting for the client");
            }
        }

        /** A tool that asks the user for permission before it runs. */
        static final class AskingTool extends ToolBase {

            AskingTool() {
                super("transfer", "Moves money", schema(), false, true, false, null, false, false);
            }

            @Override
            public Mono<PermissionDecision> checkPermissions(
                    Map<String, Object> toolInput, PermissionContextState context) {
                return Mono.just(PermissionDecision.ask("May I move the money?"));
            }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                return Mono.just(ToolResultBlock.text("moved"));
            }

            private static Map<String, Object> schema() {
                Map<String, Object> amount = Map.of("type", "number");
                return Map.of("type", "object", "properties", Map.of("amount", amount));
            }
        }

        @Test
        @DisplayName("a resume next to the whole transcript hands the agent the resume entry alone")
        void resumeNextToTheWholeTranscript() {
            ScriptedModel model =
                    new ScriptedModel(List.of(() -> Flux.just(callResponse("lookup", "call_1"))));
            ReActAgent agent = agent(model, suspendingToolkit(), true);
            AguiRequestProcessor processor = processorFor(agent);
            String interrupt =
                    firstInterrupt(run(processor, input("run-1", null, user("u1", "hello"))));

            List<AguiEvent> events =
                    run(
                            processor,
                            input(
                                    "run-2",
                                    new AguiResume(interrupt, "resolved", "the answer"),
                                    user("u1", "hello"),
                                    toolCallMessage("c-a1", "call_1", "lookup")));

            assertTrue(noError(events), () -> "the resume must not fail the run: " + events);
            List<Msg> conversation = conversationOf(agent);
            assertEquals(4, conversation.size(), () -> describe(conversation));
            assertEquals(List.of("hello"), userTexts(conversation));
            assertEquals(List.of("call_1"), toolCallIds(conversation));
            assertEquals(List.of("call_1"), toolResultIds(conversation));
        }

        @Test
        @DisplayName("the same when the client's transcript has no copy of the tool call")
        void resumeNextToATranscriptWithoutTheToolCall() {
            ScriptedModel model =
                    new ScriptedModel(List.of(() -> Flux.just(callResponse("lookup", "call_1"))));
            ReActAgent agent = agent(model, suspendingToolkit(), true);
            AguiRequestProcessor processor = processorFor(agent);
            String interrupt =
                    firstInterrupt(run(processor, input("run-1", null, user("u1", "hello"))));

            List<AguiEvent> events =
                    run(
                            processor,
                            input(
                                    "run-2",
                                    new AguiResume(interrupt, "resolved", "the answer"),
                                    user("u1", "hello")));

            assertTrue(noError(events), () -> "the resume must not fail the run: " + events);
            List<Msg> conversation = conversationOf(agent);
            assertEquals(4, conversation.size(), () -> describe(conversation));
            assertEquals(List.of("hello"), userTexts(conversation));
        }

        @Test
        @DisplayName(
                "after the resume a resent transcript with a new message hands over the new"
                        + " message")
        void transcriptAfterTheResume() {
            ScriptedModel model =
                    new ScriptedModel(List.of(() -> Flux.just(callResponse("lookup", "call_1"))));
            ReActAgent agent = agent(model, suspendingToolkit(), true);
            AguiRequestProcessor processor = processorFor(agent);
            String interrupt =
                    firstInterrupt(run(processor, input("run-1", null, user("u1", "hello"))));
            run(
                    processor,
                    input(
                            "run-2",
                            new AguiResume(interrupt, "resolved", "the answer"),
                            user("u1", "hello")));

            List<AguiEvent> events =
                    run(
                            processor,
                            input(
                                    "run-3",
                                    null,
                                    user("u1", "hello"),
                                    toolCallMessage("c-a1", "call_1", "lookup"),
                                    AguiMessage.toolMessage("c-t1", "call_1", "the answer"),
                                    AguiMessage.assistantMessage("c-done", "ok"),
                                    user("u2", "next")));

            assertTrue(noError(events), () -> "the transcript must not fail the run: " + events);
            List<Msg> conversation = conversationOf(agent);
            assertEquals(6, conversation.size(), () -> describe(conversation));
            assertEquals(List.of("hello", "next"), userTexts(conversation));
            assertEquals(
                    List.of("call_1"),
                    toolResultIds(conversation),
                    "the old result is not added again");
        }

        @Test
        @DisplayName("an approval next to the whole transcript reaches the agent")
        void approvalNextToTheWholeTranscript() {
            ScriptedModel model =
                    new ScriptedModel(List.of(() -> Flux.just(callResponse("transfer", "call_1"))));
            ReActAgent agent = agent(model, askingToolkit(), true);
            AguiRequestProcessor processor = processorFor(agent);
            String interrupt =
                    firstInterrupt(run(processor, input("run-1", null, user("u1", "hello"))));

            List<AguiEvent> events =
                    run(
                            processor,
                            input(
                                    "run-2",
                                    new AguiResume(interrupt, "resolved", Map.of("approved", true)),
                                    user("u1", "hello"),
                                    toolCallMessage("c-a1", "call_1", "transfer")));

            assertTrue(noError(events), () -> "the approval must not fail the run: " + events);
            List<Msg> conversation = conversationOf(agent);
            assertEquals(4, conversation.size(), () -> describe(conversation));
            assertEquals(List.of("hello"), userTexts(conversation));
        }

        @Test
        @DisplayName("an approval in front of the transcript reaches the agent too")
        void approvalInFrontOfTheTranscript() {
            ScriptedModel model =
                    new ScriptedModel(
                            List.of(
                                    () -> Flux.just(callResponse("transfer", "call_1")),
                                    () -> Flux.just(textResponse("moved"))));
            ReActAgent agent = agent(model, askingToolkit(), true);
            AguiRequestProcessor processor = processorFor(agent);
            run(processor, input("run-1", null, user("u1", "hello")));

            // A client that puts the answer in front of its transcript, without the processor.
            agent.call(
                            List.of(
                                    approval("agui-confirm", "transfer", "call_1"),
                                    userMessage("u1", "hello")),
                            CONTEXT)
                    .block(TIMEOUT);

            List<Msg> conversation = conversationOf(agent);
            assertEquals(4, conversation.size(), () -> describe(conversation));
            assertEquals(List.of("hello"), userTexts(conversation));
            assertEquals(List.of("call_1"), toolResultIds(conversation));
        }

        @Test
        @DisplayName(
                "a new message instead of the tool result lets the run go on, on one processor")
        void aNewMessageInsteadOfTheResult() {
            ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(toolUse("call_1"))));
            ReActAgent agent = recoveringAgent(model, new Toolkit());
            AguiRequestProcessor processor = processorFor(agent);
            run(processor, inputWithTools("run-1", List.of(LOOKUP), user("u1", "hello")));

            List<AguiEvent> events =
                    run(
                            processor,
                            inputWithTools(
                                    "run-2",
                                    List.of(LOOKUP),
                                    user("u1", "hello"),
                                    toolCallMessage("c-a1", "call_1", "lookup"),
                                    user("u2", "stop, just tell me a joke")));

            assertTrue(noError(events), () -> "the new message must not fail the run: " + events);
            List<Msg> conversation = conversationOf(agent);
            assertEquals(5, conversation.size(), () -> describe(conversation));
            assertEquals(List.of("hello", "stop, just tell me a joke"), userTexts(conversation));
            assertEquals(
                    List.of(MsgRole.USER, MsgRole.ASSISTANT, MsgRole.TOOL, MsgRole.USER),
                    conversation.stream().limit(4).map(Msg::getRole).toList(),
                    "the cancelled result sits between the tool call and the new message");
        }

        @Test
        @DisplayName(
                "a new message instead of the tool result fails the run unless the agent recovers"
                        + " pending calls")
        void aNewMessageInsteadOfTheResultFailsWithoutRecovery() {
            ScriptedModel model = new ScriptedModel(List.of(() -> Flux.just(toolUse("call_1"))));
            ReActAgent agent = agent(model, new Toolkit(), true);
            AguiRequestProcessor processor = processorFor(agent);
            run(processor, inputWithTools("run-1", List.of(LOOKUP), user("u1", "hello")));

            List<AguiEvent> events =
                    run(
                            processor,
                            inputWithTools(
                                    "run-2",
                                    List.of(LOOKUP),
                                    user("u1", "hello"),
                                    toolCallMessage("c-a1", "call_1", "lookup"),
                                    user("u2", "stop, just tell me a joke")));

            // The run fails as it does without the middleware: nothing stands in for the result,
            // and the new message is not kept.
            assertTrue(
                    events.stream().anyMatch(AguiEvent.RunError.class::isInstance),
                    () -> "the new message must fail the run: " + events);
            assertEquals(List.of("hello"), userTexts(conversationOf(agent)));
            assertEquals(1, model.rounds.size());
        }

        @Test
        @DisplayName("a run suspended by a server-side tool still needs its resume entry")
        void aServerSideSuspensionStillNeedsTheResumeEntry() {
            ScriptedModel model =
                    new ScriptedModel(List.of(() -> Flux.just(callResponse("lookup", "call_1"))));
            ReActAgent agent = agent(model, suspendingToolkit(), true);
            AguiRequestProcessor processor = processorFor(agent);
            run(processor, input("run-1", null, user("u1", "hello")));

            List<AguiEvent> events =
                    run(
                            processor,
                            input(
                                    "run-2",
                                    null,
                                    user("u1", "hello"),
                                    toolCallMessage("c-a1", "call_1", "lookup"),
                                    user("u2", "stop, just tell me a joke")));

            // The thread has an open interrupt, so the processor refuses the run before the
            // agent sees the input. The front end has to answer the interrupt with a resume entry.
            assertTrue(
                    events.stream().anyMatch(AguiEvent.RunError.class::isInstance),
                    () -> "the run must be refused: " + events);
            assertEquals(List.of("hello"), userTexts(conversationOf(agent)));
        }

        @Test
        @DisplayName("a resent transcript while a server-side tool waits does not run it again")
        void aReplayWhileAServerSideToolWaitsDoesNotRunItAgain() {
            ScriptedModel model =
                    new ScriptedModel(
                            List.of(
                                    () -> Flux.just(callResponse("lookup", "call_1")),
                                    () -> Flux.just(textResponse("done"))));
            SuspendingTool tool = new SuspendingTool();
            Toolkit toolkit = new Toolkit();
            toolkit.registerTool(tool);
            ReActAgent agent = agent(model, toolkit, true);
            List<Msg> transcript =
                    new ArrayList<>(List.of(userMessage("u1", "hello"), call("call_1")));
            assertEquals(
                    GenerateReason.TOOL_SUSPENDED,
                    agent.call(List.of(userMessage("u1", "hello")), CONTEXT)
                            .block(TIMEOUT)
                            .getGenerateReason());
            assertEquals(1, tool.runs.get());

            // Three replays: the tool is not run again, and nothing reaches the model.
            for (int replay = 0; replay < 3; replay++) {
                assertEquals(
                        GenerateReason.TOOL_SUSPENDED,
                        agent.call(transcript, CONTEXT).block(TIMEOUT).getGenerateReason());
                assertEquals(1, tool.runs.get());
            }
            assertEquals(2, conversationOf(agent).size());
            assertEquals(1, model.rounds.size());

            transcript.add(result("call_1"));
            assertEquals(
                    GenerateReason.MODEL_STOP,
                    agent.call(transcript, CONTEXT).block(TIMEOUT).getGenerateReason());
            assertEquals(1, tool.runs.get());
            assertEquals(List.of("call_1"), toolResultIds(model.rounds.get(1)));
        }

        @Test
        @DisplayName("through the processor, a resent transcript does not ask for the call again")
        void aReplayThroughTheProcessorDoesNotAskForTheCallAgain() {
            ScriptedModel model =
                    new ScriptedModel(
                            List.of(
                                    () -> Flux.just(callResponse("lookup", "call_1")),
                                    () -> Flux.just(textResponse("done"))));
            // The AG-UI stream leaves the request to the client out, so the asks are counted here.
            AtomicInteger asked = new AtomicInteger();
            MiddlewareBase countingAsks =
                    new MiddlewareBase() {
                        @Override
                        public void onAgentEvent(
                                Agent agent, RuntimeContext ctx, AgentEvent event) {
                            if (event instanceof RequireExternalExecutionEvent) {
                                asked.incrementAndGet();
                            }
                        }
                    };
            ReActAgent agent =
                    ReActAgent.builder()
                            .name("asst")
                            .model(model)
                            .toolkit(new Toolkit())
                            .stateStore(new InMemoryAgentStateStore())
                            .middleware(new InputMessageDeduplicationMiddleware())
                            .middleware(countingAsks)
                            .build();
            AguiRequestProcessor processor = processorFor(agent);
            List<AguiMessage> transcript = new ArrayList<>(List.of(user("u1", "hello")));

            run(processor, inputWithTools("run-1", List.of(LOOKUP), user("u1", "hello")));
            assertEquals(1, asked.get());
            transcript.add(toolCallMessage("c-a1", "call_1", "lookup"));

            List<AguiEvent> replay =
                    run(
                            processor,
                            inputWithTools(
                                    "run-2",
                                    List.of(LOOKUP),
                                    transcript.toArray(AguiMessage[]::new)));
            assertTrue(noError(replay), () -> "the replay must not fail the run: " + replay);
            assertEquals(1, asked.get(), "the agent does not ask for the call again");

            transcript.add(AguiMessage.toolMessage("c-t1", "call_1", "the answer"));
            List<AguiEvent> answered =
                    run(
                            processor,
                            inputWithTools(
                                    "run-3",
                                    List.of(LOOKUP),
                                    transcript.toArray(AguiMessage[]::new)));
            assertTrue(noError(answered), () -> "the result must not fail the run: " + answered);
            assertEquals(List.of("call_1"), toolResultIds(model.rounds.get(1)));
        }

        @Test
        @DisplayName(
                "through the adapter alone, a resent transcript reports the waiting call again and"
                        + " does not run the tool")
        void aReplayThroughTheAdapterReportsTheWaitingCallAgain() {
            ScriptedModel model =
                    new ScriptedModel(
                            List.of(
                                    () -> Flux.just(callResponse("lookup", "call_1")),
                                    () -> Flux.just(textResponse("done"))));
            SuspendingTool tool = new SuspendingTool();
            Toolkit toolkit = new Toolkit();
            toolkit.registerTool(tool);
            AguiAgentAdapter adapter =
                    new AguiAgentAdapter(
                            agent(model, toolkit, true), AguiAdapterConfig.defaultConfig());
            List<AguiMessage> transcript =
                    new ArrayList<>(
                            List.of(
                                    user("u1", "hello"),
                                    toolCallMessage("c-a1", "call_1", "lookup")));

            List<AguiEvent> first =
                    adapter.run(input("run-1", null, user("u1", "hello")))
                            .collectList()
                            .block(TIMEOUT);
            assertEquals("call_1", waitingCall(first));
            assertEquals(1, tool.runs.get());

            List<AguiEvent> replay =
                    adapter.run(input("run-2", null, transcript.toArray(AguiMessage[]::new)))
                            .collectList()
                            .block(TIMEOUT);
            assertEquals("call_1", waitingCall(replay), "the run still says what it waits for");
            assertEquals(1, tool.runs.get(), "the tool is not run again");
        }

        // ---------- wiring

        private static final AguiTool LOOKUP =
                new AguiTool(
                        "lookup",
                        "runs in the browser",
                        Map.of("type", "object", "properties", Map.of()));

        private static Toolkit suspendingToolkit() {
            Toolkit toolkit = new Toolkit();
            toolkit.registerTool(new SuspendingTool());
            return toolkit;
        }

        private static Toolkit askingToolkit() {
            Toolkit toolkit = new Toolkit();
            toolkit.registerAgentTool(new AskingTool());
            return toolkit;
        }

        private static AguiRequestProcessor processorFor(ReActAgent agent) {
            return AguiRequestProcessor.builder()
                    .agentResolver(
                            new AgentResolver() {
                                @Override
                                public Agent resolveAgent(String agentId, String threadId) {
                                    return agent;
                                }

                                @Override
                                public boolean hasMemory(RuntimeContext runtimeContext) {
                                    return false;
                                }
                            })
                    .build();
        }

        private static RunAgentInput input(String run, AguiResume resume, AguiMessage... messages) {
            return RunAgentInput.builder()
                    .threadId(THREAD)
                    .runId(run)
                    .messages(List.of(messages))
                    .resume(resume == null ? List.of() : List.of(resume))
                    .build();
        }

        private static RunAgentInput inputWithTools(
                String run, List<AguiTool> tools, AguiMessage... messages) {
            return RunAgentInput.builder()
                    .threadId(THREAD)
                    .runId(run)
                    .messages(List.of(messages))
                    .tools(tools)
                    .build();
        }

        private static List<AguiEvent> run(AguiRequestProcessor processor, RunAgentInput input) {
            return processor
                    .process(
                            AguiRuntimeContextRequest.builder().input(input).userId("user").build())
                    .events()
                    .collectList()
                    .block(TIMEOUT);
        }

        /** The id of the interrupt the suspended run ended with. */
        private static String firstInterrupt(List<AguiEvent> events) {
            for (AguiEvent event : events) {
                if (event instanceof AguiEvent.RunFinished finished
                        && finished.outcome()
                                instanceof AguiEvent.RunFinishedInterruptOutcome outcome) {
                    return outcome.interrupts().get(0).id();
                }
            }
            throw new AssertionError("the run did not suspend: " + events);
        }

        private static boolean noError(List<AguiEvent> events) {
            return events != null
                    && events.stream().noneMatch(AguiEvent.RunError.class::isInstance);
        }

        private static List<Msg> conversationOf(ReActAgent agent) {
            return agent.getAgentState(CONTEXT).getContext();
        }

        // ---------- fixtures

        private static AguiMessage user(String id, String text) {
            return AguiMessage.userMessage(id, text);
        }

        /** The same user message as the agent holds it, for a call that bypasses the processor. */
        private static Msg userMessage(String id, String text) {
            return Msg.builder().id(id).role(MsgRole.USER).textContent(text).build();
        }

        /** The copy of an assistant tool call message as a client sends it back. */
        private static AguiMessage toolCallMessage(String id, String callId, String tool) {
            return new AguiMessage(
                    id,
                    "assistant",
                    (MessageContent) null,
                    List.of(new AguiToolCall(callId, new AguiFunctionCall(tool, "{\"q\":\"x\"}"))),
                    null);
        }

        private static ChatResponse callResponse(String tool, String callId) {
            return ChatResponse.builder()
                    .content(
                            List.<ContentBlock>of(
                                    ToolUseBlock.builder()
                                            .id(callId)
                                            .name(tool)
                                            .input(Map.of("q", "x"))
                                            .build()))
                    .build();
        }

        // ---------- rendering

        private static List<String> userTexts(List<Msg> messages) {
            return messages.stream()
                    .filter(message -> message.getRole() == MsgRole.USER)
                    .map(Msg::getTextContent)
                    .toList();
        }

        /** The tool call the finished run waits for, or {@code null} when it waits for none. */
        private static String waitingCall(List<AguiEvent> events) {
            return events.stream()
                    .filter(AguiEvent.RunFinished.class::isInstance)
                    .map(AguiEvent.RunFinished.class::cast)
                    .map(AguiEvent.RunFinished::outcome)
                    .filter(AguiEvent.RunFinishedInterruptOutcome.class::isInstance)
                    .map(AguiEvent.RunFinishedInterruptOutcome.class::cast)
                    .map(outcome -> outcome.interrupts().get(0).toolCallId())
                    .findFirst()
                    .orElse(null);
        }

        private static String describe(List<Msg> messages) {
            StringBuilder out = new StringBuilder("[");
            for (Msg message : messages) {
                out.append(message.getRole()).append(' ').append(message.getId()).append(", ");
            }
            return out.append(']').toString();
        }
    }

    // ---------- fixtures: messages ----------

    private static AgentState stateWith(Msg... context) {
        return AgentState.builder()
                .sessionId("s")
                .userId("u")
                .context(new ArrayList<>(List.of(context)))
                .build();
    }

    private static Msg user(String id, String text) {
        return message(id, MsgRole.USER, TextBlock.builder().text(text).build());
    }

    private static Msg assistant(String id, String text) {
        return message(id, MsgRole.ASSISTANT, TextBlock.builder().text(text).build());
    }

    private static Msg reasoning(String id, String text) {
        return message(id, MsgRole.ASSISTANT, thinking(text));
    }

    /** A reminder the framework writes to the conversation under the user's role. */
    private static Msg reminder(String text) {
        return Msg.builder()
                .role(MsgRole.USER)
                .name("system")
                .content(text(text))
                .metadata(Map.of(Msg.METADATA_SYNTHETIC, true))
                .build();
    }

    /** The answer the AG-UI converter builds from a resume entry that approves a call. */
    private static Msg approval(String id, String tool, String toolCallId) {
        ToolUseBlock call =
                ToolUseBlock.builder()
                        .id(toolCallId)
                        .name(tool)
                        .input(Map.of("q", "x"))
                        .content("{\"q\":\"x\"}")
                        .build();
        return Msg.builder()
                .id(id)
                .role(MsgRole.USER)
                .textContent("approved")
                .metadata(
                        Map.of(
                                Msg.METADATA_CONFIRM_RESULTS,
                                List.of(new ConfirmResult(true, call, null, null))))
                .build();
    }

    /** Assistant message carrying text and tool calls, as the agent persists it. */
    private static Msg toolCall(String id, String text, String... toolCallIds) {
        List<ContentBlock> blocks = new ArrayList<>();
        if (!text.isEmpty()) {
            blocks.add(text(text));
        }
        for (String toolCallId : toolCallIds) {
            blocks.add(use(toolCallId, Map.of("q", "x")));
        }
        return Msg.builder().id(id).role(MsgRole.ASSISTANT).content(blocks).build();
    }

    private static Msg toolCall(String id, String toolCallId) {
        return toolCall(id, "", toolCallId);
    }

    /** Assistant message carrying a tool call that waits for the user's approval. */
    private static Msg askingToolCall(String id, String toolCallId) {
        return message(
                id,
                MsgRole.ASSISTANT,
                ToolUseBlock.builder()
                        .id(toolCallId)
                        .name("lookup")
                        .input(Map.of("q", "x"))
                        .state(ToolCallState.ASKING)
                        .build());
    }

    /** Asserts that the message is the cancelled result the middleware adds for a tool call. */
    private static void assertIsCancelledResult(Msg message, String toolCallId) {
        assertEquals(MsgRole.TOOL, message.getRole());
        assertEquals(1, message.getContent().size());
        ToolResultBlock result = message.getContentBlocks(ToolResultBlock.class).get(0);
        assertEquals(toolCallId, result.getId());
        assertEquals("lookup", result.getName());
        assertEquals(ToolResultState.ERROR, result.getState());
    }

    private static Msg toolResult(String id, String toolCallId) {
        return message(id, MsgRole.TOOL, resultBlock(toolCallId));
    }

    private static ToolResultBlock resultBlock(String toolCallId) {
        return ToolResultBlock.builder()
                .id(toolCallId)
                .name("lookup")
                .output(TextBlock.builder().text("found").build())
                .state(ToolResultState.SUCCESS)
                .build();
    }

    /** A call of the {@code lookup} tool, as a model issues it and a client echoes it. */
    private static ToolUseBlock use(String id, Map<String, Object> input) {
        return ToolUseBlock.builder().id(id).name("lookup").input(input).build();
    }

    private static Msg message(String id, MsgRole role, ContentBlock... blocks) {
        return Msg.builder().id(id).role(role).content(List.of(blocks)).build();
    }

    /** A user message with a text and a picture. */
    private static Msg pictured(String id, String value, String url) {
        return message(
                id,
                MsgRole.USER,
                text(value),
                ImageBlock.builder().source(new URLSource(url)).build());
    }

    /** The URLs of the pictures in the messages, in order. */
    private static List<String> pictures(List<Msg> messages) {
        return messages.stream()
                .flatMap(message -> message.getContentBlocks(ImageBlock.class).stream())
                .map(ImageBlock::getSource)
                .map(URLSource.class::cast)
                .map(URLSource::getUrl)
                .toList();
    }

    /** A source of a kind the middleware does not know, equal by its key. */
    private static final class OpaqueSource extends Source {

        private final String key;

        private OpaqueSource(String key) {
            this.key = key;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof OpaqueSource opaque && key.equals(opaque.key);
        }

        @Override
        public int hashCode() {
            return key.hashCode();
        }
    }

    private static TextBlock text(String value) {
        return TextBlock.builder().text(value).build();
    }

    private static ThinkingBlock thinking(String value) {
        return ThinkingBlock.builder().thinking(value).build();
    }

    private static ImageBlock image() {
        return ImageBlock.builder().source(new URLSource("https://example.com/a.png")).build();
    }

    /** The ids of the messages, in order; {@code null} for a null entry. */
    private static List<String> ids(List<Msg> msgs) {
        return msgs.stream().map(message -> message == null ? null : message.getId()).toList();
    }

    /** A user message under a fresh id, as a client sends one. */
    private static Msg user(String text) {
        return UserMessage.builder().textContent(text).build();
    }

    /** An assistant message under a fresh id, as a client holds the copy of a reply. */
    private static Msg assistant(String text) {
        return AssistantMessage.builder().textContent(text).build();
    }

    /** What the client sends for a tool call it received through the stream. */
    private static Msg call(String id) {
        return Msg.builder().role(MsgRole.ASSISTANT).content(use(id, Map.of())).build();
    }

    private static Msg result(String id) {
        return ToolResultMessage.builder().result(id, "lookup", "found").build();
    }

    // ---------- fixtures: model and agent ----------

    private static ChatResponse textResponse(String value) {
        return ChatResponse.builder()
                .content(List.<ContentBlock>of(TextBlock.builder().text(value).build()))
                .build();
    }

    private static ChatResponse toolUse(String id) {
        return ChatResponse.builder().content(List.<ContentBlock>of(use(id, Map.of()))).build();
    }

    /** Records each reasoning round's message view; answers with the next scripted response. */
    private static final class ScriptedModel extends ChatModelBase {
        private final List<Supplier<Flux<ChatResponse>>> script = new ArrayList<>();
        private final List<List<Msg>> rounds = new CopyOnWriteArrayList<>();
        private final AtomicInteger next = new AtomicInteger();

        ScriptedModel() {
            this(List.of());
        }

        ScriptedModel(List<Supplier<Flux<ChatResponse>>> script) {
            this.script.addAll(script);
        }

        @Override
        public String getModelName() {
            return "scripted";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            rounds.add(List.copyOf(messages));
            int index = next.getAndIncrement();
            return index < script.size() ? script.get(index).get() : Flux.just(textResponse("ok"));
        }
    }

    private static ReActAgent agent(ChatModelBase model, Toolkit toolkit, boolean withMiddleware) {
        return agent(model, toolkit, withMiddleware, false);
    }

    /** The agent with the middleware, one that closes a call that a new message leaves without a
     * result. */
    private static ReActAgent recoveringAgent(ChatModelBase model, Toolkit toolkit) {
        return agent(model, toolkit, true, true);
    }

    /**
     * The same agent; one that {@code recoversPendingCalls} closes a call that a new message
     * leaves without its result, as the builder's {@code enablePendingToolRecovery} says.
     */
    private static ReActAgent agent(
            ChatModelBase model,
            Toolkit toolkit,
            boolean withMiddleware,
            boolean recoversPendingCalls) {
        ReActAgent.Builder builder =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkit)
                        .stateStore(new InMemoryAgentStateStore())
                        .enablePendingToolRecovery(recoversPendingCalls);
        return (withMiddleware
                        ? builder.middleware(new InputMessageDeduplicationMiddleware())
                        : builder)
                .build();
    }

    /** A tool the front end executes, so the agent suspends and waits for the result. */
    private static Toolkit frontEndToolkit() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerSchema(
                ToolSchema.builder()
                        .name("lookup")
                        .description("runs in the browser")
                        .parameters(Map.of("type", "object", "properties", Map.of()))
                        .build());
        return toolkit;
    }

    private static RunAgentInput input(String thread, AguiMessage... messages) {
        return RunAgentInput.builder()
                .threadId(thread)
                .runId("run-" + messages.length)
                .messages(List.of(messages))
                .build();
    }

    private static List<String> texts(List<Msg> messages) {
        return messages.stream()
                .filter(
                        message ->
                                message.getRole() == MsgRole.USER
                                        || message.getRole() == MsgRole.ASSISTANT)
                .map(Msg::getTextContent)
                .filter(text -> !text.isEmpty())
                .toList();
    }

    private static int toolResults(List<Msg> messages) {
        return messages.stream()
                .mapToInt(message -> message.getContentBlocks(ToolResultBlock.class).size())
                .sum();
    }

    private static List<String> toolCallIds(List<Msg> messages) {
        return messages.stream()
                .flatMap(message -> message.getContentBlocks(ToolUseBlock.class).stream())
                .map(ToolUseBlock::getId)
                .toList();
    }

    private static List<String> toolResultIds(List<Msg> messages) {
        return messages.stream()
                .flatMap(message -> message.getContentBlocks(ToolResultBlock.class).stream())
                .map(ToolResultBlock::getId)
                .toList();
    }

    /** The message the agent ends an event stream with. */
    private static Msg resultOf(List<AgentEvent> events) {
        return events.stream()
                .filter(AgentResultEvent.class::isInstance)
                .map(AgentResultEvent.class::cast)
                .map(AgentResultEvent::getResult)
                .findFirst()
                .orElseThrow();
    }

    /** How often an event stream asks the client to run a tool call. */
    private static long requests(List<AgentEvent> events) {
        return events.stream().filter(RequireExternalExecutionEvent.class::isInstance).count();
    }

    /** What a client sends for the copy of a tool call, under an id of its own. */
    private static Msg clientToolCall(String id, String toolCallId) {
        return message(id, MsgRole.ASSISTANT, use(toolCallId, Map.of()));
    }

    /**
     * What a client sends for a tool result, under an id of its own: the AG-UI converter builds
     * a TOOL message whose ToolResultBlock has an id and an output but no name.
     */
    private static Msg clientToolResult(String id, String toolCallId) {
        return message(
                id,
                MsgRole.TOOL,
                ToolResultBlock.builder()
                        .id(toolCallId)
                        .output(text("found"))
                        .state(ToolResultState.SUCCESS)
                        .build());
    }

    /** A user message that carries nothing but an image. */
    private static Msg image(String id, String url) {
        return message(id, MsgRole.USER, ImageBlock.builder().source(new URLSource(url)).build());
    }

    /** The messages the agent would receive for {@code input}, given the conversation. */
    private static List<Msg> delta(List<Msg> conversation, List<Msg> input) {
        return InputDelta.extract(conversation, input).messages();
    }

    /**
     * The same on an agent that closes the calls a new message leaves without a result, so that a
     * new message cancels the calls still waiting.
     */
    private static List<Msg> deltaWithRecovery(List<Msg> conversation, List<Msg> input) {
        return InputDelta.extract(conversation, input, null, true).messages();
    }
}
