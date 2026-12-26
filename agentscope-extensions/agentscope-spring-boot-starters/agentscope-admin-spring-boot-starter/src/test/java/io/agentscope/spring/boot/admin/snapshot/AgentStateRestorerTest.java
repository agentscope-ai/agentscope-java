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
package io.agentscope.spring.boot.admin.snapshot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.shutdown.GracefulShutdownManager;
import io.agentscope.core.state.AgentState;
import java.util.List;
import org.junit.jupiter.api.Test;

class AgentStateRestorerTest {

    private static Msg textMsg(MsgRole role, String name, String text) {
        return Msg.builder()
                .role(role)
                .name(name)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    @Test
    void restoresSummaryAndContextInPlace() {
        AgentState live =
                AgentState.builder()
                        .sessionId("sess-1")
                        .summary("v0 summary")
                        .addMessage(textMsg(MsgRole.USER, "user", "msg-1"))
                        .build();
        String snapshotJson = live.toJson();

        live.setSummary("v1 summary");
        live.contextMutable().add(textMsg(MsgRole.ASSISTANT, "bot", "msg-2"));
        assertThat(live.getSummary()).isEqualTo("v1 summary");
        assertThat(live.getContext()).hasSize(2);

        AgentStateRestorer.restore(live, snapshotJson);

        assertThat(live.getSummary()).isEqualTo("v0 summary");
        assertThat(live.getContext()).hasSize(1);
        assertThat(live.getContext().get(0).getTextContent()).isEqualTo("msg-1");
    }

    @Test
    void restoresShutdownInputIdsAndConsumesExactRetry() {
        Msg interruptedInput =
                Msg.builder()
                        .id("interrupted-input")
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text("request").build())
                        .build();
        AgentState snapshot =
                AgentState.builder()
                        .sessionId("sess-1")
                        .shutdownInterrupted(true)
                        .shutdownInputMessageIds(List.of(interruptedInput.getId()))
                        .shutdownAppliedInputs(
                                List.of(
                                        new AgentState.AppliedInputRef(
                                                0, interruptedInput.getId(), null)))
                        .build();
        AgentState live =
                AgentState.builder()
                        .sessionId("sess-1")
                        .shutdownInputMessageIds(List.of("stale-live-id"))
                        .build();

        AgentStateRestorer.restore(live, snapshot.toJson());

        assertThat(live.getShutdownInputMessageIds()).containsExactly(interruptedInput.getId());
        assertThat(live.getShutdownAppliedInputs())
                .containsExactly(new AgentState.AppliedInputRef(0, interruptedInput.getId(), null));
        assertThat(
                        GracefulShutdownManager.getInstance()
                                .matchesShutdownInputs(live, List.of(interruptedInput)))
                .isTrue();
        assertThat(live.isShutdownInterrupted()).isTrue();
        GracefulShutdownManager.getInstance().checkAndClearShutdownInterruptedForState(live);
        assertThat(live.isShutdownInterrupted()).isFalse();
        assertThat(live.getShutdownInputMessageIds()).isNull();
        assertThat(live.getShutdownAppliedInputs()).isNull();
    }

    @Test
    void restoredShutdownInputIdsAcceptDifferentRequestAndAreConsumed() {
        AgentState snapshot =
                AgentState.builder()
                        .sessionId("sess-1")
                        .shutdownInterrupted(true)
                        .shutdownInputMessageIds(List.of("interrupted-input"))
                        .build();
        AgentState live = AgentState.builder().sessionId("sess-1").build();
        Msg newInput =
                Msg.builder()
                        .id("new-input")
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text("different request").build())
                        .build();

        AgentStateRestorer.restore(live, snapshot.toJson());

        assertThat(
                        GracefulShutdownManager.getInstance()
                                .matchesShutdownInputs(live, List.of(newInput)))
                .isFalse();
        assertThat(live.isShutdownInterrupted()).isTrue();
        GracefulShutdownManager.getInstance().checkAndClearShutdownInterruptedForState(live);
        assertThat(live.isShutdownInterrupted()).isFalse();
        assertThat(live.getShutdownInputMessageIds()).isNull();
    }

    @Test
    void restoresNullShutdownInputIdsWithoutDiscardingNewInput() {
        AgentState snapshot =
                AgentState.builder().sessionId("sess-1").shutdownInterrupted(true).build();
        AgentState live =
                AgentState.builder()
                        .sessionId("sess-1")
                        .shutdownInputMessageIds(List.of("stale-live-id"))
                        .build();

        AgentStateRestorer.restore(live, snapshot.toJson());

        assertThat(live.getShutdownInputMessageIds()).isNull();
        assertThat(
                        GracefulShutdownManager.getInstance()
                                .matchesShutdownInputs(
                                        live, List.of(textMsg(MsgRole.USER, "user", "new input"))))
                .isFalse();
        assertThat(live.isShutdownInterrupted()).isTrue();
        GracefulShutdownManager.getInstance().checkAndClearShutdownInterruptedForState(live);
        assertThat(live.isShutdownInterrupted()).isFalse();
        assertThat(live.getShutdownInputMessageIds()).isNull();
    }

    @Test
    void restoreDropsAPendingRetryTranscript() {
        AgentState live = AgentState.builder().sessionId("sess-1").build();
        String snapshotJson = live.toJson();

        // A gate retry of the live conversation is still unresolved.
        live.setFinalAnswerRetry(List.of(textMsg(MsgRole.ASSISTANT, "bot", "rejected draft")));

        AgentStateRestorer.restore(live, snapshotJson);

        assertThat(live.getFinalAnswerRetry()).isNull();
    }

    @Test
    void rejectsMismatchedSessionId() {
        AgentState live = AgentState.builder().sessionId("sess-1").build();
        AgentState other = AgentState.builder().sessionId("sess-2").summary("x").build();
        String json = other.toJson();
        assertThatThrownBy(() -> AgentStateRestorer.restore(live, json))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sess-2")
                .hasMessageContaining("sess-1");
    }

    @Test
    void rejectsBlankJson() {
        AgentState live = AgentState.builder().sessionId("sess-1").build();
        assertThatThrownBy(() -> AgentStateRestorer.restore(live, ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsInvalidJson() {
        AgentState live = AgentState.builder().sessionId("sess-1").build();
        assertThatThrownBy(() -> AgentStateRestorer.restore(live, "{not json"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid AgentState snapshot");
    }
}
