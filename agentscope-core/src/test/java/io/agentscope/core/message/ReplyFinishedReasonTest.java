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
package io.agentscope.core.message;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.agentscope.core.agent.RunOutcome;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.exception.ErrorInfo;
import io.agentscope.core.exception.ErrorType;
import io.agentscope.core.util.JsonUtils;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class ReplyFinishedReasonTest {
    @ParameterizedTest
    @CsvSource({
        "MODEL_STOP, COMPLETED, COMPLETED",
        "TOOL_CALLS, , COMPLETED",
        "STRUCTURED_OUTPUT, COMPLETED, COMPLETED",
        "TOOL_SUSPENDED, , SUSPENDED",
        "HOST_PAUSED, , SUSPENDED",
        "REASONING_STOP_REQUESTED, , SUSPENDED",
        "ACTING_STOP_REQUESTED, , SUSPENDED",
        "PERMISSION_ASKING, , SUSPENDED",
        "MIDDLEWARE_STOP_REQUESTED, , SUSPENDED",
        "ALL_TOOLS_DENIED, , FAILED",
        "INTERRUPTED, INTERRUPTED, INTERRUPTED",
        "MAX_ITERATIONS, EXCEED_MAX_ITERS, FAILED",
        "TOOL_RETURN_DIRECT, COMPLETED, COMPLETED"
    })
    void projectsOnlyAtTheReplyBoundary(
            GenerateReason generation, ReplyFinishedReason expected, RunOutcome.Status status) {
        Msg candidate = AssistantMessage.builder().generateReason(generation).build();
        assertNull(candidate.getFinishedReason());
        Msg result = candidate.asReplyResult();
        assertEquals(expected, result.getFinishedReason());
        assertEquals(generation, result.getGenerateReason());
        assertEquals(new RunOutcome(status, generation.name()), RunOutcome.fromResult(result));
    }

    @ParameterizedTest
    @CsvSource({
        "COMPLETED, completed",
        "LENGTH, length",
        "INTERRUPTED, interrupted",
        "EXCEED_MAX_ITERS, exceed_max_iters",
        "ERROR, error"
    })
    void eventRoundTrip(ReplyFinishedReason reason, String wire) {
        var codec = JsonUtils.getJsonCodec();
        assertEquals("\"" + wire + "\"", codec.toJson(reason));
        ErrorInfo error = new ErrorInfo(ErrorType.RATE_LIMIT, "Please try again later.");
        AgentEndEvent end = AgentEndEvent.forReply("reply", reason, error);
        assertNotNull(end.getId());
        assertNotNull(end.getCreatedAt());
        String json = codec.toJson(end);
        assertEquals(wire, codec.fromJson(json, Map.class).get("finished_reason"));
        AgentEndEvent copy = (AgentEndEvent) codec.fromJson(json, AgentEvent.class);
        assertEquals(end.getId(), copy.getId());
        assertEquals(end.getCreatedAt(), copy.getCreatedAt());
        assertEquals("reply", copy.getReplyId());
        assertEquals(reason, copy.getFinishedReason());
        assertEquals(reason == ReplyFinishedReason.ERROR ? error : null, copy.getError());
    }

    @ParameterizedTest
    @EnumSource(MsgRole.class)
    void typedMessageBuildersAndCopiesPreserveErrors(MsgRole role) {
        var codec = JsonUtils.getJsonCodec();
        ErrorInfo error = new ErrorInfo(ErrorType.CONNECTION, "Connection failed.");
        Msg original =
                Msg.builderForRole(role)
                        .finishedReason(ReplyFinishedReason.ERROR)
                        .error(error)
                        .build();
        Msg copy =
                original.withContent(original.getContent())
                        .withMetadata(Map.of())
                        .withGenerateReason(GenerateReason.MODEL_STOP);
        String json = codec.toJson(copy);
        assertEquals("error", codec.fromJson(json, Map.class).get("finished_reason"));
        Msg restored = codec.fromJson(json, Msg.class);
        assertEquals(original.getClass(), restored.getClass());
        assertEquals(error, restored.getError());
        assertEquals(ReplyFinishedReason.ERROR, restored.getFinishedReason());
        assertEquals(copy, restored);
        assertEquals(copy.hashCode(), restored.hashCode());
    }

    @Test
    void legacyPayloadsAndConstructorsDoNotInventCompletion() {
        var codec = JsonUtils.getJsonCodec();
        Msg old = codec.fromJson("{\"role\":\"ASSISTANT\",\"content\":[]}", Msg.class);
        assertNull(old.getFinishedReason());
        assertNull(old.getError());
        assertFalse(codec.toJson(old).contains("finished_reason"));
        AgentEndEvent event = new AgentEndEvent("id", "time", "reply");
        String json = codec.toJson(event);
        assertFalse(json.contains("finished_reason"));
        assertFalse(json.contains("error"));
        AgentEndEvent restored = codec.fromJson(json, AgentEndEvent.class);
        assertEquals("id", restored.getId());
        assertEquals("time", restored.getCreatedAt());
        assertNull(restored.getFinishedReason());
        assertNull(restored.getError());
        assertNotNull(new AgentEndEvent("reply").getId());
        assertThrows(IllegalArgumentException.class, () -> ReplyFinishedReason.fromValue("stop"));
    }
}
