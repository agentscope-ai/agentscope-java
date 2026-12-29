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
package io.agentscope.harness.agent.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.State;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.team.TeamSessionMembership.MemberSession;
import io.agentscope.harness.agent.team.TeamSessionMembership.Membership;
import io.agentscope.harness.agent.team.TeamSessionMembership.Role;
import io.agentscope.harness.agent.team.TeamSessionMembership.SessionKey;
import io.agentscope.harness.agent.team.TeamSessionMembership.TeamAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LocalTeamClientMembershipTest {

    private static final List<String> COMPLETION_META = List.of("teams", "ns", "membership");

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void strictCompletionUsesOneMetaSnapshotWithoutContention(boolean reopen) {
        CompletionFaultStore store = new CompletionFaultStore();
        LocalTeamClient original = new LocalTeamClient(store);
        TeamSessionMembership membership =
                adoptCompletionTeam(original, new InMemoryAgentStateStore());
        SessionKey session = new SessionKey("state", "alice", "leader-session");
        Membership before = membership.findMembership(session).block();
        LocalTeamClient completing = reopen ? new LocalTeamClient(store) : original;
        store.metaReads.set(0);

        completing.completeTeam("ns", "membership").block();

        assertEquals(1, store.metaReads.get());
        assertEquals("Completed", store.get(COMPLETION_META, "meta").value().get("phase"));
        assertEquals(before, membership.findMembership(session).block());
        store.metaReads.set(0);
        completing.completeTeam("ns", "membership").block();
        assertEquals(1, store.metaReads.get());
        assertEquals(1, store.casAttempts);
    }

    @Test
    void strictCompletionRereadsAfterConcurrentAdoptionAndPreservesMarker() {
        CompletionFaultStore store = new CompletionFaultStore();
        LocalTeamClient completing = new LocalTeamClient(store);
        createCompletionTeam(completing);
        InMemoryAgentStateStore states = new InMemoryAgentStateStore();
        states.save("alice", "leader-session", "agent", new SavedState("original"));
        TeamSessionMembership membership =
                completing.sessionMembership("app", Map.of("state", states));
        MemberSession leader =
                new MemberSession(
                        "lead",
                        "alice",
                        "lead",
                        Role.LEADER,
                        new SessionKey("state", "alice", "leader-session"));
        AtomicInteger readsBeforeConflict = new AtomicInteger();
        AtomicReference<Membership> adopted = new AtomicReference<>();
        store.beforeCompletionCas.set(
                () -> {
                    readsBeforeConflict.set(store.metaReads.get());
                    adopted.set(
                            new LocalTeamClient(store)
                                    .sessionMembership("app", Map.of("state", states))
                                    .adoptTeam(
                                            "alice",
                                            new TeamAddress("ns", "membership"),
                                            "membership",
                                            List.of(leader))
                                    .block()
                                    .memberships()
                                    .get(0));
                });
        store.metaReads.set(0);

        completing.completeTeam("ns", "membership").block();

        assertEquals(1, readsBeforeConflict.get());
        assertEquals(2, store.casAttempts);
        assertEquals("Completed", store.get(COMPLETION_META, "meta").value().get("phase"));
        assertEquals(adopted.get(), membership.findMembership(leader.session()).block());
        assertEquals(
                adopted.get().teamId(),
                membership.getTeam("alice", new TeamAddress("ns", "membership")).block().teamId());
        assertEquals(0, store.unconditionalWrites);
    }

    @Test
    void completionWithoutMembershipOptInRetainsVersionedStoreFallback() {
        CompletionFaultStore store = new CompletionFaultStore();
        LocalTeamClient client = new LocalTeamClient(store);
        createCompletionTeam(client);
        store.rejectCompletion = true;

        client.completeTeam("ns", "membership").block();

        assertEquals("Completed", store.get(COMPLETION_META, "meta").value().get("phase"));
        assertEquals(1, store.casAttempts);
        assertEquals(1, store.unconditionalWrites);
    }

    @Test
    void rejectedMembershipConfigurationDoesNotChangeLegacyCompletion() {
        CompletionFaultStore store = new CompletionFaultStore();
        LocalTeamClient client = new LocalTeamClient(store);
        createCompletionTeam(client);
        assertThrows(IllegalArgumentException.class, () -> client.sessionMembership("", Map.of()));
        store.rejectCompletion = true;

        client.completeTeam("ns", "membership").block();

        assertEquals("Completed", store.get(COMPLETION_META, "meta").value().get("phase"));
        assertEquals(1, store.casAttempts);
        assertEquals(1, store.unconditionalWrites);
    }

    @Test
    void successfulMembershipOptInProtectsUnadoptedMetadataOnContention() {
        CompletionFaultStore store = new CompletionFaultStore();
        LocalTeamClient client = new LocalTeamClient(store);
        createCompletionTeam(client);
        client.sessionMembership("app", Map.of());
        StoreItem before = store.get(COMPLETION_META, "meta");
        store.rejectCompletion = true;

        assertThrows(
                TeamConflictException.class, () -> client.completeTeam("ns", "membership").block());

        assertEquals(before, store.get(COMPLETION_META, "meta"));
        assertEquals(10, store.casAttempts);
        assertEquals(0, store.unconditionalWrites);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void enabledOrReopenedClientPreservesAdoptedMetadataAndTokenOnContention(boolean reopen) {
        CompletionFaultStore store = new CompletionFaultStore();
        LocalTeamClient original = new LocalTeamClient(store);
        InMemoryAgentStateStore states = new InMemoryAgentStateStore();
        TeamSessionMembership membership = adoptCompletionTeam(original, states);
        SessionKey session = new SessionKey("state", "alice", "leader-session");
        Membership beforeMembership = membership.findMembership(session).block();
        StoreItem beforeMeta = store.get(COMPLETION_META, "meta");
        LocalTeamClient completing = reopen ? new LocalTeamClient(store) : original;
        store.rejectCompletion = true;

        assertThrows(
                TeamConflictException.class,
                () -> completing.completeTeam("ns", "membership").block());

        assertEquals(beforeMeta, store.get(COMPLETION_META, "meta"));
        assertEquals(beforeMembership, membership.findMembership(session).block());
        assertEquals(10, store.casAttempts);
        assertEquals(0, store.unconditionalWrites);
    }

    @Test
    void adoptedMetadataCannotFallBackThroughNonversionedProvider() {
        InMemoryStore store = new InMemoryStore();
        adoptCompletionTeam(new LocalTeamClient(store), new InMemoryAgentStateStore());
        StoreItem before = store.get(COMPLETION_META, "meta");
        AtomicInteger writes = new AtomicInteger();
        BaseStore legacy =
                new BaseStore() {
                    @Override
                    public StoreItem get(List<String> namespace, String key) {
                        return store.get(namespace, key);
                    }

                    @Override
                    public void put(List<String> namespace, String key, Map<String, Object> value) {
                        writes.incrementAndGet();
                        store.put(namespace, key, value);
                    }

                    @Override
                    public List<StoreItem> search(List<String> namespace, int limit, int offset) {
                        return store.search(namespace, limit, offset);
                    }

                    @Override
                    public void delete(List<String> namespace, String key) {
                        store.delete(namespace, key);
                    }
                };

        assertThrows(
                IllegalStateException.class,
                () -> new LocalTeamClient(legacy).completeTeam("ns", "membership").block());

        assertEquals(before, store.get(COMPLETION_META, "meta"));
        assertEquals(0, writes.get());
    }

    private static void createCompletionTeam(LocalTeamClient client) {
        client.createTeam(
                        new TeamCreateSpec("membership", "ns", "objective", "lead", "", List.of()))
                .block();
    }

    private static TeamSessionMembership adoptCompletionTeam(
            LocalTeamClient client, InMemoryAgentStateStore states) {
        createCompletionTeam(client);
        states.save("alice", "leader-session", "agent", new SavedState("original"));
        TeamSessionMembership membership = client.sessionMembership("app", Map.of("state", states));
        membership
                .adoptTeam(
                        "alice",
                        new TeamAddress("ns", "membership"),
                        "membership",
                        List.of(
                                new MemberSession(
                                        "lead",
                                        "alice",
                                        "lead",
                                        Role.LEADER,
                                        new SessionKey("state", "alice", "leader-session"))))
                .block();
        return membership;
    }

    private static class CompletionFaultStore extends InMemoryStore {
        boolean rejectCompletion;
        int casAttempts;
        int unconditionalWrites;
        final AtomicInteger metaReads = new AtomicInteger();
        final AtomicReference<Runnable> beforeCompletionCas = new AtomicReference<>();

        @Override
        public StoreItem get(List<String> namespace, String key) {
            if (namespace.equals(COMPLETION_META) && key.equals("meta")) {
                metaReads.incrementAndGet();
            }
            return super.get(namespace, key);
        }

        @Override
        public boolean putIfVersion(
                List<String> namespace,
                String key,
                Map<String, Object> value,
                long expectedVersion) {
            if (namespace.equals(COMPLETION_META)
                    && key.equals("meta")
                    && "Completed".equals(value.get("phase"))) {
                casAttempts++;
                Runnable interleave = beforeCompletionCas.getAndSet(null);
                if (interleave != null) {
                    interleave.run();
                }
                if (rejectCompletion) {
                    return false;
                }
            }
            return super.putIfVersion(namespace, key, value, expectedVersion);
        }

        @Override
        public void put(List<String> namespace, String key, Map<String, Object> value) {
            if (rejectCompletion && namespace.equals(COMPLETION_META) && key.equals("meta")) {
                unconditionalWrites++;
            }
            super.put(namespace, key, value);
        }
    }

    public record SavedState(String value) implements State {}
}
