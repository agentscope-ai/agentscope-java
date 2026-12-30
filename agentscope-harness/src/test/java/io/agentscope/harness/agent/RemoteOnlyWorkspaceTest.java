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
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.journal.WorkspaceThreadJournalStore;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.WorkspaceMode;
import io.agentscope.harness.agent.subagent.task.BackgroundTask;
import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

class RemoteOnlyWorkspaceTest {
    @TempDir Path directory;

    @Test
    void subagentTaskBarrierWorksWithoutAnInbox() {
        try (var agent = builder(new InMemoryStore(), new ArrayList<>()).build()) {
            var tool = agent.getToolkit().getTool("wait_async_results");
            var scoping = context("alice");
            assertEquals(
                    ToolResultState.SUCCESS,
                    tool.callAsync(
                                    ToolCallParam.builder()
                                            .runtimeContext(scoping)
                                            .input(Map.of("timeout_seconds", 1, "wait_all", true))
                                            .build())
                            .block()
                            .getState());
            assertEquals(
                    ToolResultState.ERROR,
                    tool.callAsync(
                                    ToolCallParam.builder()
                                            .runtimeContext(scoping)
                                            .input(Map.of("timeout_seconds", 1))
                                            .build())
                            .block()
                            .getState());
        }
    }

    @Test
    void rebuildRecoversFilesPersonaAndCommittedConversationWithoutLocalState() throws Exception {
        Path host = Files.createDirectory(directory.resolve("legacy"));
        Files.writeString(host.resolve("AGENTS.md"), "LOCAL_PERSONA");
        Path state = directory.resolve("state");
        String oldWorkspace = System.setProperty(HarnessAgent.WORKSPACE_PROPERTY, host.toString());
        String oldState = System.setProperty("agentscope.state.home", state.toString());
        try {
            var store = new InMemoryStore();
            var context = context("alice");
            try (var first = build(store, new ArrayList<>())) {
                var workspace = first.workspaceFor("alice", "thread");
                assertNull(workspace.getWorkspace());
                assertNull(first.getStateStore());
                assertEquals("", workspace.readAgentsMd(RuntimeContext.empty()));
                workspace.writeUtf8WorkspaceRelative(
                        RuntimeContext.empty(), "AGENTS.md", "REMOTE_PERSONA");
                workspace.writeUtf8WorkspaceRelative(
                        RuntimeContext.empty(), "notes/a.md", "shared");
                workspace.writeUtf8WorkspaceRelative(
                        RuntimeContext.empty(), "knowledge/info.md", "fact");
                first.call("first request", context).block(Duration.ofSeconds(15));
            }
            var prompts = new ArrayList<Msg>();
            try (var second = build(store, prompts)) {
                assertEquals(
                        "shared",
                        second.getWorkspaceManager()
                                .readManagedWorkspaceFileUtf8(context, "/notes/a.md"));
                assertEquals(
                        "",
                        second.getWorkspaceManager()
                                .readManagedWorkspaceFileUtf8(context("bob"), "notes/a.md"));
                second.call("second request", context).block(Duration.ofSeconds(15));
            }
            String prompt = prompts.stream().map(Msg::getTextContent).toList().toString();
            assertTrue(prompt.contains("REMOTE_PERSONA"), prompt);
            assertTrue(prompt.contains("first request"), prompt);
            assertTrue(prompt.contains("knowledge/info.md"), prompt);
            assertFalse(prompt.contains("LOCAL_PERSONA"), prompt);
            assertFalse(prompt.contains(host.toString()), prompt);
            assertFalse(Files.exists(state));
            assertFalse(Files.exists(host.resolve("notes")));
        } finally {
            restoreProperty(HarnessAgent.WORKSPACE_PROPERTY, oldWorkspace);
            restoreProperty("agentscope.state.home", oldState);
        }
    }

    @ParameterizedTest
    @CsvSource({
        "USER, true, false, false",
        "SESSION, false, false, false",
        "AGENT, true, true, false",
        "GLOBAL, true, true, true"
    })
    void ordinaryFilesFollowTheConfiguredScope(
            IsolationScope scope,
            boolean sameUserOtherSession,
            boolean otherUserSameSession,
            boolean otherAgent) {
        var spec = new RemoteFilesystemSpec(new InMemoryStore()).remoteOnly().isolationScope(scope);
        var fs = spec.toFilesystem(null, "remote", null);
        var other = spec.toFilesystem(null, "other-agent", null);
        var alice = context("alice");
        String file = "notes/one";
        var writer =
                switch (scope) {
                    case USER -> RuntimeContext.builder().userId("alice").build();
                    case SESSION -> alice;
                    case AGENT, GLOBAL -> RuntimeContext.empty();
                };
        assertTrue(fs.write(writer, file, "scoped note").isSuccess());
        assertEquals("scoped note", fs.read(alice, file, 0, 0).fileData().content());
        assertEquals(
                sameUserOtherSession,
                fs.exists(
                        RuntimeContext.builder().userId("alice").sessionId("other").build(), file));
        assertEquals(otherUserSameSession, fs.exists(context("bob"), file));
        assertEquals(otherAgent, other.exists(alice, file));
    }

    @ParameterizedTest
    @EnumSource(
            value = IsolationScope.class,
            names = {"AGENT", "GLOBAL"})
    void agentsWithTheSameUserAndSessionKeepSeparateTaskRecords(IsolationScope scope) {
        var store = new InMemoryStore();
        var spec = new RemoteFilesystemSpec(store).remoteOnly().isolationScope(scope);
        var rc = context("alice");
        String session = rc.getSessionId();
        try (var a =
                        builder(store, new ArrayList<>())
                                .agentId(" agent-a ")
                                .filesystem(spec)
                                .build();
                var b =
                        builder(store, new ArrayList<>())
                                .agentId("agent-b")
                                .filesystem(spec)
                                .build()) {
            var workspaceA = a.getWorkspaceManager();
            var workspaceB = b.getWorkspaceManager();
            workspaceA.writeTaskRecord(
                    rc, "agent-a", session, new TaskRecord("a", "worker", "agent-a", session, "a"));
            workspaceB.writeTaskRecord(
                    rc, "agent-b", session, new TaskRecord("b", "worker", "agent-b", session, "b"));

            assertEquals(
                    List.of("a"),
                    a.getTaskRepository().listTasks(rc, session, null).stream()
                            .map(BackgroundTask::getTaskId)
                            .toList());
            assertEquals(
                    List.of("b"),
                    b.getTaskRepository().listTasks(rc, session, null).stream()
                            .map(BackgroundTask::getTaskId)
                            .toList());
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = IsolationScope.class,
            names = {"AGENT", "GLOBAL"})
    void sharedFileScopesKeepSeparateTaskRecordsForEachUser(IsolationScope scope) {
        var store = new InMemoryStore();
        var spec = new RemoteFilesystemSpec(store).remoteOnly().isolationScope(scope);
        var callers =
                Map.of(
                        "alice-task", context("alice"),
                        "bob-task", context("bob"),
                        "anonymous-task", context(null),
                        "default-name-task", context("_default"));
        try (var workspace = new WorkspaceManager(null, spec.toFilesystem(null, "remote", null))) {
            callers.forEach(
                    (taskId, rc) ->
                            workspace.writeTaskRecord(
                                    rc,
                                    "remote",
                                    rc.getSessionId(),
                                    new TaskRecord(
                                            taskId, "worker", "remote", rc.getSessionId(), null)));
        }

        try (var restored = builder(store, new ArrayList<>()).filesystem(spec).build()) {
            var discovered = restored.getWorkspaceManager().listTaskRecordsForMaintenance("remote");
            assertEquals(callers.size(), discovered.size());
            callers.forEach(
                    (taskId, rc) -> {
                        assertEquals(
                                List.of(taskId),
                                restored
                                        .getTaskRepository()
                                        .listTasks(rc, rc.getSessionId(), null)
                                        .stream()
                                        .map(BackgroundTask::getTaskId)
                                        .toList());
                        assertEquals(
                                List.of(taskId),
                                discovered.stream()
                                        .filter(
                                                scoped ->
                                                        Objects.equals(
                                                                rc.getUserId(),
                                                                scoped.context().getUserId()))
                                        .map(scoped -> scoped.record().getTaskId())
                                        .toList());
                    });
        }
    }

    @Test
    void hybridUserTasksKeepSingleSegmentKeysWhenSwitchingToRemoteOnly() {
        var spec = new RemoteFilesystemSpec(new InMemoryStore());
        var rc = context("alice");
        // A valid hybrid session name, even though it looks like the encoded ID of "team/run".
        String digestName = "~a3e54ec8bc9edceb441278f7b64c1682efe0f0ffa49b40b296cf93efec6e83b2";
        try (var hybrid =
                new WorkspaceManager(directory, spec.toFilesystem(directory, "remote", null))) {
            for (String id : List.of("run:42", digestName, "team/run", "team\\run")) {
                // Seed the remote layer so the hybrid overlay never probes a native Windows path.
                assertTrue(
                        hybrid.getFilesystem()
                                .write(rc, "agents/remote/tasks/" + id + ".json", "{}")
                                .isSuccess());
                hybrid.writeTaskRecord(
                        rc, "remote", id, new TaskRecord("old", "worker", "remote", id, null));
            }
        }

        try (var remote =
                new WorkspaceManager(
                        null, spec.snapshot().remoteOnly().toFilesystem(null, "remote", null))) {
            assertEquals(
                    "run:42",
                    remote.readTaskRecord(rc, "remote", "run:42", "old")
                            .orElseThrow()
                            .getParentSessionId());
            for (String id : List.of("team/run", "team\\run")) {
                assertTrue(remote.listTaskRecords(rc, "remote", id).isEmpty());
                assertFalse(
                        remote.failOrphanedTask(rc, "remote", id, "old", Instant.now(), "lost"));
            }
            var discovered = remote.listTaskRecordsForMaintenance("remote");
            assertEquals(
                    List.of("run:42", digestName),
                    discovered.stream()
                            .map(task -> task.record().getParentSessionId())
                            .sorted()
                            .toList());
            assertTrue(
                    remote.failOrphanedTask(rc, "remote", "run:42", "old", Instant.now(), "lost"));
            assertTrue(remote.listTaskRecords(context("bob"), "remote", "run:42").isEmpty());

            // A pre-release encoded JSON file has the same name as a valid hybrid session.
            String ambiguous = "agents/remote/tasks/" + digestName + ".json";
            String legacy = "{\"old\":{\"taskId\":\"old\",\"parentSessionId\":\"team/run\"}}";
            remote.writeUtf8WorkspaceRelative(rc, ambiguous, legacy);
            assertTrue(remote.listTaskRecords(rc, "remote", digestName).isEmpty());
            remote.writeTaskRecord(
                    rc,
                    "remote",
                    digestName,
                    new TaskRecord("new", "worker", "remote", digestName, null));
            assertEquals(legacy, remote.readManagedWorkspaceFileUtf8(rc, ambiguous));
        }
        try (var hybrid =
                new WorkspaceManager(directory, spec.toFilesystem(directory, "remote", null))) {
            assertEquals(
                    TaskStatus.FAILED,
                    hybrid.readTaskRecord(rc, "remote", "run:42", "old").orElseThrow().getStatus());
        }
    }

    @ParameterizedTest
    @EnumSource(IsolationScope.class)
    void taskSessionIdsWithDifferentSeparatorsSurviveReloadAndMaintenance(IsolationScope scope) {
        var store = new InMemoryStore();
        var spec = new RemoteFilesystemSpec(store).remoteOnly().isolationScope(scope);
        var sessions =
                Map.of(
                        "backslash", "team\\run",
                        "slash", "team/run",
                        "encoded-looking", "~dGVhbVxydW4",
                        "plain", "thread-1.2");
        try (var workspace = new WorkspaceManager(null, spec.toFilesystem(null, "remote", null))) {
            sessions.forEach(
                    (taskId, sessionId) -> {
                        var rc =
                                RuntimeContext.builder()
                                        .userId("alice")
                                        .sessionId(sessionId)
                                        .build();
                        workspace.writeTaskRecord(
                                rc,
                                "remote",
                                sessionId,
                                new TaskRecord(taskId, "worker", "remote", sessionId, null));
                    });
        }

        try (var restored = new WorkspaceManager(null, spec.toFilesystem(null, "remote", null))) {
            var tasks = restored.listTaskRecordsForMaintenance("remote");
            assertAll(
                    () ->
                            sessions.forEach(
                                    (taskId, sessionId) -> {
                                        var rc =
                                                RuntimeContext.builder()
                                                        .userId("alice")
                                                        .sessionId(sessionId)
                                                        .build();
                                        assertEquals(
                                                List.of(taskId),
                                                restored
                                                        .listTaskRecords(rc, "remote", sessionId)
                                                        .stream()
                                                        .map(TaskRecord::getTaskId)
                                                        .toList(),
                                                sessionId);
                                    }),
                    () -> {
                        assertEquals(sessions.size(), tasks.size());
                        for (var scoped : tasks) {
                            var record = scoped.record();
                            String sessionId = record.getParentSessionId();
                            String taskId = record.getTaskId();
                            assertEquals(sessions.get(taskId), sessionId);
                            assertTrue(
                                    restored.failOrphanedTask(
                                            scoped.context(),
                                            "remote",
                                            sessionId,
                                            taskId,
                                            Instant.now(),
                                            "executor lost"));
                            assertEquals(
                                    TaskStatus.FAILED,
                                    restored.readTaskRecord(
                                                    scoped.context(), "remote", sessionId, taskId)
                                            .orElseThrow()
                                            .getStatus());
                        }
                    });
            var plain = RuntimeContext.builder().userId("alice").sessionId("thread-1.2").build();
            assertTrue(
                    restored.getFilesystem().exists(plain, "agents/remote/tasks/thread-1.2.json"));
        }
    }

    @ParameterizedTest
    @CsvSource({
        "USER, , thread",
        "USER, '  ', thread",
        "SESSION, , thread",
        "SESSION, '  ', thread",
        "SESSION, alice, ",
        "SESSION, alice, '  '"
    })
    void scopedRemoteWorkspaceRejectsMissingAndBlankIdentities(
            IsolationScope scope, String user, String session) {
        var fs =
                new RemoteFilesystemSpec(new InMemoryStore())
                        .remoteOnly()
                        .isolationScope(scope)
                        .toFilesystem(null, "remote", null);
        var invalid = RuntimeContext.builder().userId(user).sessionId(session).build();
        assertThrows(IllegalArgumentException.class, () -> fs.ls(invalid, "/"));
    }

    @Test
    void sessionScopedHarnessDoesNotFillInMissingSessionBeforeAdmission() {
        var store = new InMemoryStore();
        try (var agent =
                builder(store, new ArrayList<>())
                        .filesystem(
                                new RemoteFilesystemSpec(store)
                                        .remoteOnly()
                                        .isolationScope(IsolationScope.SESSION))
                        .build()) {
            var withoutSession = RuntimeContext.builder().userId("alice").build();
            assertThrows(
                    IllegalArgumentException.class,
                    () -> agent.call("no session", withoutSession).block(Duration.ofSeconds(15)));
        }
    }

    @Test
    void nestedAndUnsuffixedMountsKeepExistingRemoteKeys() {
        var store = new InMemoryStore();
        var old =
                new RemoteFilesystemSpec(store)
                        .addSharedPrefix("docs/private/")
                        .addSharedPrefix("prompts")
                        .toFilesystem(directory, "remote", rc -> List.of());
        var current =
                new RemoteFilesystemSpec(store)
                        .remoteOnly()
                        .addSharedPrefix("docs/private/")
                        .addSharedPrefix("prompts")
                        .toFilesystem(null, "remote", null);
        var context = context("alice");
        assertTrue(old.write(context, "docs/private/file", "nested").isSuccess());
        assertTrue(old.write(context, "prompts", "root").isSuccess());
        assertEquals(
                "nested", current.read(context, "docs/private/file", 0, 0).fileData().content());
        assertEquals("root", current.read(context, "prompts", 0, 0).fileData().content());
    }

    @ParameterizedTest
    @ValueSource(strings = {"general-purpose", "worker"})
    void hybridChildFactoriesKeepTheSpecFromParentBuild(String childName) {
        var store = new InMemoryStore();
        var spec = new RemoteFilesystemSpec(store);
        var rc = context("alice");
        var worker =
                SubagentDeclaration.builder()
                        .name("worker")
                        .description("Shares the workspace")
                        .workspaceMode(WorkspaceMode.SHARED)
                        .build();
        try (var parent =
                builder(store, new ArrayList<>())
                        .workspace(directory)
                        .filesystem(spec)
                        .subagent(worker)
                        .build()) {
            spec.remoteOnly();
            try (var child =
                    (HarnessAgent)
                            parent.getSubagentAgentManager(rc)
                                    .createAgentIfPresent(childName, rc)
                                    .orElseThrow()) {
                assertEquals(directory, child.getWorkspaceManager().getWorkspace());
            }
        }
    }

    @Test
    void childWorkspaceIsScopedByStableParentIdentity() {
        var store = new InMemoryStore();
        var context = context("alice");
        var firstParent = builder(store, new ArrayList<>()).agentId("parent-a");
        var otherParent = builder(store, new ArrayList<>()).agentId("parent-b");
        try (var first =
                        (HarnessAgent)
                                HarnessAgentBuilderSupport.buildGeneralPurposeFactory(
                                                firstParent, null, null)
                                        .create(context);
                var same =
                        (HarnessAgent)
                                HarnessAgentBuilderSupport.buildGeneralPurposeFactory(
                                                firstParent, null, null)
                                        .create(context);
                var other =
                        (HarnessAgent)
                                HarnessAgentBuilderSupport.buildGeneralPurposeFactory(
                                                otherParent, null, null)
                                        .create(context)) {
            assertTrue(
                    first.getWorkspaceManager()
                            .getFilesystem()
                            .write(context, "notes/child", "the note")
                            .isSuccess());
            assertTrue(same.getWorkspaceManager().getFilesystem().exists(context, "notes/child"));
            assertFalse(other.getWorkspaceManager().getFilesystem().exists(context, "notes/child"));
        }
    }

    @ParameterizedTest
    @CsvSource({"ISOLATED, false", "SHARED, true"})
    void declaredChildHonorsItsWorkspaceModeWhenParentUsesGlobal(
            WorkspaceMode mode, boolean shared) {
        var store = new InMemoryStore();
        var rc = context("alice");
        var declaration =
                SubagentDeclaration.builder()
                        .name("worker")
                        .description("Worker")
                        .workspaceMode(mode)
                        .build();
        try (var parent =
                        builder(store, new ArrayList<>())
                                .filesystem(
                                        new RemoteFilesystemSpec(store)
                                                .remoteOnly()
                                                .isolationScope(IsolationScope.GLOBAL))
                                .subagent(declaration)
                                .build();
                var child =
                        (HarnessAgent)
                                parent.getSubagentAgentManager(rc)
                                        .createAgentIfPresent("worker", rc)
                                        .orElseThrow()) {
            var parentFs = parent.getWorkspaceManager().getFilesystem();
            var childFs = child.getWorkspaceManager().getFilesystem();
            assertTrue(parentFs.write(rc, "notes/parent.md", "parent").isSuccess());
            assertEquals(shared, childFs.exists(rc, "notes/parent.md"));
            assertTrue(childFs.write(rc, "notes/child.md", "child").isSuccess());
            assertEquals(shared, parentFs.exists(rc, "notes/child.md"));
        }
    }

    @ParameterizedTest
    @CsvSource({"USER, true", "USER, false", "SESSION, true", "SESSION, false"})
    void sharedChildUsesParentFilesButKeepsItsOwnThread(
            IsolationScope scope, boolean generalPurpose) {
        var store = new InMemoryStore();
        var parentContext = context("alice");
        var childContext =
                RuntimeContext.builder().userId("alice").sessionId("child-session").build();
        var parentBuilder =
                builder(store, new ArrayList<>())
                        .filesystem(
                                new RemoteFilesystemSpec(store).remoteOnly().isolationScope(scope));
        var declaration =
                SubagentDeclaration.builder()
                        .name("shared-review")
                        .description("Shares the parent files")
                        .workspaceMode(WorkspaceMode.SHARED)
                        .build();
        var factory =
                generalPurpose
                        ? HarnessAgentBuilderSupport.buildGeneralPurposeFactory(
                                parentBuilder, null, null)
                        : HarnessAgentBuilderSupport.buildDeclaredFactory(
                                parentBuilder, declaration, null, null);

        try (var parent = parentBuilder.build();
                var child = (HarnessAgent) factory.create(parentContext)) {
            var parentFs = parent.getWorkspaceManager().getFilesystem();
            var childFs = child.getWorkspaceManager().getFilesystem();
            assertTrue(parentFs.write(parentContext, "notes/parent.md", "parent").isSuccess());
            var parentNote = childFs.read(childContext, "notes/parent.md", 0, 0);
            assertTrue(parentNote.isSuccess(), parentNote::error);
            assertEquals("parent", parentNote.fileData().content());
            assertTrue(childFs.write(childContext, "notes/child.md", "child").isSuccess());
            assertEquals(
                    "child",
                    parentFs.read(parentContext, "notes/child.md", 0, 0).fileData().content());
            assertFalse(parentFs.exists(context("bob"), "notes/child.md"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> childFs.exists(context("bob"), "notes/parent.md"));
            if (scope == IsolationScope.SESSION) {
                assertFalse(parentFs.exists(childContext, "notes/child.md"));
            }

            parent.call("parent turn", parentContext).block(Duration.ofSeconds(15));
            child.call("child turn", childContext).block(Duration.ofSeconds(15));
            var parentThreads = new WorkspaceThreadJournalStore(parentFs).list(parentContext);
            var childThreads = new WorkspaceThreadJournalStore(childFs).list(childContext);
            assertEquals(
                    List.of("thread"), parentThreads.stream().map(key -> key.sessionId()).toList());
            assertEquals(
                    List.of("child-session"),
                    childThreads.stream().map(key -> key.sessionId()).toList());
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = WorkspaceMode.class,
            names = {"SHARED", "ISOLATED"})
    void rebuiltDeclaredChildReopensItsFilesAndCommittedThread(WorkspaceMode mode) {
        var store = new InMemoryStore();
        var parentContext = context("alice");
        var childContext =
                RuntimeContext.builder().userId("alice").sessionId("child-session").build();
        var declaration =
                SubagentDeclaration.builder()
                        .name("worker")
                        .description("Worker with a persistent thread")
                        .workspaceMode(mode)
                        .build();
        java.util.function.Supplier<HarnessAgent> buildParent =
                () ->
                        builder(store, new ArrayList<>())
                                .filesystem(
                                        new RemoteFilesystemSpec(store)
                                                .remoteOnly()
                                                .isolationScope(IsolationScope.SESSION))
                                .subagent(declaration)
                                .build();
        String file = "notes/worker.md";
        try (var parent = buildParent.get();
                var child =
                        (HarnessAgent)
                                parent.getSubagentAgentManager(parentContext)
                                        .createAgentIfPresent("worker", parentContext)
                                        .orElseThrow()) {
            assertTrue(
                    child.getWorkspaceManager()
                            .getFilesystem()
                            .write(childContext, file, "worker note")
                            .isSuccess());
            child.call("previous child turn", childContext).block(Duration.ofSeconds(15));
        }
        try (var parent = buildParent.get();
                var child =
                        (HarnessAgent)
                                parent.getSubagentAgentManager(parentContext)
                                        .createAgentIfPresent("worker", parentContext)
                                        .orElseThrow()) {
            assertEquals(
                    "worker note",
                    child.getWorkspaceManager()
                            .getFilesystem()
                            .read(childContext, file, 0, 0)
                            .fileData()
                            .content());
            assertEquals(
                    mode == WorkspaceMode.SHARED,
                    parent.getWorkspaceManager().getFilesystem().exists(parentContext, file));
            assertTrue(
                    child.threadTranscript(childContext).messages().stream()
                            .anyMatch(msg -> "previous child turn".equals(msg.getTextContent())));
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = IsolationScope.class,
            names = {"USER", "SESSION"})
    void frozenSkillsStillLoadScopedWorkspaceSkillsWithoutCrossingTenants(IsolationScope scope) {
        var store = new InMemoryStore();
        var prompts = new ArrayList<Msg>();
        try (var agent =
                builder(store, prompts)
                        .filesystem(
                                new RemoteFilesystemSpec(store).remoteOnly().isolationScope(scope))
                        .disableDynamicSkills()
                        .build()) {
            var alice = context("alice");
            var bob = context("bob");
            var fs = agent.getWorkspaceManager().getFilesystem();
            assertTrue(
                    fs.write(
                                    alice,
                                    "skills/alice-skill/SKILL.md",
                                    "---\n"
                                            + "name: alice-skill\n"
                                            + "description: ALICE_SCOPED_SKILL\n"
                                            + "---\n"
                                            + "# Alice")
                            .isSuccess());
            assertTrue(
                    fs.write(
                                    bob,
                                    "skills/bob-skill/SKILL.md",
                                    "---\n"
                                            + "name: bob-skill\n"
                                            + "description: BOB_SCOPED_SKILL\n"
                                            + "---\n"
                                            + "# Bob")
                            .isSuccess());
            agent.call("hello", alice).block(Duration.ofSeconds(15));
            String alicePrompt = prompts.stream().map(Msg::getTextContent).toList().toString();
            assertTrue(alicePrompt.contains("ALICE_SCOPED_SKILL"));
            assertFalse(alicePrompt.contains("BOB_SCOPED_SKILL"));
            prompts.clear();
            agent.call("hello", bob).block(Duration.ofSeconds(15));
            String bobPrompt = prompts.stream().map(Msg::getTextContent).toList().toString();
            assertTrue(bobPrompt.contains("BOB_SCOPED_SKILL"));
            assertFalse(bobPrompt.contains("ALICE_SCOPED_SKILL"));

            prompts.clear();
            var secondAliceSession =
                    RuntimeContext.builder().userId("alice").sessionId("second-thread").build();
            agent.call("hello", secondAliceSession).block(Duration.ofSeconds(15));
            String secondAlicePrompt =
                    prompts.stream().map(Msg::getTextContent).toList().toString();
            assertEquals(
                    scope == IsolationScope.USER, secondAlicePrompt.contains("ALICE_SCOPED_SKILL"));
            assertFalse(secondAlicePrompt.contains("BOB_SCOPED_SKILL"));
        }
    }

    @Test
    void distinguishesEmptyMissingAndFailedReads() {
        var store =
                new InMemoryStore() {
                    @Override
                    public StoreItem get(List<String> namespace, String key) {
                        if (key.equals("/unavailable")) {
                            throw new IllegalStateException("store unavailable");
                        }
                        return super.get(namespace, key);
                    }
                };
        var context = context("alice");
        try (var agent = build(store, new ArrayList<>())) {
            var workspace = agent.getWorkspaceManager();
            var fs = workspace.getFilesystem();
            assertTrue(fs.write(context, "empty", "").isSuccess());
            assertTrue(fs.read(context, "empty", 0, 0).isSuccess());
            assertTrue(fs.read(context, "missing", 0, 0).isNotFound());
            assertEquals("", workspace.readManagedWorkspaceFileUtf8(context, "missing"));
            assertEquals(
                    "store unavailable",
                    assertThrows(
                                    IllegalStateException.class,
                                    () ->
                                            workspace.readManagedWorkspaceFileUtf8(
                                                    context, "unavailable"))
                            .getMessage());
            store.put(
                    List.of("agents", "remote", "users", "alice", "root"),
                    "/AGENTS.md",
                    Map.of("unexpected", "invalid file envelope"));
            assertThrows(IllegalStateException.class, () -> workspace.readAgentsMd(context));
        }
    }

    @Test
    void boundTaskWritersMergeConflictsAndRegisterTheirMaintenanceScope() throws Exception {
        var reads = new AtomicInteger();
        var bothRead = new CyclicBarrier(2);
        var store =
                new InMemoryStore() {
                    @Override
                    public StoreItem get(List<String> namespace, String key) {
                        var item = super.get(namespace, key);
                        if ("/thread.json".equals(key) && reads.incrementAndGet() <= 2) {
                            try {
                                bothRead.await(10, TimeUnit.SECONDS);
                            } catch (Exception e) {
                                throw new AssertionError(e);
                            }
                        }
                        return item;
                    }
                };
        var caller = context("other");
        var alice = context("alice");
        var pool = Executors.newFixedThreadPool(2);
        try (var first = build(store, new ArrayList<>());
                var second = build(store, new ArrayList<>())) {
            var left = first.workspaceFor("alice", "thread");
            var right = second.workspaceFor("alice", "thread");
            var one =
                    pool.submit(
                            () ->
                                    left.writeTaskRecord(
                                            caller,
                                            "remote",
                                            "thread",
                                            new TaskRecord(
                                                    "one", "worker", "remote", "thread", null)));
            var two =
                    pool.submit(
                            () ->
                                    right.writeTaskRecord(
                                            caller,
                                            "remote",
                                            "thread",
                                            new TaskRecord(
                                                    "two", "worker", "remote", "thread", null)));
            one.get(15, TimeUnit.SECONDS);
            two.get(15, TimeUnit.SECONDS);
            assertTrue(reads.get() >= 2);
            assertEquals(
                    first.getWorkspaceManager().taskStorageNamespace(alice, "remote", "thread"),
                    left.taskStorageNamespace(caller, "remote", "thread"));
        } finally {
            pool.shutdownNow();
        }
        try (var restored = build(store, new ArrayList<>())) {
            var manager = restored.getWorkspaceManager();
            var records = manager.listTaskRecordsForMaintenance("remote");
            assertEquals(
                    List.of("one", "two"),
                    records.stream().map(scoped -> scoped.record().getTaskId()).sorted().toList());
            assertTrue(
                    records.stream()
                            .allMatch(scoped -> "alice".equals(scoped.context().getUserId())));
            assertTrue(
                    restored.workspaceFor("other", "thread")
                            .listTaskRecordsForMaintenance("remote")
                            .isEmpty());
        }
    }

    @Test
    void concurrentReplicasAppendToTheSameLegacyLedgerWithoutLosingData() throws Exception {
        var writers = new CyclicBarrier(2);
        var store =
                new InMemoryStore() {
                    @Override
                    public boolean putIfVersion(
                            List<String> namespace,
                            String key,
                            Map<String, Object> value,
                            long expected) {
                        if (key.equals("ledger.md") && expected == 1L) {
                            try {
                                writers.await(10, TimeUnit.SECONDS);
                            } catch (Exception e) {
                                throw new IllegalStateException(e);
                            }
                        }
                        return super.putIfVersion(namespace, key, value, expected);
                    }
                };
        var namespace = List.of("agents", "remote", "users", "alice", "memory");
        store.put(namespace, "ledger.md", Map.of("content", "base:", "encoding", "utf-8"));
        var executor = Executors.newFixedThreadPool(2);
        try (var first = build(store, new ArrayList<>());
                var second = build(store, new ArrayList<>())) {
            var a =
                    executor.submit(
                            () ->
                                    first.workspaceFor("alice", "thread")
                                            .appendMemoryFileUtf8(
                                                    RuntimeContext.empty(),
                                                    "memory/ledger.md",
                                                    "A;"));
            var b =
                    executor.submit(
                            () ->
                                    second.workspaceFor("alice", "other")
                                            .appendMemoryFileUtf8(
                                                    RuntimeContext.empty(),
                                                    "memory/ledger.md",
                                                    "B;"));
            a.get(15, TimeUnit.SECONDS);
            b.get(15, TimeUnit.SECONDS);
            var content =
                    second.getWorkspaceManager()
                            .readMemoryFileUtf8(context("alice"), "memory/ledger.md");
            assertTrue(List.of("base:A;B;", "base:B;A;").contains(content), content);
            assertNull(store.get(namespace, "/ledger.md"));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void unsupportedRemoteOnlyConfigurationsFailAtBuildTime() {
        var store = new InMemoryStore();
        assertThrows(
                IllegalStateException.class,
                () -> builder(store, new ArrayList<>()).workspace(directory).build());
        assertThrows(
                IllegalStateException.class,
                () -> builder(store, new ArrayList<>()).journalEnabled(false).build());
        assertThrows(
                IllegalStateException.class,
                () ->
                        builder(store, new ArrayList<>())
                                .stateStore(
                                        org.mockito.Mockito.mock(
                                                io.agentscope.core.state.AgentStateStore.class))
                                .journalEnabled(false)
                                .build());
        assertThrows(
                IllegalStateException.class,
                () ->
                        builder(store, new ArrayList<>())
                                .asyncToolTimeout(Duration.ofSeconds(1))
                                .build());
        assertThrows(
                IllegalStateException.class,
                () ->
                        builder(store, new ArrayList<>())
                                .threadJournalStore(
                                        new WorkspaceThreadJournalStore(
                                                new LocalFilesystem(directory)))
                                .build());
    }

    @Test
    void gatewayDoesNotExposeARemoteOnlyAgent() {
        try (var agent = build(new InMemoryStore(), new ArrayList<>())) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> agent.gateway().exposeSubagent("worker", "thread", agent, null));
        }
    }

    @Test
    void gatewayCannotRebuildARemoteOnlyAgentFromAnOldHandle() {
        try (var agent = build(new InMemoryStore(), new ArrayList<>())) {
            var registry = new io.agentscope.harness.agent.gateway.InMemorySubagentRegistry();
            registry.register(
                    new io.agentscope.harness.agent.gateway.SubagentRecord(
                            "old",
                            "worker",
                            "thread",
                            "alice",
                            null,
                            java.time.Instant.now(),
                            null));
            var gateway = agent.gateway();
            gateway.setSubagentRegistry(registry);
            gateway.setSubagentMaterializer((id, context) -> java.util.Optional.of(agent));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> gateway.runSubagent("old", List.of()).block(Duration.ofSeconds(2)));
        }
    }

    @Test
    void legacyNullIndexConstructorDoesNotCreateAnIndex() {
        try (var workspace =
                new WorkspaceManager(directory, new LocalFilesystem(directory), null)) {
            assertNull(workspace.getIndex());
            assertFalse(Files.exists(directory.resolve(".index")));
        }
    }

    private static HarnessAgent build(InMemoryStore store, List<Msg> prompts) {
        return builder(store, prompts).build();
    }

    private static HarnessAgent.Builder builder(InMemoryStore store, List<Msg> prompts) {
        return HarnessAgent.builder()
                .name("remote")
                .agentId("remote")
                .filesystem(new RemoteFilesystemSpec(store).remoteOnly())
                .disableWebTools()
                .model(
                        new Model() {
                            @Override
                            public String getModelName() {
                                return "fixed";
                            }

                            @Override
                            public Flux<ChatResponse> stream(
                                    List<Msg> messages,
                                    List<ToolSchema> tools,
                                    GenerateOptions options) {
                                prompts.addAll(messages);
                                return Flux.just(
                                        ChatResponse.builder()
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("done")
                                                                        .build()))
                                                .build());
                            }
                        });
    }

    private static RuntimeContext context(String userId) {
        return RuntimeContext.builder().userId(userId).sessionId("thread").build();
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
