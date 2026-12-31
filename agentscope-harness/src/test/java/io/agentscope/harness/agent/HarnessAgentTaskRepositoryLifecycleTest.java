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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.middleware.DynamicSubagentsMiddleware;
import io.agentscope.harness.agent.middleware.SubagentsMiddleware;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.task.BackgroundTask;
import io.agentscope.harness.agent.subagent.task.TaskRepository;
import io.agentscope.harness.agent.subagent.task.TaskRunSpec;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import io.agentscope.harness.agent.subagent.task.WorkspaceTaskRepository;
import io.agentscope.harness.agent.tool.AgentSpawnTool;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

/**
 * Lifecycle tests for {@link TaskRepository} ownership in {@link HarnessAgent#close()}.
 */
@Timeout(30)
class HarnessAgentTaskRepositoryLifecycleTest {

    @TempDir Path workspace;

    private static final Model STUB_MODEL =
            new Model() {
                @Override
                public String getModelName() {
                    return "local-test";
                }

                @Override
                public Flux<ChatResponse> stream(
                        List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                    return Flux.just(
                            new ChatResponse(
                                    "test",
                                    List.of(TextBlock.builder().text("worker-done").build()),
                                    null,
                                    Map.of(),
                                    "stop"));
                }
            };

    private HarnessAgent.Builder baseBuilder(boolean dynamicSubagents) {
        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .name("lifecycle-agent")
                        .agentId("lifecycle-agent")
                        .model(STUB_MODEL)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .stateStore(new InMemoryAgentStateStore())
                        .disableMemoryHooks()
                        .disableDefaultWorkspaceSkills();
        if (!dynamicSubagents) {
            builder.disableDynamicSubagents();
        }
        return builder;
    }

    private static DistributedStore distributedStoreWith(TaskRepository taskRepository) {
        return DistributedStore.builder()
                .agentStateStore(new InMemoryAgentStateStore())
                .baseStore(new InMemoryStore())
                .taskRepository(taskRepository)
                .build();
    }

    private static AgentSpawnTool findSpawnTool(HarnessAgent agent) {
        for (Object middleware : agent.getDelegate().getMiddlewares()) {
            List<Object> tools = List.of();
            if (middleware instanceof SubagentsMiddleware sm) {
                tools = sm.getTools();
            } else if (middleware instanceof DynamicSubagentsMiddleware dsm) {
                tools = dsm.getTools();
            }
            for (Object tool : tools) {
                if (tool instanceof AgentSpawnTool spawnTool) {
                    return spawnTool;
                }
            }
        }
        throw new AssertionError("AgentSpawnTool not registered on HarnessAgent");
    }

    @ParameterizedTest
    @CsvSource({"true,false", "true,true", "false,false", "false,true"})
    void closingBorrowerPreservesSharedRepositoryForEndToEndSubagentSpawn(
            boolean dynamicSubagents, boolean viaStore) throws Exception {
        WorkspaceManager sharedWs = new WorkspaceManager(workspace.resolve("shared"));
        WorkspaceTaskRepository sharedRepo = spy(new WorkspaceTaskRepository(sharedWs, "parent"));
        try {
            DistributedStore store = viaStore ? distributedStoreWith(sharedRepo) : null;
            SubagentDeclaration workerDecl =
                    SubagentDeclaration.builder().name("worker").description("worker").build();
            HarnessAgent.Builder builderA =
                    baseBuilder(dynamicSubagents)
                            .workspace(workspace.resolve("agent-a"))
                            .abstractFilesystem(new LocalFilesystem(workspace.resolve("agent-a")))
                            .subagentFactory(
                                    workerDecl,
                                    rc ->
                                            ReActAgent.builder()
                                                    .name("worker")
                                                    .model(STUB_MODEL)
                                                    .stateStore(new InMemoryAgentStateStore())
                                                    .build());
            HarnessAgent.Builder builderB =
                    baseBuilder(dynamicSubagents)
                            .workspace(workspace.resolve("agent-b"))
                            .abstractFilesystem(new LocalFilesystem(workspace.resolve("agent-b")))
                            .subagentFactory(
                                    workerDecl,
                                    rc ->
                                            ReActAgent.builder()
                                                    .name("worker")
                                                    .model(STUB_MODEL)
                                                    .stateStore(new InMemoryAgentStateStore())
                                                    .build());
            if (viaStore) {
                builderA.distributedStore(store);
                builderB.distributedStore(store);
            } else {
                builderA.taskRepository(sharedRepo);
                builderB.taskRepository(sharedRepo);
            }

            try (HarnessAgent first = builderA.build();
                    HarnessAgent second = builderB.build()) {
                assertSame(sharedRepo, first.getTaskRepository());
                assertSame(sharedRepo, second.getTaskRepository());

                CountDownLatch callbackFired = new CountDownLatch(1);
                sharedRepo.setCompletionCallback(
                        (rc, id, child, session, result) -> callbackFired.countDown());

                first.close();
                verify(sharedRepo, never()).shutdown();

                RuntimeContext rc =
                        RuntimeContext.builder().userId("alice").sessionId("sess-shared").build();
                var spawnResult =
                        findSpawnTool(second)
                                .agentSpawn(rc, null, "worker", "run task", false, null, 0, null)
                                .block(Duration.ofSeconds(10));
                assertEquals(ToolResultState.SUCCESS, spawnResult.getState());

                BackgroundTask task =
                        sharedRepo.listTasks(rc, "sess-shared", null).iterator().next();
                assertTrue(task.waitForCompletion(5_000));
                assertEquals("worker-done", task.getResult());
                assertTrue(callbackFired.await(5, TimeUnit.SECONDS));
                assertEquals(
                        TaskStatus.COMPLETED,
                        sharedWs.readTaskRecord(rc, "parent", "sess-shared", task.getTaskId())
                                .orElseThrow()
                                .getStatus());
            }
            verify(sharedRepo, never()).shutdown();
        } finally {
            sharedRepo.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void explicitTaskRepositoryTakesPrecedenceOverStoreAndNeitherIsShutDown(
            boolean dynamicSubagents) {
        WorkspaceTaskRepository explicitRepo =
                spy(
                        new WorkspaceTaskRepository(
                                new WorkspaceManager(workspace.resolve("explicit")), "explicit"));
        WorkspaceTaskRepository storeRepo = null;
        try {
            storeRepo =
                    spy(
                            new WorkspaceTaskRepository(
                                    new WorkspaceManager(workspace.resolve("store")), "store"));
            try (HarnessAgent agent =
                    baseBuilder(dynamicSubagents)
                            .taskRepository(explicitRepo)
                            .distributedStore(distributedStoreWith(storeRepo))
                            .build()) {
                assertSame(explicitRepo, agent.getTaskRepository());
            }
            verify(explicitRepo, never()).shutdown();
            verify(storeRepo, never()).shutdown();
        } finally {
            try {
                explicitRepo.shutdown();
            } finally {
                if (storeRepo != null) {
                    storeRepo.shutdown();
                }
            }
        }
    }

    @Test
    void closingAgentWithExternalExecutorWorkspaceTaskRepositoryDoesNotShutDownRepository()
            throws Exception {
        ExecutorService externalExecutor = Executors.newSingleThreadExecutor();
        WorkspaceTaskRepository sharedRepo = null;
        try {
            sharedRepo =
                    spy(
                            new WorkspaceTaskRepository(
                                    new WorkspaceManager(workspace.resolve("ext-exec")),
                                    "ext-exec",
                                    externalExecutor));
            try (HarnessAgent agent = baseBuilder(false).taskRepository(sharedRepo).build()) {
                assertSame(sharedRepo, agent.getTaskRepository());
            }
            verify(sharedRepo, never()).shutdown();
            assertFalse(externalExecutor.isShutdown());
        } finally {
            try {
                if (sharedRepo != null) {
                    sharedRepo.shutdown();
                }
            } finally {
                externalExecutor.shutdownNow();
                externalExecutor.awaitTermination(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void closingIdleBorrowerDoesNotBlockOnSiblingBorrowersRunningTask() throws Exception {
        WorkspaceTaskRepository sharedRepo =
                new WorkspaceTaskRepository(
                        new WorkspaceManager(workspace.resolve("idle-close")), "shared");
        CompletableFuture<String> completion = new CompletableFuture<>();
        ExecutorService closer = Executors.newSingleThreadExecutor();
        try (HarnessAgent idleBorrower = baseBuilder(false).taskRepository(sharedRepo).build()) {
            CountDownLatch entered = new CountDownLatch(1);
            BackgroundTask task =
                    sharedRepo.putTask(
                            RuntimeContext.empty(),
                            "sibling-task",
                            "general-purpose",
                            "sess-sibling",
                            new TaskRunSpec.LocalTaskRunSpec(
                                    () -> {
                                        entered.countDown();
                                        return completion.join();
                                    }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            closer.submit(idleBorrower::close).get(5, TimeUnit.SECONDS);
            assertEquals(TaskStatus.RUNNING, task.getTaskStatus());

            completion.complete("sibling-finished");
            assertTrue(task.waitForCompletion(5_000));
            assertEquals("sibling-finished", task.getResult());
        } finally {
            completion.complete("cleanup");
            try {
                closer.shutdownNow();
                closer.awaitTermination(5, TimeUnit.SECONDS);
            } finally {
                sharedRepo.shutdown();
            }
        }
    }

    @Test
    void reusedBuilderWithSharedTaskRepositorySurvivesClosingPreviousInstance() throws Exception {
        WorkspaceTaskRepository sharedRepo =
                new WorkspaceTaskRepository(new WorkspaceManager(workspace), "reused-agent");
        HarnessAgent.Builder builder = baseBuilder(true).taskRepository(sharedRepo);
        try {
            try (HarnessAgent first = builder.build()) {
                assertSame(sharedRepo, first.getTaskRepository());
            }
            try (HarnessAgent second = builder.build()) {
                assertSame(sharedRepo, second.getTaskRepository());
                RuntimeContext rc =
                        RuntimeContext.builder().userId("bob").sessionId("sess-reuse").build();
                BackgroundTask task =
                        second.getTaskRepository()
                                .putTask(
                                        rc,
                                        "task-second-instance",
                                        "general-purpose",
                                        "sess-reuse",
                                        new TaskRunSpec.LocalTaskRunSpec(() -> "reused-ok"));
                assertTrue(task.waitForCompletion(5_000));
                assertEquals("reused-ok", task.getResult());
            }
        } finally {
            sharedRepo.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void closingAgentShutsDownDefaultOwnedTaskRepositoryOnly(boolean dynamicSubagents)
            throws Exception {
        DistributedStore storeWithoutRepo = distributedStoreWith(null);
        HarnessAgent.Builder builder =
                baseBuilder(dynamicSubagents).distributedStore(storeWithoutRepo);
        try (HarnessAgent first = builder.build();
                HarnessAgent second = builder.build()) {
            TaskRepository firstRepo = first.getTaskRepository();
            TaskRepository secondRepo = second.getTaskRepository();
            assertInstanceOf(WorkspaceTaskRepository.class, firstRepo);
            assertInstanceOf(WorkspaceTaskRepository.class, secondRepo);
            assertNotSame(firstRepo, secondRepo);

            first.close();

            RuntimeContext rc =
                    RuntimeContext.builder().userId("alice").sessionId("sess-owned").build();
            assertThrows(
                    RejectedExecutionException.class,
                    () ->
                            firstRepo.putTask(
                                    rc,
                                    "task-on-closed-owned",
                                    "general-purpose",
                                    "sess-owned",
                                    new TaskRunSpec.LocalTaskRunSpec(() -> "unreachable")));

            BackgroundTask liveTask =
                    secondRepo.putTask(
                            rc,
                            "task-on-live-sibling",
                            "general-purpose",
                            "sess-owned",
                            new TaskRunSpec.LocalTaskRunSpec(() -> "sibling-alive"));
            assertTrue(liveTask.waitForCompletion(5_000));
            assertEquals("sibling-alive", liveTask.getResult());
        }
    }

    @Test
    void borrowingDefaultRepositoryFromAnotherAgentDoesNotTransferOwnership() throws Exception {
        TaskRepository ownerRepo;
        try (HarnessAgent owner = baseBuilder(true).build()) {
            ownerRepo = owner.getTaskRepository();
            assertInstanceOf(WorkspaceTaskRepository.class, ownerRepo);
            try (HarnessAgent borrower = baseBuilder(true).taskRepository(ownerRepo).build()) {
                assertSame(ownerRepo, borrower.getTaskRepository());
            }

            RuntimeContext rc =
                    RuntimeContext.builder().userId("alice").sessionId("sess-borrow").build();
            BackgroundTask task =
                    ownerRepo.putTask(
                            rc,
                            "task-after-borrower-close",
                            "general-purpose",
                            "sess-borrow",
                            new TaskRunSpec.LocalTaskRunSpec(() -> "owner-still-alive"));
            assertTrue(task.waitForCompletion(5_000));
            assertEquals("owner-still-alive", task.getResult());
        }

        assertThrows(
                RejectedExecutionException.class,
                () ->
                        ownerRepo.putTask(
                                RuntimeContext.empty(),
                                "task-after-owner-close",
                                "general-purpose",
                                "sess-borrow",
                                new TaskRunSpec.LocalTaskRunSpec(() -> "unreachable")));
    }

    @Test
    void closingAgentTwiceIsIdempotentForOwnedTaskRepository() {
        TaskRepository ownedRepo;
        try (HarnessAgent agent = baseBuilder(true).build()) {
            ownedRepo = agent.getTaskRepository();
            assertInstanceOf(WorkspaceTaskRepository.class, ownedRepo);
            agent.close();
        }

        RuntimeContext rc =
                RuntimeContext.builder().userId("alice").sessionId("sess-idempotent").build();
        assertThrows(
                RejectedExecutionException.class,
                () ->
                        ownedRepo.putTask(
                                rc,
                                "task-after-double-close",
                                "general-purpose",
                                "sess-idempotent",
                                new TaskRunSpec.LocalTaskRunSpec(() -> "unreachable")));
    }
}
