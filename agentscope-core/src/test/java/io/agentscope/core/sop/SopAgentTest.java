/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.sop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.util.JsonSchemaUtils;
import io.agentscope.core.util.JsonUtils;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
import reactor.test.publisher.PublisherProbe;

class SopAgentTest {

    private static RuntimeContext context(String user, String session) {
        return RuntimeContext.builder().userId(user).sessionId(session).build();
    }

    private static MockModel approvalModel() {
        return new MockModel("{\"passed\":true}") {
            @Override
            public boolean supportsNativeStructuredOutput() {
                return true;
            }
        };
    }

    @Test
    void streamsOneInvocationPerSubscriptionAndKeepsSessionsSeparate() {
        MockModel model = approvalModel();
        try (ReActAgent agent = ReActAgent.builder().name("editor").model(model).build()) {
            SopAgent editor = SopAgent.from(agent);
            assertEquals("editor", editor.getName());
            var draft = new SopInput.Messages(List.of(new UserMessage("Review the draft")));
            var review = new SopInput.Messages(List.of(new UserMessage("Review the data")));
            Flux<AgentEvent> first =
                    editor.streamEvents(draft, Verdict.class, context("alice", "one"));
            Flux<AgentEvent> second =
                    editor.streamEvents(review, verdictSchema(), context("bob", "two"));
            assertEquals(0, model.getCallCount());

            verifyApproval(first, "one");
            assertEquals(1, model.getCallCount());
            assertTrue(model.getLastMessages().containsAll(draft.messages()));
            verifyApproval(second, "two");
            assertEquals(2, model.getCallCount());
            assertTrue(model.getLastMessages().containsAll(review.messages()));
            assertFalse(model.getLastMessages().contains(draft.messages().get(0)));
        }
    }

    @Test
    void rejectsMissingResumeResults() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new SopInput.Confirmations("request", List.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SopInput.ExternalResults("request", List.of()));
        var pending = ToolResultBlock.suspended(new ToolUseBlock("id", "lookup", Map.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SopInput.ExternalResults("request", List.of(pending)));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"  "})
    void rejectsMissingReplyId(String replyId) {
        var call = new ToolUseBlock("id", "lookup", Map.of());
        var decision = new ConfirmResult(true, call);
        var result = ToolResultBlock.success("found").withIdAndName("id", "lookup");
        assertThrows(
                IllegalArgumentException.class,
                () -> new SopInput.Confirmations(replyId, List.of(decision)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SopInput.ExternalResults(replyId, List.of(result)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void resumesOnlyOnceForTheMatchingUserAndRequestKind(boolean asking) {
        MockModel model = approvalModel();
        try (ReActAgent agent =
                ReActAgent.builder()
                        .name("editor")
                        .model(model)
                        .enablePendingToolRecovery(true)
                        .build()) {
            SopAgent editor = SopAgent.from(agent);
            RuntimeContext owner = context("alice", "shared");
            var call =
                    new ToolUseBlock("id", "lookup", Map.of())
                            .withState(asking ? ToolCallState.ASKING : ToolCallState.PENDING);
            String key =
                    asking
                            ? Msg.METADATA_CONFIRM_REQUEST_REPLY_ID
                            : Msg.METADATA_EXTERNAL_EXECUTION_REQUEST_REPLY_ID;
            Msg pending =
                    AssistantMessage.builder()
                            .name(agent.getName())
                            .content(call)
                            .metadata(Map.of(key, "request"))
                            .build();
            agent.updateAgentState(owner, "paused", state -> state.contextMutable().add(pending));
            var decision =
                    new SopInput.Confirmations("request", List.of(new ConfirmResult(false, call)));
            // Older external callers may supply only the call ID.
            var result =
                    new SopInput.ExternalResults(
                            "request",
                            List.of(
                                    ToolResultBlock.success("found")
                                            .withIdAndName(call.getId(), null)));
            SopInput reply = asking ? decision : result;

            rejectResume(editor, reply, context("bob", "shared"));
            rejectResume(editor, asking ? result : decision, owner);
            rejectResume(
                    editor,
                    asking
                            ? new SopInput.Confirmations("stale", decision.results())
                            : new SopInput.ExternalResults("stale", result.results()),
                    owner);
            Msg rawReply =
                    asking
                            ? UserMessage.builder()
                                    .metadata(
                                            Map.of(
                                                    Msg.METADATA_CONFIRM_RESULTS,
                                                    decision.results()))
                                    .build()
                            : new ToolResultMessage(result.results());
            rejectResume(editor, new SopInput.Messages(List.of(rawReply)), owner);
            rejectResume(
                    editor, new SopInput.Messages(List.of(new UserMessage("Continue"))), owner);
            if (asking) {
                var other = new ToolUseBlock(call.getId(), "other", Map.of());
                rejectResume(
                        editor,
                        new SopInput.Confirmations(
                                "request", List.of(new ConfirmResult(true, other))),
                        owner);
            } else {
                var other = ToolResultBlock.success("wrong").withIdAndName(call.getId(), "other");
                rejectResume(
                        editor, new SopInput.ExternalResults("request", List.of(other)), owner);
            }
            assertEquals(0, model.getCallCount());
            assertEquals(List.of(pending), agent.getAgentState(owner).getContext());

            agent.updateAgentState(owner, "shutdown", state -> state.setShutdownInterrupted(true));
            verifyApproval(editor.streamEvents(reply, Verdict.class, owner), "shared");
            rejectResume(editor, reply, owner);
            assertEquals(1, model.getCallCount());
        }
    }

    private static void rejectResume(SopAgent agent, SopInput input, RuntimeContext context) {
        StepVerifier.create(
                        agent.streamEvents(input, verdictSchema(), context)
                                .ofType(AgentResultEvent.class))
                .verifyError(IllegalStateException.class);
    }

    private static JsonNode verdictSchema() {
        return JsonUtils.getJsonCodec()
                .convertValue(
                        JsonSchemaUtils.generateSchemaFromClass(Verdict.class), JsonNode.class);
    }

    private static void verifyApproval(Flux<AgentEvent> events, String session) {
        StepVerifier.create(events)
                .expectNextMatches(
                        e ->
                                e instanceof AgentStartEvent start
                                        && session.equals(start.getSessionId()))
                .thenConsumeWhile(e -> !(e instanceof AgentResultEvent))
                .assertNext(
                        e ->
                                assertEquals(
                                        new Verdict(true),
                                        ((AgentResultEvent) e)
                                                .getResult()
                                                .getStructuredData(Verdict.class)))
                .expectNextMatches(AgentEndEvent.class::isInstance)
                .verifyComplete();
    }

    @Test
    void propagatesErrorsAndCancellationWithoutResubscribing() {
        ReActAgent agent = mock(ReActAgent.class);
        SopAgent reviewer = SopAgent.from(agent);
        var input = new SopInput.Messages(List.of(new UserMessage("Review")));
        RuntimeContext context = context("alice", "one");
        JsonNode schema = verdictSchema();
        var failure = new IllegalStateException("model failed");
        PublisherProbe<AgentEvent> pending = PublisherProbe.of(Flux.never());
        when(agent.streamEvents(input.messages(), Verdict.class, context))
                .thenReturn(Flux.error(failure));
        when(agent.streamEvents(input.messages(), schema, context)).thenReturn(pending.flux());

        StepVerifier.create(reviewer.streamEvents(input, Verdict.class, context))
                .expectErrorMatches(error -> error == failure)
                .verify();
        StepVerifier.create(reviewer.streamEvents(input, schema, context)).thenCancel().verify();
        pending.assertWasCancelled();
        assertEquals(1, pending.subscribeCount());
    }

    @Test
    void interruptOnlySignalsTheSelectedSessionOnSubscription() {
        ReActAgent agent = mock(ReActAgent.class);
        RuntimeContext context = context("alice", "one");
        Flux<AgentEvent> interrupt =
                SopAgent.from(agent).streamEvents(new SopInput.Interrupt(), Verdict.class, context);
        verifyNoInteractions(agent);
        StepVerifier.create(interrupt).verifyComplete();
        verify(agent).interrupt(context);
        verifyNoMoreInteractions(agent);
    }

    @Test
    void missingInputOrContextCannotStartOrInterruptADefaultSession() {
        ReActAgent agent = mock(ReActAgent.class);
        SopAgent sop = SopAgent.from(agent);
        assertThrows(
                IllegalArgumentException.class,
                () -> sop.streamEvents(null, Verdict.class, context("alice", "one")));
        assertThrows(
                NullPointerException.class,
                () -> sop.streamEvents(new SopInput.Interrupt(), Verdict.class, null));
        verifyNoInteractions(agent);
    }
}
