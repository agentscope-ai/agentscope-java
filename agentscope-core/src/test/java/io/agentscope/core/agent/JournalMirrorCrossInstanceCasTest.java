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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.JournalProjection;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.ConcurrentSessionModificationException;
import io.agentscope.core.state.ConflictPolicy;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.State;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

/** Native journal history and compatibility-mirror versions across agent instances. */
class JournalMirrorCrossInstanceCasTest {
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final List<String> MARKERS = List.of("turn-one", "turn-two", "turn-three");
    private final RuntimeContext context =
            RuntimeContext.builder().userId("test-user").sessionId("same-session").build();
    private final TraceStore states = new TraceStore();
    private final InMemoryThreadJournalStore journals = new InMemoryThreadJournalStore();

    @Test
    void serialAThenBThenAReloadsMirrorVersionWithoutConflict() {
        var aModel = new CaptureModel();
        var bModel = new CaptureModel();
        var a = agent(aModel, true);
        var b = agent(bModel, true);
        call(a, 0);
        assertEquals(0, a.getStateConflictCount());
        call(b, 1);
        assertEquals(0, b.getStateConflictCount());
        call(a, 2);
        assertEquals(
                0,
                a.getStateConflictCount(),
                "Returning instance A must reload its mirror version");
        assertEquals(2, aModel.requests.size());
        assertEquals(1, bModel.requests.size());
        assertEquals(List.of(0L, 1L, 2L), states.writes);
        assertMarkers(aModel.requests.get(1));
        assertPersistedHistory(a, true);
    }

    @Test
    void singleInstanceAThenAThenAHasNoMirrorConflict() {
        var model = new CaptureModel();
        var a = agent(model, true);
        for (int turn = 0; turn < MARKERS.size(); turn++) call(a, turn);
        assertEquals(0, a.getStateConflictCount());
        assertMarkers(model.requests.get(2));
        assertPersistedHistory(a, true);
    }

    @Test
    void serialCrossInstanceWithoutJournalReloadsMirrorVersion() {
        var aModel = new CaptureModel();
        var a = agent(aModel, false);
        var b = agent(new CaptureModel(), false);
        call(a, 0);
        call(b, 1);
        call(a, 2);
        assertEquals(0, a.getStateConflictCount());
        assertEquals(0, b.getStateConflictCount());
        assertMarkers(aModel.requests.get(1));
        assertPersistedHistory(a, false);
    }

    @Test
    void missingMirrorDoesNotReuseAnOldInstanceVersion() {
        var agent = agent(new CaptureModel(), true);
        call(agent, 0);
        states.delete(
                context.getUserId(),
                context.getSessionId(),
                agent.threadKey(context).stateEntry("agent_state"));
        call(agent, 1);
        call(agent, 2);
        assertEquals(0, agent.getStateConflictCount());
        assertPersistedHistory(agent, true);
    }

    @Test
    void concurrentMirrorWriteStillConflictsInsteadOfBeingSilentlyOverwritten() {
        var model = new CaptureModel();
        var agent =
                ReActAgent.builder()
                        .name("stable-agent")
                        .model(model)
                        .stateStore(states)
                        .threadJournalStore(journals)
                        .conflictPolicy(ConflictPolicy.FAIL)
                        .build();
        call(agent, 0);
        model.onRequest =
                () -> {
                    String key = agent.threadKey(context).stateEntry("agent_state");
                    var current =
                            states.getVersioned(
                                    context.getUserId(),
                                    context.getSessionId(),
                                    key,
                                    AgentState.class);
                    states.save(context.getUserId(), context.getSessionId(), key, current.value());
                };
        assertThrows(ConcurrentSessionModificationException.class, () -> call(agent, 1));
        assertTrue(agent.getStateConflictCount() > 0);
        assertEquals(2, storedVersion(agent));
    }

    @Test
    void serialPolicyReplacementAcrossInstancesReloadsMirrorVersion() {
        var aModel = new CaptureModel();
        var a = agent(aModel, true);
        var b = agent(new CaptureModel(), true);
        var permission = PermissionContextState.builder().mode(PermissionMode.BYPASS).build();
        for (int turn = 0; turn < MARKERS.size(); turn++) {
            var current = turn == 1 ? b : a;
            current.replacePermissionContext(context, permission);
            call(current, turn);
        }
        assertEquals(
                0,
                a.getStateConflictCount(),
                "Policy replacement must use the current mirror version");
        assertEquals(0, b.getStateConflictCount());
        assertEquals(6, storedVersion(a));
        assertMarkers(aModel.requests.get(1));
        assertPersistedHistory(a, true);
    }

    @Test
    void administrativeMirrorWriteStillDetectsAConcurrentStoreWrite() {
        var a =
                ReActAgent.builder()
                        .name("stable-agent")
                        .model(new CaptureModel())
                        .stateStore(states)
                        .threadJournalStore(journals)
                        .conflictPolicy(ConflictPolicy.FAIL)
                        .build();
        call(a, 0);
        String key = a.threadKey(context).stateEntry("agent_state");
        assertThrows(
                ConcurrentSessionModificationException.class,
                () ->
                        a.updateAgentState(
                                context,
                                "administrative-change",
                                state ->
                                        states.save(
                                                context.getUserId(),
                                                context.getSessionId(),
                                                key,
                                                state)));
        assertTrue(a.getStateConflictCount() > 0);
    }

    private ReActAgent agent(Model model, boolean withJournal) {
        var builder = ReActAgent.builder().name("stable-agent").model(model).stateStore(states);
        if (withJournal) builder.threadJournalStore(journals);
        return builder.build();
    }

    private void call(ReActAgent agent, int turn) {
        assertNotNull(agent.call(List.of(new UserMessage(MARKERS.get(turn))), context).block(WAIT));
    }

    private long storedVersion(ReActAgent agent) {
        return states.getVersioned(
                        context.getUserId(),
                        context.getSessionId(),
                        agent.threadKey(context).stateEntry("agent_state"),
                        AgentState.class)
                .version();
    }

    private void assertPersistedHistory(ReActAgent agent, boolean withJournal) {
        var stored =
                states.getVersioned(
                        context.getUserId(),
                        context.getSessionId(),
                        agent.threadKey(context).stateEntry("agent_state"),
                        AgentState.class);
        assertNotNull(stored.value());
        assertMarkers(stored.value().getContext());
        if (withJournal) {
            var restored =
                    JournalProjection.read(journals.open(agent.threadKey(context), context))
                            .restore();
            assertNotNull(restored);
            assertMarkers(restored.getContext());
        }
    }

    private static void assertMarkers(List<Msg> messages) {
        var texts = messages.stream().map(Msg::getTextContent).toList();
        for (String marker : MARKERS) assertEquals(1, Collections.frequency(texts, marker), marker);
    }

    private static final class CaptureModel implements Model {
        final List<List<Msg>> requests = new ArrayList<>();
        Runnable onRequest = () -> {};

        @Override
        public String getModelName() {
            return "offline-fixture";
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            onRequest.run();
            requests.add(List.copyOf(messages));
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("offline-answer").build()))
                            .build());
        }
    }

    private static final class TraceStore extends InMemoryAgentStateStore {
        final List<Long> writes = new ArrayList<>();

        @Override
        public synchronized long saveIfVersion(
                String user, String session, String key, State state, long expected) {
            long assigned = super.saveIfVersion(user, session, key, state, expected);
            writes.add(expected);
            return assigned;
        }
    }
}
