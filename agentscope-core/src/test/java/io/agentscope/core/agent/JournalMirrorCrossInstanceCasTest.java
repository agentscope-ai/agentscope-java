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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.JournalException;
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
import io.agentscope.core.state.AgentStateStore;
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

    @Test
    void detachedWorkingCopyReloadsMirrorVersionAfterAnotherInstanceWrites() {
        var a = agent(new CaptureModel(), true);
        var b = agent(new CaptureModel(), true);
        call(a, 0);
        call(b, 1);

        AgentState working = a.getAgentState(context);
        working.setSummary("edited-by-a");
        a.saveAgentState(context);

        assertEquals(0, a.getStateConflictCount());
        assertEquals(List.of(0L, 1L, 2L), states.writes);
        assertEquals("edited-by-a", a.inspectThreadState(context).state().getSummary());
        assertEquals("edited-by-a", storedState(a).getSummary());

        working.setSummary("saved-again");
        a.saveAgentState(context);
        assertEquals("saved-again", a.inspectThreadState(context).state().getSummary());
        assertEquals("saved-again", storedState(a).getSummary());
        call(a, 2);
        assertEquals(0, a.getStateConflictCount());
        assertPersistedHistory(a, true);
    }

    @Test
    void detachedWorkingCopyReloadsAnAbsentMirrorVersion() {
        var a = agent(new CaptureModel(), true);
        call(a, 0);
        states.delete(
                context.getUserId(),
                context.getSessionId(),
                a.threadKey(context).stateEntry("agent_state"));

        a.getAgentState(context).setSummary("after-deletion");
        a.saveAgentState(context);

        assertEquals(0, a.getStateConflictCount());
        assertEquals("after-deletion", a.inspectThreadState(context).state().getSummary());
        assertEquals("after-deletion", storedState(a).getSummary());
    }

    @Test
    void detachedWorkingCopyStillRejectsAnInterveningJournalWrite() {
        var a = agent(new CaptureModel(), true);
        var b = agent(new CaptureModel(), true);
        call(a, 0);
        a.getAgentState(context).setSummary("stale-edit");
        call(b, 1);
        var latest = b.inspectThreadState(context);
        long mirrorVersion = storedVersion(b);
        String mirrorState = storedState(b).toJson();

        assertThrows(JournalException.class, () -> a.saveAgentState(context));

        var after = b.inspectThreadState(context);
        assertEquals(latest.asOfSeq(), after.asOfSeq());
        assertEquals(latest.state().toJson(), after.state().toJson());
        assertEquals(mirrorVersion, storedVersion(b));
        assertEquals(mirrorState, storedState(b).toJson());
    }

    @Test
    void detachedWorkingCopyStillDetectsAnInterveningMirrorWrite() {
        var a = agent(new CaptureModel(), true);
        call(a, 0);
        a.getAgentState(context).setSummary("working-copy-edit");
        AgentState external = a.inspectThreadState(context).state();
        external.setSummary("external-edit");
        states.save(
                context.getUserId(),
                context.getSessionId(),
                a.threadKey(context).stateEntry("agent_state"),
                external);
        long mirrorVersion = storedVersion(a);

        assertThrows(ConcurrentSessionModificationException.class, () -> a.saveAgentState(context));

        assertEquals(1, a.getStateConflictCount());
        assertEquals(mirrorVersion, storedVersion(a));
        assertEquals("external-edit", storedState(a).getSummary());
    }

    @Test
    void hostedCallsAndAdministrativeUpdatesDoNotAccessTheStandaloneMirror() {
        var mirror = mock(AgentStateStore.class);
        var a =
                ReActAgent.builder()
                        .name("stable-agent")
                        .model(new CaptureModel())
                        .stateStore(mirror)
                        .threadJournalStore(journals)
                        .conflictPolicy(ConflictPolicy.FAIL)
                        .build();
        AgentExecutionHost host = (runtime, result, next) -> next.get();
        var hosted = RuntimeContext.builder(context).put(AgentExecutionHost.class, host).build();
        assertNotNull(a.call(List.of(new UserMessage("hosted-call")), hosted).block(WAIT));

        a.getAgentState(hosted).setSummary("working-copy-edit");
        a.saveAgentState(hosted);
        a.updateAgentState(hosted, "admin-edit", state -> state.setSummary("admin-edit"));

        assertEquals("admin-edit", a.inspectThreadState(hosted).state().getSummary());
        verifyNoInteractions(mirror);
    }

    private ReActAgent agent(Model model, boolean withJournal) {
        var builder =
                ReActAgent.builder()
                        .name("stable-agent")
                        .model(model)
                        .stateStore(states)
                        .conflictPolicy(ConflictPolicy.FAIL);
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

    private AgentState storedState(ReActAgent agent) {
        return states.get(
                        context.getUserId(),
                        context.getSessionId(),
                        agent.threadKey(context).stateEntry("agent_state"),
                        AgentState.class)
                .orElseThrow();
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
