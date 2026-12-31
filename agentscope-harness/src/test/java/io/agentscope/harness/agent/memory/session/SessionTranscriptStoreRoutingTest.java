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
package io.agentscope.harness.agent.memory.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.middleware.TranscriptMiddleware;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.testing.HarnessQuiescence;
import io.agentscope.harness.agent.transcript.ObjectStoreTranscriptStore;
import io.agentscope.harness.agent.transcript.TranscriptRef;
import io.agentscope.harness.agent.transcript.TranscriptStore;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

/**
 * Regression test for #2918: segments of the default {@link ObjectStoreTranscriptStore} must be
 * keyed so that they land on the sessions route {@code RemoteFilesystemSpec} registers ({@code
 * agents/{agentId}/sessions/}). Keyed as {@code {tenant}/{agentId}/{sessionId}/events/...} they
 * match no route and stay on the default backend, which is the local disk.
 *
 * <p>Only the store the builder installs itself is keyed that way. One supplied through {@code
 * transcriptStore(...)} keeps the tenant layout, whatever its class.
 */
@HarnessQuiescence
class SessionTranscriptStoreRoutingTest {

    @TempDir Path workspace;

    /** Backend of a transcript store the builder is given, separate from the workspace. */
    @TempDir Path backend;

    /** Key of a transcript segment as {@link ObjectStoreTranscriptStore} names it. */
    private static final Pattern SEGMENT = Pattern.compile(".*/events/\\d+-\\d+-[^.]+\\.jsonl");

    private static boolean isSegment(StoreItem item) {
        return SEGMENT.matcher(item.key()).matches();
    }

    private static Msg message(String id, String text) {
        return Msg.builder()
                .id(id)
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    private static Msg userMsg(String text) {
        return message("user", text);
    }

    private static Model stubModel(String text) {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub-model");
        when(model.stream(anyList(), any(), any()))
                .thenReturn(
                        Flux.just(
                                new ChatResponse(
                                        "stub-id",
                                        List.of(TextBlock.builder().text(text).build()),
                                        null,
                                        Map.of(),
                                        "stop")));
        return model;
    }

    /** The sessions route of {@code agent-a} as {@code RemoteFilesystemSpec} registers it. */
    private AbstractFilesystem compositeWithSessionsRoute(InMemoryStore store) {
        return compositeWithSessionsRoute(store, "agent-a");
    }

    /** The sessions route of {@code agentId} as {@code RemoteFilesystemSpec} registers it. */
    private AbstractFilesystem compositeWithSessionsRoute(InMemoryStore store, String agentId) {
        RemoteFilesystem sessionsRoute =
                new RemoteFilesystem(
                        store, List.of("agents", agentId, "users", "user-1", "sessions"));
        LocalFilesystem defaultBackend =
                new LocalFilesystem(workspace, false, 10, rc -> List.of("u1"));
        return new CompositeFilesystem(
                defaultBackend, Map.of("agents/" + agentId + "/sessions/", sessionsRoute));
    }

    /** An agent that has said something, as the middleware sees it at the end of a call. */
    private static Agent agentNamed(String name) {
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn(name);
        when(agent.getAgentState())
                .thenReturn(AgentState.builder().context(List.of(message("m1", "hello"))).build());
        return agent;
    }

    /**
     * Runs the middleware the way the agent's chain does. The transcript is written once this
     * returns.
     */
    private static void runTranscript(
            TranscriptMiddleware middleware, Agent agent, String sessionId) {
        middleware
                .onAgent(
                        agent,
                        RuntimeContext.builder().userId("user-1").sessionId(sessionId).build(),
                        new AgentInput(List.of()),
                        input -> Flux.empty())
                .blockLast(Duration.ofSeconds(10));
    }

    /** Whether a transcript segment reached the sessions route of {@code agentId}. */
    private boolean segmentsUnder(InMemoryStore store, String agentId) {
        return store.search(List.of("agents", agentId), 50, 0).stream()
                .anyMatch(SessionTranscriptStoreRoutingTest::isSegment);
    }

    private static void append(SessionTranscriptWriter writer, String agentId, String sessionId) {
        writer.appendMessages(
                RuntimeContext.builder().userId("user-1").sessionId(sessionId).build(),
                List.of(message("m1", "hello"), message("m2", "world")),
                agentId,
                sessionId);
    }

    /** Appends one message per id, so that two writers on one session still have something to flush. */
    private static void append(
            SessionTranscriptWriter writer,
            String agentId,
            String sessionId,
            String... messageIds) {
        List<Msg> messages = new ArrayList<>();
        for (String id : messageIds) {
            messages.add(message(id, "text-" + id));
        }
        writer.appendMessages(
                RuntimeContext.builder().userId("user-1").sessionId(sessionId).build(),
                messages,
                agentId,
                sessionId);
    }

    /**
     * Directories holding transcript segments below {@code root}, relative to it and with {@code /}
     * separators on every host. The directory is the key layout up to {@code events}.
     */
    private static List<String> segmentDirectories(Path root) throws Exception {
        try (var files = Files.walk(root)) {
            return files.filter(Files::isRegularFile)
                    .map(path -> root.relativize(path).toString().replace('\\', '/'))
                    .filter(SEGMENT.asMatchPredicate())
                    .map(path -> path.substring(0, path.lastIndexOf('/')))
                    .distinct()
                    .sorted()
                    .toList();
        }
    }

    /** The mirror upload is asynchronous; wait for it instead of racing the mirror executor. */
    private static void awaitMirror() throws InterruptedException {
        assertTrue(
                SessionTree.awaitMirrorQuiescence(10, TimeUnit.SECONDS),
                "mirror upload did not settle in time");
    }

    private boolean workspaceHas(String part) throws Exception {
        try (var files = Files.walk(workspace)) {
            return files.anyMatch(path -> workspace.relativize(path).toString().contains(part));
        }
    }

    @Test
    void segmentsHitTheSessionsRouteOfTheRoutingId() throws Exception {
        InMemoryStore store = new InMemoryStore();
        AbstractFilesystem composite = compositeWithSessionsRoute(store);
        try (WorkspaceManager wm = new WorkspaceManager(workspace, composite)) {
            ObjectStoreTranscriptStore transcriptStore =
                    ObjectStoreTranscriptStore.onSessionsRoute(composite);
            // The route was built with "agent-a", the caller passes a display name: only the
            // routing id can hit it.
            SessionTranscriptWriter writer =
                    new SessionTranscriptWriter(wm, transcriptStore, "default", "agent-a");
            append(writer, "agent-qa-display", "session-1");
        }

        awaitMirror();

        assertTrue(
                store.search(List.of("agents", "agent-a"), 50, 0).stream()
                        .anyMatch(item -> isSegment(item)),
                "segments must land in the store behind the sessions route");
        assertFalse(workspaceHas("events"), "segments must not stay on the default backend");
    }

    @Test
    void segmentsHitTheSessionsRouteOfTheCallersIdWhenNoRoutingIdIsGiven() throws Exception {
        InMemoryStore store = new InMemoryStore();
        AbstractFilesystem composite = compositeWithSessionsRoute(store);
        try (WorkspaceManager wm = new WorkspaceManager(workspace, composite)) {
            ObjectStoreTranscriptStore transcriptStore =
                    ObjectStoreTranscriptStore.onSessionsRoute(composite);
            SessionTranscriptWriter writer =
                    new SessionTranscriptWriter(wm, transcriptStore, "default");
            append(writer, "agent-a", "session-1");
        }

        awaitMirror();

        assertTrue(
                store.search(List.of("agents", "agent-a"), 50, 0).stream()
                        .anyMatch(item -> isSegment(item)),
                "segments must land in the store behind the sessions route");
        assertFalse(workspaceHas("events"), "segments must not stay on the default backend");
    }

    @Test
    void otherTranscriptStoresKeepTheTenantLayout() throws Exception {
        RecordingStore store = new RecordingStore();
        try (WorkspaceManager wm = new WorkspaceManager(workspace, null)) {
            SessionTranscriptWriter writer =
                    new SessionTranscriptWriter(wm, store, "tenant-x", "agent-a");
            append(writer, "agent-qa-display", "session-1");
        }

        awaitMirror();

        assertEquals(List.of("tenant-x/agent-qa-display/session-1"), store.segmentPrefixes);
    }

    @Test
    void aBlankRoutingId_fallsBackToTheCallersId() throws Exception {
        InMemoryStore store = new InMemoryStore();
        AbstractFilesystem composite = compositeWithSessionsRoute(store);
        try (WorkspaceManager wm = new WorkspaceManager(workspace, composite)) {
            ObjectStoreTranscriptStore transcriptStore =
                    ObjectStoreTranscriptStore.onSessionsRoute(composite);
            SessionTranscriptWriter writer =
                    new SessionTranscriptWriter(wm, transcriptStore, "default", "  ");
            append(writer, "agent-a", "session-1");
        }

        awaitMirror();

        assertTrue(
                segmentsUnder(store, "agent-a"),
                "a blank routing id is no routing id: the segments must be keyed on the caller's");
        assertFalse(workspaceHas("events"), "segments must not stay on the default backend");
    }

    @Test
    void aMiddlewareWithoutARoutingId_keysTheSegmentsOnTheAgentsName() throws Exception {
        InMemoryStore store = new InMemoryStore();
        AbstractFilesystem composite = compositeWithSessionsRoute(store, "agent-qa-display");
        try (WorkspaceManager wm = new WorkspaceManager(workspace, composite)) {
            TranscriptMiddleware middleware =
                    new TranscriptMiddleware(
                            wm, ObjectStoreTranscriptStore.onSessionsRoute(composite), "default");
            runTranscript(middleware, agentNamed("agent-qa-display"), "session-1");
        }

        awaitMirror();

        assertTrue(
                segmentsUnder(store, "agent-qa-display"),
                "without a routing id the segments must be keyed on the agent's name");
        assertFalse(workspaceHas("events"), "segments must not stay on the default backend");
    }

    @Test
    void aMiddlewareWithoutATranscriptStore_writesTheLocalSessionLogOnly() throws Exception {
        try (WorkspaceManager wm = new WorkspaceManager(workspace)) {
            runTranscript(
                    new TranscriptMiddleware(wm), agentNamed("agent-qa-display"), "session-1");
        }

        awaitMirror();

        assertTrue(
                workspaceHas("session-1.log.jsonl"),
                "without a transcript store the local session log is all that is written");
    }

    @Test
    void segmentsOfABuiltAgentReachTheSessionsRouteOfItsAgentId() throws Exception {
        InMemoryStore store = new InMemoryStore();
        var builder =
                HarnessAgent.builder()
                        .name("Agent QA Display")
                        .agentId("agent-qa")
                        .model(stubModel("done"))
                        .workspace(workspace)
                        .filesystem(new RemoteFilesystemSpec(store))
                        // Remote filesystems require a non-local session store.
                        .stateStore(
                                mock(
                                        AgentStateStore.class,
                                        delegatesTo(new InMemoryAgentStateStore())))
                        .disableMemoryHooks();
        try (var agent = builder.build()) {
            agent.call(
                            userMsg("hello"),
                            RuntimeContext.builder().userId("alice").sessionId("s-1").build())
                    .block();
        }

        awaitMirror();

        List<StoreItem> segments =
                store
                        .search(List.of("agents", "agent-qa", "users", "alice", "sessions"), 200, 0)
                        .stream()
                        .filter(item -> isSegment(item))
                        .toList();
        assertFalse(segments.isEmpty(), "segments must reach the store of the sessions route");
        assertTrue(
                store.search(List.of("agents", "Agent QA Display"), 200, 0).isEmpty(),
                "segments must not be keyed on the display name");
        assertFalse(workspaceHas("events"), "segments must not stay on the local disk");
    }

    /**
     * The segment directories below {@code root} with what precedes {@code from} removed, so that
     * the namespace of a backend does not have to be spelled out. What remains is the key layout.
     */
    private static List<String> segmentLayouts(Path root, String from) throws Exception {
        return segmentDirectories(root).stream()
                .map(dir -> dir.contains(from) ? dir.substring(dir.indexOf(from)) : dir)
                .toList();
    }

    @Test
    void aStoreSuppliedToTheBuilderKeepsItsPrefixAndTheTenantLayout() throws Exception {
        InMemoryStore store = new InMemoryStore();
        AbstractFilesystem composite = compositeWithSessionsRoute(store);
        try (WorkspaceManager wm = new WorkspaceManager(workspace, composite)) {
            // A store of the caller's own, with a prefix of its own, behind the same routes. Its
            // readers look for segments where they have always been, so the key must not change.
            ObjectStoreTranscriptStore supplied =
                    new ObjectStoreTranscriptStore(
                            composite, RuntimeContext.empty(), "tenants/acme");
            SessionTranscriptWriter writer =
                    new SessionTranscriptWriter(wm, supplied, "team-a", "agent-a");
            append(writer, "agent-a", "session-1");
        }

        awaitMirror();

        assertFalse(
                segmentsUnder(store, "agent-a"),
                "a supplied store must not be keyed on the sessions route");
        assertEquals(
                List.of("tenants/acme/team-a/agent-a/session-1/events"),
                segmentLayouts(workspace, "tenants/acme/"));
    }

    @Test
    void tenantsOfASuppliedStoreKeepSeparateNamespaces() throws Exception {
        AbstractFilesystem composite = compositeWithSessionsRoute(new InMemoryStore());
        try (WorkspaceManager wm = new WorkspaceManager(workspace, composite)) {
            // One store behind one prefix: the same agent and session for two tenants.
            ObjectStoreTranscriptStore supplied =
                    new ObjectStoreTranscriptStore(composite, RuntimeContext.empty(), "shared");
            append(
                    new SessionTranscriptWriter(wm, supplied, "team-a", "agent-a"),
                    "agent-a",
                    "session-1",
                    "m1");
            append(
                    new SessionTranscriptWriter(wm, supplied, "team-b", "agent-a"),
                    "agent-a",
                    "session-1",
                    "m2");
        }

        awaitMirror();

        assertEquals(
                List.of(
                        "shared/team-a/agent-a/session-1/events",
                        "shared/team-b/agent-a/session-1/events"),
                segmentLayouts(workspace, "shared/"),
                "the tenant must still separate transcripts of the same agent and session");
    }

    @Test
    void segmentsOfABuiltAgentWithASuppliedStoreKeepTheTenantLayout() throws Exception {
        InMemoryStore store = new InMemoryStore();
        var builder =
                HarnessAgent.builder()
                        .name("Agent QA Display")
                        .agentId("agent-qa")
                        .model(stubModel("done"))
                        .workspace(workspace)
                        .filesystem(new RemoteFilesystemSpec(store))
                        .transcriptStore(
                                new ObjectStoreTranscriptStore(new LocalFilesystem(backend)))
                        .transcriptTenant("team-a")
                        // Remote filesystems require a non-local session store.
                        .stateStore(
                                mock(
                                        AgentStateStore.class,
                                        delegatesTo(new InMemoryAgentStateStore())))
                        .disableMemoryHooks();
        try (var agent = builder.build()) {
            agent.call(
                            userMsg("hello"),
                            RuntimeContext.builder().userId("alice").sessionId("s-1").build())
                    .block();
        }

        awaitMirror();

        // The workspace filesystem uploads the segments, as it does for every object store; on
        // it, only a key under agents/{agentId}/sessions/ would reach the store of the route.
        assertFalse(
                store
                        .search(List.of("agents", "agent-qa", "users", "alice", "sessions"), 200, 0)
                        .stream()
                        .anyMatch(item -> isSegment(item)),
                "a supplied store must not be keyed on the sessions route");
        // The middleware runs on the inner agent, so the tenant layout is keyed on the agent's
        // name, as it was before the sessions route existed.
        assertEquals(
                List.of("team-a/Agent QA Display/s-1/events"),
                segmentLayouts(workspace, "team-a/"));
    }

    private HarnessAgent.Builder parentWithLocalChildren() {
        return HarnessAgent.builder()
                .name("parent")
                .model(stubModel("done"))
                .workspace(workspace)
                .disableMemoryHooks()
                .disableDynamicSubagents()
                .subagent(
                        SubagentDeclaration.builder()
                                .name("reviewer")
                                .description("Review")
                                .build());
    }

    private void runLocalChild(HarnessAgent.Builder builder, String name) {
        RuntimeContext rc =
                RuntimeContext.builder().userId("reader").sessionId("child-run").build();
        try (HarnessAgent parent = builder.build();
                HarnessAgent child =
                        (HarnessAgent)
                                parent.getSubagentAgentManager()
                                        .createAgentIfPresent(name, rc)
                                        .orElseThrow()) {
            child.call(userMsg("hello"), rc).block(Duration.ofSeconds(15));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"general-purpose", "reviewer"})
    void localChildInheritsDisabledTranscript(String child) throws Exception {
        runLocalChild(parentWithLocalChildren().disableTranscript(), child);
        awaitMirror();
        assertTrue(segmentDirectories(workspace).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"general-purpose", "reviewer"})
    void localChildKeepsDefaultTranscriptWhenUnconfigured(String child) throws Exception {
        runLocalChild(parentWithLocalChildren(), child);
        awaitMirror();
        assertFalse(segmentDirectories(workspace).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"general-purpose", "reviewer"})
    void localChildAppendsToConfiguredStoreWithInheritedTenant(String child) throws Exception {
        RecordingStore store = new RecordingStore();
        runLocalChild(
                parentWithLocalChildren().transcriptStore(store).transcriptTenant("team-a"), child);
        awaitMirror();
        String childName = "general-purpose".equals(child) ? "general-purpose-subagent" : child;
        assertEquals(List.of("team-a/" + childName + "/child-run"), store.segmentPrefixes);
        assertTrue(segmentDirectories(workspace).isEmpty());
    }

    /** Records the refs segments are appended under and keeps nothing. */
    private static final class RecordingStore implements TranscriptStore {
        private final List<String> segmentPrefixes = new ArrayList<>();

        @Override
        public String appendSegment(
                TranscriptRef ref, long seqStart, long seqEnd, String writerId, byte[] jsonl) {
            segmentPrefixes.add(ref.prefix());
            return ref.prefix() + "/events/" + seqStart + "-" + seqEnd + "-" + writerId;
        }

        @Override
        public List<SegmentInfo> listSegments(TranscriptRef ref) {
            return List.of();
        }

        @Override
        public InputStream readSegment(String segmentKey) {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public void delete(TranscriptRef ref) {}
    }
}
