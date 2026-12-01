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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agui.adapter.AguiAdapterConfig;
import io.agentscope.core.agui.adapter.AguiAgentAdapter;
import io.agentscope.core.agui.event.AguiEvent;
import io.agentscope.core.agui.middleware.InputMessageDeduplicationMiddleware.InputDelta;
import io.agentscope.core.agui.model.AguiMessage;
import io.agentscope.core.agui.model.RunAgentInput;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Toolkit;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

/**
 * Tests for {@link InputMessageDeduplicationMiddleware}: the rules that find the overlap in a
 * resent transcript, the middleware hook, and a stateful agent that serves a front end resending
 * its whole transcript.
 */
@DisplayName("InputMessageDeduplicationMiddleware")
class InputMessageDeduplicationMiddlewareTest {

    @Nested
    @DisplayName("delta against the persisted conversation")
    class Delta {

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
        @DisplayName("a tool result is found by its tool result id")
        void findsAToolResultByToolResultId() {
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
            List<Msg> persisted = List.of(user("u1", "q"), toolCall("p-a1", "call_1"));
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
        @DisplayName("a resent user message with nothing after it is re-answered as well")
        void emptyRemainderAfterAUserAnchor() {
            List<Msg> persisted =
                    List.of(user("u1", "hello"), assistant("p-a1", "hi"), user("u2", "again"));
            List<Msg> incoming =
                    List.of(user("u1", "hello"), assistant("client-a1", "hi"), user("u2", "again"));

            List<Msg> result = delta(persisted, incoming);

            assertEquals(1, result.size());
            assertEquals("again", result.get(0).getTextContent());
            assertNotEquals("u2", result.get(0).getId());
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

        /** The messages the agent would receive for {@code input}, given the conversation. */
        private static List<Msg> delta(List<Msg> conversation, List<Msg> input) {
            return InputDelta.extract(conversation, input).messages();
        }
    }

    @Nested
    @DisplayName("middleware hook")
    class Hook {

        private final InputMessageDeduplicationMiddleware middleware =
                new InputMessageDeduplicationMiddleware();

        @Test
        @DisplayName(
                "participates only when the call's state is ready, before default-order"
                        + " middlewares")
        void participation() {
            assertEquals(
                    EnumSet.of(MiddlewareBase.ExtensionPoint.ON_AGENT_STATE_READY),
                    middleware.activePoints());
            assertTrue(middleware.order() > 1);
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

    private static TextBlock text(String value) {
        return TextBlock.builder().text(value).build();
    }

    private static ThinkingBlock thinking(String value) {
        return ThinkingBlock.builder().thinking(value).build();
    }

    private static ImageBlock image() {
        return ImageBlock.builder()
                .source(new io.agentscope.core.message.URLSource("https://example.com/a.png"))
                .build();
    }

    private static List<String> ids(List<Msg> msgs) {
        return msgs.stream().map(Msg::getId).toList();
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
        ReActAgent.Builder builder =
                ReActAgent.builder()
                        .name("asst")
                        .model(model)
                        .toolkit(toolkit)
                        .stateStore(new InMemoryAgentStateStore());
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
}
