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
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.example.support.InMemorySandboxFilesystemSpec;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.journal.WorkspaceThreadJournalStore;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.WorkspaceMode;
import io.agentscope.harness.agent.testing.HarnessQuiescence;
import io.agentscope.harness.agent.tool.ThreadHistoryTool;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

@HarnessQuiescence
class HarnessSandboxJournalTest {
    private static final RuntimeContext ALICE =
            RuntimeContext.builder().userId("alice").sessionId("session").build();
    private static final RuntimeContext BOB =
            RuntimeContext.builder().userId("bob").sessionId("session").build();

    @TempDir Path directory;

    @Test
    void defaultsToHostJournalAndReopensItWithTheSameIdentity() {
        Path workspace = directory.resolve("workspace");
        HarnessAgent first = builder(workspace).disableSubagents().build();
        call(first, ALICE, "first");
        assertTrue(Files.isDirectory(workspace.resolve("alice/.agentscope-runtime")));

        HarnessAgent reopened =
                builder(workspace)
                        .disableSubagents()
                        .filesystemRoute(
                                "memory/", new LocalFilesystem(directory.resolve("memory")))
                        .build();
        assertEquals(List.of("first"), userMessages(reopened, ALICE));
        assertEquals(List.of(), userMessages(reopened, BOB));
        call(reopened, ALICE, "second");
        assertEquals(List.of("first", "second"), userMessages(reopened, ALICE));
    }

    @Test
    void usesSharedStorageAcrossSandboxAgentsWithDifferentHostWorkspaces() {
        var shared = sharedStore();
        Path workspaceA = directory.resolve("replica-a");
        Path workspaceB = directory.resolve("replica-b");
        HarnessAgent first =
                builder(workspaceA).disableSubagents().distributedStore(shared).build();
        call(first, ALICE, "from A");

        HarnessAgent second =
                builder(workspaceB).disableSubagents().distributedStore(shared).build();
        assertEquals(List.of("from A"), userMessages(second, ALICE));
        assertEquals(List.of(), userMessages(second, BOB));
        call(second, ALICE, "from B");
        assertEquals(List.of("from A", "from B"), userMessages(first, ALICE));
        assertFalse(Files.exists(workspaceA.resolve("alice/.agentscope-runtime")));
        assertFalse(Files.exists(workspaceB.resolve("alice/.agentscope-runtime")));
    }

    @Test
    void sharedUserScopeKeepsAnonymousSessionDiscoveryIsolated() {
        HarnessAgent agent =
                builder(directory.resolve("workspace"))
                        .disableSubagents()
                        .distributedStore(sharedStore())
                        .build();
        RuntimeContext first = RuntimeContext.builder().sessionId("anonymous-first").build();
        RuntimeContext second = RuntimeContext.builder().sessionId("anonymous-second").build();
        call(agent, first, "anonymous turn");

        var journalStore = new WorkspaceThreadJournalStore(agent.getWorkspaceManager());
        assertEquals(List.of(agent.threadKey(first)), journalStore.list(first));
        assertEquals(List.of(), journalStore.list(second));
    }

    @Test
    void blankUserIdCanDiscoverTheSameAnonymousThreadItWrites() {
        HarnessAgent agent =
                builder(directory.resolve("workspace"))
                        .disableSubagents()
                        .distributedStore(sharedStore())
                        .build();
        RuntimeContext blankUser =
                RuntimeContext.builder().userId("  ").sessionId("anonymous-session").build();
        call(agent, blankUser, "anonymous turn");

        var journalStore = new WorkspaceThreadJournalStore(agent.getWorkspaceManager());
        assertEquals(List.of(agent.threadKey(blankUser)), journalStore.list(blankUser));
        var list = new ThreadHistoryTool(journalStore).threadList(blankUser, agent.getName());
        assertTrue(
                list.getOutput().stream()
                        .filter(TextBlock.class::isInstance)
                        .map(TextBlock.class::cast)
                        .anyMatch(block -> block.getText().contains("anonymous-session")));
    }

    @Test
    void isolatedSubagentJournalFollowsItsParentAcrossHosts() {
        var shared = sharedStore();
        var worker =
                SubagentDeclaration.builder()
                        .name("journal-worker")
                        .description("Journal worker")
                        .workspaceMode(WorkspaceMode.ISOLATED)
                        .build();
        HarnessAgent first =
                distributedWorker(directory.resolve("replica-a"), "parent", shared, worker);
        call(first, ALICE, "child from A");
        HarnessAgent second =
                distributedWorker(directory.resolve("replica-b"), "parent", shared, worker);
        assertEquals(List.of("child from A"), userMessages(second, ALICE));
        HarnessAgent unrelated =
                distributedWorker(directory.resolve("other"), "other-parent", shared, worker);
        assertEquals(List.of(), userMessages(unrelated, ALICE));
    }

    @Test
    void rebuildingParentDoesNotMoveExistingDynamicChildJournal() throws Exception {
        Path firstWorkspace = directory.resolve("first");
        Path nextWorkspace = directory.resolve("next");
        createDynamicWorker(firstWorkspace);
        createDynamicWorker(nextWorkspace);
        var reusable =
                builder(firstWorkspace).agentId("first-parent").distributedStore(sharedStore());
        try (var first = reusable.build();
                var child = dynamicWorker(first)) {
            call(child, ALICE, "original child turn");
            try (var next =
                            reusable.workspace(nextWorkspace)
                                    .agentId("next-parent")
                                    .distributedStore(sharedStore())
                                    .build();
                    var nextChild = dynamicWorker(next);
                    var firstChild = dynamicWorker(first)) {
                assertEquals(List.of(), userMessages(nextChild, ALICE));
                assertEquals(List.of("original child turn"), userMessages(firstChild, ALICE));
            }
        }
    }

    private static HarnessAgent dynamicWorker(HarnessAgent parent) {
        return (HarnessAgent) parent.getSubagentAgentManager(ALICE).createAgent("worker", ALICE);
    }

    private static void createDynamicWorker(Path workspace) throws Exception {
        Path declarations = Files.createDirectories(workspace.resolve("subagents"));
        Files.writeString(
                declarations.resolve("worker.md"),
                "---\ndescription: A test worker\n---\nHelp with tests.");
    }

    @Test
    void preservesExistingJournalRouteAndExplicitStorePrecedence() {
        Path workspace = directory.resolve("workspace");
        var route = new LocalFilesystem(directory.resolve("routed"));
        var explicit =
                new WorkspaceThreadJournalStore(new LocalFilesystem(directory.resolve("explicit")));
        HarnessAgent routed =
                builder(workspace).disableSubagents().filesystemRoute("/agents/", route).build();
        call(routed, ALICE, "routed");
        var routeStore = new WorkspaceThreadJournalStore(route);
        assertTrue(routeStore.list(ALICE).contains(routed.threadKey(ALICE)));
        assertFalse(Files.exists(workspace.resolve("alice/.agentscope-runtime")));

        HarnessAgent overridden =
                builder(workspace)
                        .disableSubagents()
                        .filesystemRoute("/agents/", route)
                        .threadJournalStore(explicit)
                        .build();
        assertEquals(List.of(), userMessages(overridden, ALICE));
        call(overridden, ALICE, "explicit");
        assertTrue(explicit.list(ALICE).contains(overridden.threadKey(ALICE)));
        assertEquals(List.of("routed"), userMessages(routed, ALICE));
        assertEquals(List.of("explicit"), userMessages(overridden, ALICE));
    }

    private static DistributedStore sharedStore() {
        return DistributedStore.builder()
                .agentStateStore(new InMemoryAgentStateStore())
                .baseStore(new InMemoryStore())
                .build();
    }

    private static HarnessAgent distributedWorker(
            Path workspace, String parent, DistributedStore shared, SubagentDeclaration worker) {
        HarnessAgent parentAgent =
                builder(workspace)
                        .name(parent)
                        .distributedStore(shared)
                        .disableDynamicSubagents()
                        .subagent(worker)
                        .build();
        return (HarnessAgent)
                parentAgent.getSubagentAgentManager().createAgent(worker.getName(), ALICE);
    }

    private static HarnessAgent.Builder builder(Path workspace) {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("sandbox-journal-test");
        var response =
                new ChatResponse(
                        "stub-id",
                        List.of(TextBlock.builder().text("done").build()),
                        null,
                        Map.of(),
                        "stop");
        when(model.stream(anyList(), any(), any())).thenReturn(Flux.just(response));
        return HarnessAgent.builder()
                .name("sandbox-journal-test")
                .model(model)
                .workspace(workspace.toString())
                .filesystem(new InMemorySandboxFilesystemSpec())
                .stateStore(new InMemoryAgentStateStore());
    }

    private static void call(HarnessAgent agent, RuntimeContext context, String text) {
        Msg input = Msg.builder().role(MsgRole.USER).textContent(text).build();
        // These agents intentionally exercise the default on-host journal, whose SQLite
        // storage is slow on windows-latest (journal-backed turns took 6-38s there during
        // the 2026-12-08 sweep). #5031 hit the 10s deadline on windows-latest at 11.50s
        // (2026-12-18); 30s is the established deflake tier. Injecting an in-memory
        // journal would erase the behavior under test, so the deadline is the fix.
        assertEquals(
                "done", agent.call(input, context).block(Duration.ofSeconds(30)).getTextContent());
    }

    private static List<String> userMessages(HarnessAgent agent, RuntimeContext context) {
        return agent.threadTranscript(context).messages().stream()
                .filter(message -> message.getRole() == MsgRole.USER)
                .map(Msg::getTextContent)
                .toList();
    }
}
