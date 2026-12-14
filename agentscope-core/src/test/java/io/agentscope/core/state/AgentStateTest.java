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
package io.agentscope.core.state;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class AgentStateTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void defaultsAreApplied() {
        AgentState s = AgentState.builder().build();
        assertNotNull(s.getSessionId());
        assertEquals(
                32, s.getSessionId().length(), "default session id should be 32-char uuid hex");
        assertNotNull(s.getReplyId());
        assertEquals(32, s.getReplyId().length());
        assertEquals("", s.getSummary());
        assertEquals(List.of(), s.getContext());
        assertEquals(0, s.getCurIter());
        assertNull(s.getShutdownInputMessageIds());
        assertEquals(PermissionMode.DEFAULT, s.getPermissionContext().getMode());
        assertEquals(100, s.getToolContext().getMaxCacheFiles());
        assertEquals(List.of(), s.getTasksContext().getTasks());
    }

    @Test
    void explicitFieldsWin() {
        Msg msg = Msg.builder().role(MsgRole.USER).textContent("hello").build();
        PermissionContextState pc =
                PermissionContextState.builder().mode(PermissionMode.BYPASS).build();
        ToolContextState tc = ToolContextState.builder().maxCacheFiles(5).build();
        TaskContextState tasks =
                new TaskContextState(
                        List.of(
                                Task.builder()
                                        .subject("s")
                                        .description("d")
                                        .id("t1")
                                        .createdAt("2026-01-01T00:00:00+00:00")
                                        .build()));

        AgentState s =
                AgentState.builder()
                        .sessionId("sess-1")
                        .replyId("reply-1")
                        .summary("rolling summary")
                        .curIter(7)
                        .context(List.of(msg))
                        .shutdownInterrupted(true)
                        .shutdownInputMessageIds(List.of(msg.getId()))
                        .permissionContext(pc)
                        .toolContext(tc)
                        .tasksContext(tasks)
                        .build();

        assertEquals("sess-1", s.getSessionId());
        assertEquals("reply-1", s.getReplyId());
        assertEquals("rolling summary", s.getSummary());
        assertEquals(7, s.getCurIter());
        assertEquals(1, s.getContext().size());
        assertEquals(List.of(msg.getId()), s.getShutdownInputMessageIds());
        assertEquals(PermissionMode.BYPASS, s.getPermissionContext().getMode());
        assertEquals(5, s.getToolContext().getMaxCacheFiles());
        assertEquals(1, s.getTasksContext().getTasks().size());
    }

    @Test
    void contextGetterReturnsDefensiveCopy() {
        AgentState s = AgentState.builder().build();
        assertThrows(
                UnsupportedOperationException.class,
                () ->
                        s.getContext()
                                .add(Msg.builder().role(MsgRole.USER).textContent("x").build()));
    }

    @Test
    void mutableContextHandleAppendsInPlace() {
        AgentState s = AgentState.builder().build();
        s.contextMutable().add(Msg.builder().role(MsgRole.USER).textContent("first").build());
        s.contextMutable().add(Msg.builder().role(MsgRole.ASSISTANT).textContent("reply").build());
        assertEquals(2, s.getContext().size());
    }

    @Test
    void settersBehave() {
        AgentState s = AgentState.builder().build();
        s.setCurIter(3);
        assertEquals(3, s.getCurIter());
        s.setSummary("new");
        assertEquals("new", s.getSummary());
        s.setSummary(null);
        assertEquals("", s.getSummary());
        s.setReplyId("explicit");
        assertEquals("explicit", s.getReplyId());
        s.setReplyId(null);
        assertEquals(32, s.getReplyId().length());
    }

    @Test
    void addMessageBuilderHelper() {
        AgentState s =
                AgentState.builder()
                        .addMessage(Msg.builder().role(MsgRole.USER).textContent("a").build())
                        .addMessage(Msg.builder().role(MsgRole.ASSISTANT).textContent("b").build())
                        .build();
        assertEquals(2, s.getContext().size());
    }

    @Test
    void jsonRoundTripPreservesScalars() throws Exception {
        AgentState original =
                AgentState.builder()
                        .sessionId("sess-9")
                        .replyId("reply-9")
                        .summary("rolling")
                        .curIter(5)
                        .shutdownInterrupted(true)
                        .shutdownInputMessageIds(List.of("input-1", "input-2"))
                        .permissionContext(
                                PermissionContextState.builder()
                                        .mode(PermissionMode.EXPLORE)
                                        .build())
                        .build();
        String json = mapper.writeValueAsString(original);
        assertTrue(json.contains("\"session_id\":\"sess-9\""), () -> json);
        assertTrue(json.contains("\"reply_id\":\"reply-9\""), () -> json);
        assertTrue(json.contains("\"cur_iter\":5"), () -> json);
        assertTrue(json.contains("\"summary\":\"rolling\""), () -> json);
        assertTrue(
                json.contains("\"shutdown_input_message_ids\":[\"input-1\",\"input-2\"]"),
                () -> json);
        AgentState decoded = mapper.readValue(json, AgentState.class);
        assertEquals(original.getSessionId(), decoded.getSessionId());
        assertEquals(original.getReplyId(), decoded.getReplyId());
        assertEquals(original.getCurIter(), decoded.getCurIter());
        assertEquals(original.getSummary(), decoded.getSummary());
        assertEquals(original.getShutdownInputMessageIds(), decoded.getShutdownInputMessageIds());
        assertEquals(
                original.getPermissionContext().getMode(),
                decoded.getPermissionContext().getMode());
    }

    @Test
    void finalAnswerRetryRoundTripsAndStaysAbsentWhenNone() throws Exception {
        AgentState plain = AgentState.builder().build();
        String json = mapper.writeValueAsString(plain);
        assertFalse(json.contains("\"final_answer_retry\""), () -> json);
        assertNull(mapper.readValue(json, AgentState.class).getFinalAnswerRetry());
        assertNull(
                mapper.readValue("{\"session_id\":\"only-id\"}", AgentState.class)
                        .getFinalAnswerRetry(),
                "a state stored before the property existed decodes as none pending");

        plain.setFinalAnswerRetry(
                List.of(
                        Msg.builder().role(MsgRole.ASSISTANT).textContent("draft").build(),
                        Msg.builder().role(MsgRole.USER).textContent("fix").build()));

        AgentState decoded = mapper.readValue(mapper.writeValueAsString(plain), AgentState.class);
        assertEquals(
                List.of(MsgRole.ASSISTANT, MsgRole.USER),
                decoded.getFinalAnswerRetry().stream().map(Msg::getRole).toList());
        assertEquals(
                List.of("draft", "fix"),
                decoded.getFinalAnswerRetry().stream().map(Msg::getTextContent).toList());

        // The way stores and the journal move state around.
        AgentState restored = AgentState.fromJsonString(plain.toJson());
        assertEquals(
                List.of("draft", "fix"),
                restored.getFinalAnswerRetry().stream().map(Msg::getTextContent).toList(),
                "through the state's own JSON codec");
    }

    @Test
    void builderCarriesFinalAnswerRetryAndEqualitySeesIt() {
        List<Msg> transcript = List.of(Msg.builder().role(MsgRole.USER).textContent("fix").build());

        // The builder is how state is copied field by field: it must not drop the transcript.
        AgentState pending =
                AgentState.builder()
                        .sessionId("s")
                        .replyId("r")
                        .finalAnswerRetry(transcript)
                        .build();
        assertEquals(transcript, pending.getFinalAnswerRetry());

        // Copies that share everything else — the sub-contexts are compared by identity — so
        // the transcript is the only possible difference.
        AgentState sameTranscript =
                copyOf(pending).finalAnswerRetry(new ArrayList<>(transcript)).build();
        AgentState noTranscript = copyOf(pending).build();
        assertEquals(pending, sameTranscript);
        assertNotEquals(pending, noTranscript, "a pending transcript is part of the state's value");
        assertNotEquals(pending.hashCode(), noTranscript.hashCode());
    }

    /** A builder carrying every field of {@code state} except the pending transcript. */
    private static AgentState.Builder copyOf(AgentState state) {
        return AgentState.builder()
                .sessionId(state.getSessionId())
                .threadId(state.getThreadId())
                .userId(state.getUserId())
                .summary(state.getSummary())
                .context(state.getContext())
                .replyId(state.getReplyId())
                .curIter(state.getCurIter())
                .shutdownInterrupted(state.isShutdownInterrupted())
                .permissionContext(state.getPermissionContext())
                .toolContext(state.getToolContext())
                .tasksContext(state.getTasksContext())
                .planModeContext(state.getPlanModeContext());
    }

    @Test
    void jsonOptionalFieldsFallBackToDefaults() throws Exception {
        AgentState decoded = mapper.readValue("{\"session_id\":\"only-id\"}", AgentState.class);
        assertEquals("only-id", decoded.getSessionId());
        assertEquals("main", decoded.getThreadId());
        assertEquals("", decoded.getSummary());
        assertEquals(0, decoded.getCurIter());
        assertNotNull(decoded.getReplyId());
        assertNull(decoded.getShutdownInputMessageIds());
    }

    @Test
    void setPermissionContextReplacesAndRejectsNull() {
        AgentState state = AgentState.builder().sessionId("s").build();
        PermissionContextState original = state.getPermissionContext();

        org.junit.jupiter.api.Assertions.assertThrows(
                NullPointerException.class, () -> state.setPermissionContext(null));

        PermissionContextState replacement =
                PermissionContextState.builder().mode(PermissionMode.DONT_ASK).build();
        state.setPermissionContext(replacement);
        org.junit.jupiter.api.Assertions.assertSame(replacement, state.getPermissionContext());
    }
}
