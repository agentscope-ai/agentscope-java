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
package io.agentscope.core.tool;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.CapabilitySurface;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.AbstractMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * Behavioral tests for refreshing a registered MCP client's tool catalog through {@link Toolkit}.
 */
class ToolkitMcpRefreshTest {

    @Test
    void refreshRemovesRetiredToolsFromToolkitAndGroupsWhilePreservingExplicitReplacements() {
        Toolkit toolkit = new Toolkit();
        toolkit.createToolGroup("mcp-tools", "MCP tools");

        AtomicReference<List<McpSchema.Tool>> catalog =
                new AtomicReference<>(
                        List.of(
                                remoteTool("keep", "keep v1"),
                                remoteTool("retired", "retired v1"),
                                remoteTool("overridden", "mcp overridden")));
        FakeMcpClientWrapper client =
                new FakeMcpClientWrapper("docs-mcp", () -> Mono.just(catalog.get()));

        toolkit.registration().mcpClient(client).group("mcp-tools").apply();

        AgentTool localOverride = localTool("overridden", "local override");
        toolkit.replaceAgentTool(localOverride);

        // Server updates "keep", drops "retired" and "overridden", and adds "added".
        catalog.set(List.of(remoteTool("keep", "keep v2"), remoteTool("added", "added v1")));
        toolkit.registration().mcpClient(client).group("mcp-tools").apply();

        assertEquals("keep v2", toolkit.getTool("keep").getDescription());
        assertEquals("added v1", toolkit.getTool("added").getDescription());
        assertNull(toolkit.getTool("retired"), "retired MCP tool must be unbound on refresh");
        assertFalse(toolkit.getToolGroup("mcp-tools").containsTool("retired"));
        assertTrue(toolkit.getToolGroupsOf("retired").isEmpty());
        assertSame(
                localOverride,
                toolkit.getTool("overridden"),
                "explicit local replacement must not be removed when MCP drops the same name");

        Set<String> exposedNames =
                toolkit.getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .collect(Collectors.toSet());
        assertEquals(Set.of("keep", "added", "overridden"), exposedNames);
    }

    @Test
    void failedRefreshRollsBackPartialAdditionsAndPreservesPreviousBindings() {
        Toolkit toolkit = new Toolkit();
        toolkit.createToolGroup("mcp-tools", "MCP tools");
        AgentTool existingLocal = localTool("conflict_local", "local tool");
        toolkit.registerAgentTool(existingLocal);

        AtomicReference<List<McpSchema.Tool>> catalog =
                new AtomicReference<>(
                        List.of(remoteTool("keep", "keep v1"), remoteTool("stay", "stay v1")));
        FakeMcpClientWrapper client =
                new FakeMcpClientWrapper("docs-mcp", () -> Mono.just(catalog.get()));

        toolkit.registration().mcpClient(client).group("mcp-tools").apply();
        AgentTool initialKeep = toolkit.getTool("keep");
        AgentTool initialStay = toolkit.getTool("stay");

        // Refresh updates "keep", adds "partial_new", then fails on "conflict_local".
        catalog.set(
                List.of(
                        remoteTool("keep", "keep v2"),
                        remoteTool("partial_new", "partial new v1"),
                        remoteTool("conflict_local", "mcp colliding")));

        assertThrows(
                IllegalStateException.class,
                () -> toolkit.registration().mcpClient(client).group("mcp-tools").apply());

        assertNull(
                toolkit.getTool("partial_new"),
                "tool added before refresh failure must be rolled back");
        assertFalse(toolkit.getToolGroup("mcp-tools").containsTool("partial_new"));
        assertTrue(toolkit.getToolGroupsOf("partial_new").isEmpty());
        assertSame(
                initialKeep,
                toolkit.getTool("keep"),
                "overwritten tool must revert to its pre-refresh binding");
        assertEquals("keep v1", toolkit.getTool("keep").getDescription());
        assertTrue(toolkit.getToolGroup("mcp-tools").containsTool("keep"));
        assertSame(initialStay, toolkit.getTool("stay"));
        assertSame(existingLocal, toolkit.getTool("conflict_local"));
        assertEquals(0, client.closeCount(), "failed refresh must not close the live MCP client");
    }

    @Test
    void cancelledRefreshAndFilterNarrowingKeepCatalogConsistent() {
        Toolkit toolkit = new Toolkit();
        AtomicReference<Mono<List<McpSchema.Tool>>> listResponse =
                new AtomicReference<>(
                        Mono.just(
                                List.of(
                                        remoteTool("alpha", "alpha v1"),
                                        remoteTool("beta", "beta v1"))));
        FakeMcpClientWrapper client = new FakeMcpClientWrapper("docs-mcp", listResponse::get);

        toolkit.registerMcpClient(client).block();
        AgentTool initialAlpha = toolkit.getTool("alpha");
        AgentTool initialBeta = toolkit.getTool("beta");

        // Cancel an in-flight refresh before discovery resolves; live tools and connection stay up.
        Sinks.One<List<McpSchema.Tool>> pendingCatalog = Sinks.one();
        listResponse.set(pendingCatalog.asMono());
        Disposable cancelled = toolkit.registerMcpClient(client).subscribe();
        cancelled.dispose();
        pendingCatalog.tryEmitValue(List.of(remoteTool("alpha", "alpha stale")));

        assertSame(initialAlpha, toolkit.getTool("alpha"));
        assertSame(initialBeta, toolkit.getTool("beta"));
        assertEquals(0, client.closeCount());

        // Subsequent refresh narrowing enableTools removes filtered-out bindings cleanly.
        listResponse.set(
                Mono.just(List.of(remoteTool("alpha", "alpha v2"), remoteTool("beta", "beta v2"))));
        toolkit.registration().mcpClient(client).enableTools(List.of("alpha")).apply();

        assertEquals("alpha v2", toolkit.getTool("alpha").getDescription());
        assertNull(toolkit.getTool("beta"), "filtered-out tool must be unbound after refresh");
    }

    @Test
    void refreshTransitionsGroupMembershipsAndRollsBackGroupChangesOnFailure() {
        Toolkit toolkit = new Toolkit();
        toolkit.createToolGroup("group-a", "Active group A", true);
        toolkit.createToolGroup("group-b", "Inactive group B", false);
        toolkit.createToolGroup("manual-extra", "Manual extra group", false);
        toolkit.registerAgentTool(localTool("conflict_local", "local tool"));

        AtomicReference<List<McpSchema.Tool>> catalog =
                new AtomicReference<>(List.of(remoteTool("keep", "keep v1")));
        FakeMcpClientWrapper client =
                new FakeMcpClientWrapper("docs-mcp", () -> Mono.just(catalog.get()));

        // Initial registration in active group-a, plus an extra manual group.
        toolkit.registration().mcpClient(client).group("group-a").apply();
        toolkit.addToolToGroup("manual-extra", "keep");
        assertEquals(Set.of("group-a", "manual-extra"), toolkit.getToolGroupsOf("keep"));
        assertTrue(
                toolkit.getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .collect(Collectors.toSet())
                        .contains("keep"));

        // Refresh into inactive group-b transitions registration group while keeping manual-extra.
        catalog.set(List.of(remoteTool("keep", "keep v2")));
        toolkit.registration().mcpClient(client).group("group-b").apply();
        assertEquals(Set.of("group-b", "manual-extra"), toolkit.getToolGroupsOf("keep"));
        assertFalse(
                toolkit.getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .collect(Collectors.toSet())
                        .contains("keep"),
                "both remaining groups are inactive, so tool must be hidden");

        // Refresh ungrouped (groupName == null) removes group-b; remove manual group first to check
        // ungrouped visibility.
        Toolkit ungroupedCheck = new Toolkit();
        ungroupedCheck.createToolGroup("inactive-g", "Inactive", false);
        ungroupedCheck.registration().mcpClient(client).group("inactive-g").apply();
        assertTrue(ungroupedCheck.getToolSchemas().isEmpty());
        ungroupedCheck.registerMcpClient(client).block();
        assertTrue(ungroupedCheck.getToolGroupsOf("keep").isEmpty());
        assertEquals(1, ungroupedCheck.getToolSchemas().size());

        // Failed refresh moving from inactive group-b to active group-a rolls back to group-b.
        catalog.set(
                List.of(
                        remoteTool("keep", "keep v3"),
                        remoteTool("conflict_local", "mcp colliding")));
        assertThrows(
                IllegalStateException.class,
                () -> toolkit.registration().mcpClient(client).group("group-a").apply());
        assertEquals("keep v2", toolkit.getTool("keep").getDescription());
        assertEquals(Set.of("group-b", "manual-extra"), toolkit.getToolGroupsOf("keep"));
        assertFalse(
                toolkit.getToolSchemas().stream()
                        .map(ToolSchema::getName)
                        .collect(Collectors.toSet())
                        .contains("keep"));
    }

    @Test
    void failedRefreshDoesNotPromoteInactiveToolOrResurrectDeletedTool() {
        Toolkit toolkit = new Toolkit();
        toolkit.createToolGroup("group-a", "Inactive A", false);
        toolkit.createToolGroup("group-b", "Inactive B", false);
        toolkit.registerAgentTool(localTool("conflict_local", "local tool"));

        AtomicReference<List<McpSchema.Tool>> catalog =
                new AtomicReference<>(List.of(remoteTool("delete_db", "v1")));
        FakeMcpClientWrapper client =
                new FakeMcpClientWrapper("admin-mcp", () -> Mono.just(catalog.get()));

        toolkit.registration().mcpClient(client).group("group-a").apply();
        assertFalse(
                toolkit.getToolSchemas().stream()
                        .anyMatch(schema -> "delete_db".equals(schema.getName())));

        // Refresh moves "delete_db" into inactive group-b (displacing v1 from group-a), then
        // group-a is deleted during pass-2 registration of tool 2 before tool 2 fails. Rollback
        // must execute rollbackRegistrationGroup -> false and remove "delete_db" rather than
        // leaving it
        // ungrouped/active.
        catalog.set(
                List.of(
                        remoteTool("delete_db", "v2"),
                        hookedRemoteTool(
                                "conflict_local",
                                "colliding",
                                () -> {
                                    assertEquals(
                                            "v2", toolkit.getTool("delete_db").getDescription());
                                    assertEquals(
                                            Set.of("group-b"),
                                            toolkit.getToolGroupsOf("delete_db"));
                                    toolkit.removeToolGroups(List.of("group-a"));
                                })));

        assertThrows(
                IllegalStateException.class,
                () -> toolkit.registration().mcpClient(client).group("group-b").apply());
        assertNull(
                toolkit.getTool("delete_db"),
                "tool from deleted inactive group must not survive rollback as ungrouped/active");
        assertFalse(
                toolkit.getToolSchemas().stream()
                        .anyMatch(schema -> "delete_db".equals(schema.getName())));

        // Target group deleted strictly after Toolkit.registerAgentTool's outer validateGroupExists
        // (during RegisteredToolFunction preset copy, before ToolRegistry.compute) must hit
        // transitionRegistrationGroup's inner check and preserve source-inactive.
        Toolkit targetGroupDeletedToolkit = new Toolkit();
        targetGroupDeletedToolkit.createToolGroup("source-inactive", "Inactive source", false);
        targetGroupDeletedToolkit.createToolGroup("target-inactive", "Inactive target", false);
        AtomicReference<List<McpSchema.Tool>> targetDeletedCatalog =
                new AtomicReference<>(List.of(remoteTool("guarded", "v1")));
        FakeMcpClientWrapper guardedClient =
                new FakeMcpClientWrapper(
                        "guarded-mcp", () -> Mono.just(targetDeletedCatalog.get()));
        targetGroupDeletedToolkit
                .registration()
                .mcpClient(guardedClient)
                .group("source-inactive")
                .apply();

        targetDeletedCatalog.set(List.of(remoteTool("guarded", "v2")));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        targetGroupDeletedToolkit
                                .registration()
                                .mcpClient(guardedClient)
                                .group("target-inactive")
                                .presetParameters(
                                        Map.of(
                                                "guarded",
                                                afterValidatePresetHook(
                                                        () ->
                                                                targetGroupDeletedToolkit
                                                                        .removeToolGroups(
                                                                                List.of(
                                                                                        "target-inactive")))))
                                .apply());
        assertEquals("v1", targetGroupDeletedToolkit.getTool("guarded").getDescription());
        assertEquals(
                Set.of("source-inactive"), targetGroupDeletedToolkit.getToolGroupsOf("guarded"));
        assertTrue(
                targetGroupDeletedToolkit.getToolSchemas().isEmpty(),
                "guarded tool must remain in source-inactive rather than becoming ungrouped");

        // 1) Pre-displacement removeTool before v2 binds: rollback must NOT resurrect v1.
        catalog.set(List.of(remoteTool("ephemeral", "v1")));
        toolkit.registerMcpClient(client).block();
        catalog.set(
                List.of(
                        hookedRemoteTool("ephemeral", "v2", () -> toolkit.removeTool("ephemeral")),
                        remoteTool("conflict_local", "colliding")));

        assertThrows(IllegalStateException.class, () -> toolkit.registerMcpClient(client).block());
        assertNull(
                toolkit.getTool("ephemeral"),
                "pre-displacement removed tool must not be resurrected by failed refresh rollback");

        // 2) Post-displacement removeTool after v2 displaced v1: replaceToolIfSame sees absent key
        // and must NOT resurrect v1.
        catalog.set(List.of(remoteTool("ephemeral", "v1")));
        toolkit.registerMcpClient(client).block();
        catalog.set(
                List.of(
                        remoteTool("ephemeral", "v2"),
                        hookedRemoteTool(
                                "conflict_local",
                                "colliding",
                                () -> {
                                    assertEquals(
                                            "v2", toolkit.getTool("ephemeral").getDescription());
                                    toolkit.removeTool("ephemeral");
                                })));
        assertThrows(IllegalStateException.class, () -> toolkit.registerMcpClient(client).block());
        assertNull(
                toolkit.getTool("ephemeral"),
                "post-displacement removed tool must not be resurrected by rollback");

        // 3) Post-displacement replaceAgentTool after v2 displaced v1: replaceToolIfSame sees
        // non-matching tool instance and preserves the explicit replacement.
        catalog.set(List.of(remoteTool("ephemeral", "v1")));
        toolkit.registerMcpClient(client).block();
        AgentTool explicitOverride = localTool("ephemeral", "explicit local");
        catalog.set(
                List.of(
                        remoteTool("ephemeral", "v2"),
                        hookedRemoteTool(
                                "conflict_local",
                                "colliding",
                                () -> {
                                    assertEquals(
                                            "v2", toolkit.getTool("ephemeral").getDescription());
                                    toolkit.replaceAgentTool(explicitOverride);
                                })));
        assertThrows(IllegalStateException.class, () -> toolkit.registerMcpClient(client).block());
        assertSame(explicitOverride, toolkit.getTool("ephemeral"));
    }

    @Test
    void concurrentSameWrapperRefreshesMaintainConsistentCatalog() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // 1. Two concurrent succeeding refreshes both containing "alpha" must never drop alpha.
            for (int round = 0; round < 50; round++) {
                Toolkit toolkit = new Toolkit();
                FakeMcpClientWrapper client =
                        new FakeMcpClientWrapper(
                                "concurrent-mcp",
                                () ->
                                        Mono.just(
                                                List.of(
                                                        remoteTool("alpha", "alpha"),
                                                        remoteTool("beta", "beta"))));
                toolkit.registerMcpClient(client).block();
                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<?> wide =
                        pool.submit(
                                () -> {
                                    barrier.await();
                                    toolkit.registration()
                                            .mcpClient(client)
                                            .enableTools(List.of("alpha", "beta"))
                                            .apply();
                                    return null;
                                });
                Future<?> narrow =
                        pool.submit(
                                () -> {
                                    barrier.await();
                                    toolkit.registration()
                                            .mcpClient(client)
                                            .enableTools(List.of("alpha"))
                                            .apply();
                                    return null;
                                });
                wide.get(10, TimeUnit.SECONDS);
                narrow.get(10, TimeUnit.SECONDS);
                assertEquals("alpha", toolkit.getTool("alpha").getDescription(), "round " + round);
                toolkit.registration().mcpClient(client).enableTools(List.of("alpha")).apply();
                assertNull(toolkit.getTool("beta"), "round " + round);
            }

            // 2. Initial registration racing a failing refresh + two concurrent failing refreshes.
            for (int round = 0; round < 50; round++) {
                Toolkit toolkit = new Toolkit();
                toolkit.registerAgentTool(localTool("conflict_local", "local"));
                FakeMcpClientWrapper client =
                        new FakeMcpClientWrapper(
                                "race-mcp",
                                () ->
                                        Mono.just(
                                                List.of(
                                                        remoteTool("keep", "keep v1"),
                                                        remoteTool("partial_new", "partial"),
                                                        remoteTool("conflict_local", "boom"))));
                CyclicBarrier initBarrier = new CyclicBarrier(2);
                Future<?> initialGood =
                        pool.submit(
                                () -> {
                                    initBarrier.await();
                                    toolkit.registration()
                                            .mcpClient(client)
                                            .enableTools(List.of("keep"))
                                            .apply();
                                    return null;
                                });
                Future<?> failingRefresh =
                        pool.submit(
                                () -> {
                                    initBarrier.await();
                                    assertThrows(
                                            IllegalStateException.class,
                                            () -> toolkit.registerMcpClient(client).block());
                                    return null;
                                });
                initialGood.get(10, TimeUnit.SECONDS);
                failingRefresh.get(10, TimeUnit.SECONDS);
                assertEquals("keep v1", toolkit.getTool("keep").getDescription());
                assertNull(toolkit.getTool("partial_new"));

                CyclicBarrier failBarrier = new CyclicBarrier(2);
                Future<?> failA =
                        pool.submit(
                                () -> {
                                    failBarrier.await();
                                    assertThrows(
                                            IllegalStateException.class,
                                            () -> toolkit.registerMcpClient(client).block());
                                    return null;
                                });
                Future<?> failB =
                        pool.submit(
                                () -> {
                                    failBarrier.await();
                                    assertThrows(
                                            IllegalStateException.class,
                                            () -> toolkit.registerMcpClient(client).block());
                                    return null;
                                });
                failA.get(10, TimeUnit.SECONDS);
                failB.get(10, TimeUnit.SECONDS);
                assertEquals("keep v1", toolkit.getTool("keep").getDescription());
                assertNull(toolkit.getTool("partial_new"));
            }

            // 3. Concurrent removeToolGroups racing group transition or rollback never exposes
            // an inactive tool as ungrouped/active.
            for (int round = 0; round < 30; round++) {
                Toolkit toolkit =
                        new Toolkit(ToolkitConfig.builder().allowToolDeletion(true).build());
                toolkit.createToolGroup("inactive-a", "Inactive A", false);
                toolkit.createToolGroup("inactive-b", "Inactive B", false);
                toolkit.registerAgentTool(localTool("conflict_local", "local"));
                toolkit.updateToolGroups(List.of("inactive-a", "inactive-b"), false);
                AtomicInteger call = new AtomicInteger();
                FakeMcpClientWrapper client =
                        new FakeMcpClientWrapper(
                                "group-race-mcp",
                                () ->
                                        call.getAndIncrement() == 0
                                                ? Mono.just(List.of(remoteTool("guarded", "v1")))
                                                : Mono.just(
                                                        List.of(
                                                                remoteTool("guarded", "v2"),
                                                                remoteTool(
                                                                        "conflict_local", "x"))));
                toolkit.registration().mcpClient(client).group("inactive-a").apply();
                CyclicBarrier rollbackRace = new CyclicBarrier(2);
                Future<?> failingRefresh =
                        pool.submit(
                                () -> {
                                    rollbackRace.await();
                                    assertThrows(
                                            RuntimeException.class,
                                            () ->
                                                    toolkit.registration()
                                                            .mcpClient(client)
                                                            .group("inactive-b")
                                                            .apply());
                                    return null;
                                });
                Future<?> removeGroupA =
                        pool.submit(
                                () -> {
                                    rollbackRace.await();
                                    toolkit.removeToolGroups(List.of("inactive-a"));
                                    return null;
                                });
                failingRefresh.get(10, TimeUnit.SECONDS);
                removeGroupA.get(10, TimeUnit.SECONDS);
                assertFalse(
                        toolkit.getToolSchemas().stream()
                                .anyMatch(s -> "guarded".equals(s.getName())),
                        "round " + round + ": inactive tool must never leak as ungrouped");
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void emptyListToolsMonoFailsWithoutClosingLiveClientWhileZeroToolCatalogRetiresAllTools() {
        Toolkit toolkit = new Toolkit();
        FakeMcpClientWrapper failingInitial = new FakeMcpClientWrapper("empty-init", Mono::empty);
        assertThrows(
                IllegalStateException.class,
                () -> toolkit.registerMcpClient(failingInitial).block());
        assertEquals(1, failingInitial.closeCount(), "failed initial registration must close");

        AtomicReference<Mono<List<McpSchema.Tool>>> listResponse =
                new AtomicReference<>(
                        Mono.just(
                                List.of(
                                        remoteTool("alpha", "alpha v1"),
                                        remoteTool("beta", "beta v1"))));
        FakeMcpClientWrapper liveClient = new FakeMcpClientWrapper("live-mcp", listResponse::get);
        toolkit.registerMcpClient(liveClient).block();

        // Empty Mono on refresh fails loudly without closing liveClient or retiring tools.
        listResponse.set(Mono.empty());
        assertThrows(
                IllegalStateException.class, () -> toolkit.registerMcpClient(liveClient).block());
        assertEquals("alpha v1", toolkit.getTool("alpha").getDescription());
        assertEquals("beta v1", toolkit.getTool("beta").getDescription());
        assertEquals(0, liveClient.closeCount());

        // Legitimate empty list List.of() retires all previously committed tools cleanly.
        listResponse.set(Mono.just(List.of()));
        toolkit.registerMcpClient(liveClient).block();
        assertNull(toolkit.getTool("alpha"));
        assertNull(toolkit.getTool("beta"));
        assertEquals(0, liveClient.closeCount());
    }

    @Test
    void sequencedReregistrationAndLateCallbackDoNotCorruptLiveBindings() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            // Path 2A: removeMcpClient + sequenced same-wrapper re-registration while Attempt 1 is
            // paused right before ToolRegistry.compute.
            Toolkit toolkit = new Toolkit();
            toolkit.createToolGroup("group-a", "Group A", true);
            toolkit.createToolGroup("group-b", "Group B", true);
            CountDownLatch enteredSchema = new CountDownLatch(1);
            CountDownLatch releaseSchema = new CountDownLatch(1);
            AtomicReference<Mono<List<McpSchema.Tool>>> listSupplier =
                    new AtomicReference<>(Mono.just(List.of(remoteTool("search", "stale v1"))));
            FakeMcpClientWrapper wrapper = new FakeMcpClientWrapper("seq-mcp", listSupplier::get);

            Future<?> firstAttempt =
                    executor.submit(
                            () -> {
                                assertThrows(
                                        IllegalStateException.class,
                                        () ->
                                                toolkit.registration()
                                                        .mcpClient(wrapper)
                                                        .group("group-a")
                                                        .presetParameters(
                                                                Map.of(
                                                                        "search",
                                                                        pausingPresetMap(
                                                                                enteredSchema,
                                                                                releaseSchema)))
                                                        .apply());
                                return null;
                            });
            AgentTool liveTool;
            try {
                assertTrue(enteredSchema.await(10, TimeUnit.SECONDS));

                // Remove in-flight Attempt 1 and re-register the same wrapper cleanly in group-b.
                toolkit.removeMcpClient("seq-mcp").block();
                listSupplier.set(Mono.just(List.of(remoteTool("search", "live v2"))));
                toolkit.registration().mcpClient(wrapper).group("group-b").apply();
                liveTool = toolkit.getTool("search");
            } finally {
                releaseSchema.countDown();
                firstAttempt.get(10, TimeUnit.SECONDS);
            }

            assertSame(liveTool, toolkit.getTool("search"));
            assertEquals("live v2", toolkit.getTool("search").getDescription());
            assertEquals(Set.of("group-b"), toolkit.getToolGroupsOf("search"));

            // Path 2B: cancelling an in-flight ungrouped refresh paused in createTool (where
            // "search" was registered in inactive "recorded-group", isIdempotentRefresh == true,
            // and mcpClients.get(name) == claim stays true) must hit !attempt.isAborted() inside
            // ToolRegistry.compute BEFORE transitionRegistrationGroup calls
            // recordingGroup.removeTool("search") — zero transient ungrouping!
            Toolkit cancelToolkit = new Toolkit();
            RecordingToolGroup recordingGroup = new RecordingToolGroup("recorded-group");
            cancelToolkit.registerToolGroup(recordingGroup);
            AtomicReference<Mono<List<McpSchema.Tool>>> cancelCatalog =
                    new AtomicReference<>(Mono.just(List.of(remoteTool("search", "v1"))));
            FakeMcpClientWrapper cancelWrapper =
                    new FakeMcpClientWrapper("cancel-seq", cancelCatalog::get);
            cancelToolkit.registration().mcpClient(cancelWrapper).group("recorded-group").apply();
            AgentTool initialV1 = cancelToolkit.getTool("search");
            recordingGroup.resetCounts();

            CountDownLatch enteredReactive = new CountDownLatch(1);
            CountDownLatch releaseReactive = new CountDownLatch(1);
            Sinks.One<List<McpSchema.Tool>> reactiveRefresh = Sinks.one();
            cancelCatalog.set(reactiveRefresh.asMono());
            McpSchema.Tool reactivePausingTool =
                    hookedRemoteTool(
                            "search",
                            "cancelled v2",
                            () -> {
                                enteredReactive.countDown();
                                try {
                                    assertTrue(releaseReactive.await(10, TimeUnit.SECONDS));
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    throw new AssertionError(e);
                                }
                            });
            Disposable refreshSub =
                    cancelToolkit.registerMcpClient(cancelWrapper).subscribe(v -> {}, e -> {});
            Future<?> emitCancel =
                    executor.submit(
                            () -> reactiveRefresh.tryEmitValue(List.of(reactivePausingTool)));
            try {
                assertTrue(enteredReactive.await(10, TimeUnit.SECONDS));
                refreshSub.dispose();
            } finally {
                releaseReactive.countDown();
                emitCancel.get(10, TimeUnit.SECONDS);
            }

            assertEquals(
                    0,
                    recordingGroup.removeCalls(),
                    "!attempt.isAborted() must abort before transitionRegistrationGroup touches"
                            + " groups");
            assertSame(initialV1, cancelToolkit.getTool("search"));
            assertEquals(Set.of("recorded-group"), cancelToolkit.getToolGroupsOf("search"));
            assertEquals(0, cancelWrapper.closeCount());
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void refreshUpdatesPrefixPresetsMetadataAndHandlesDuplicateRemoteEntries() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(localTool("v2_conflict", "local conflict"));

        McpSchema.Tool parameterized =
                McpSchema.Tool.builder(
                                "query",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        Map.of(
                                                "q",
                                                Map.of("type", "string"),
                                                "apiKey",
                                                Map.of("type", "string"))))
                        .description("query v1")
                        .build();
        AtomicReference<List<McpSchema.Tool>> catalog =
                new AtomicReference<>(List.of(parameterized));
        FakeMcpClientWrapper client =
                new FakeMcpClientWrapper("opts-mcp", () -> Mono.just(catalog.get()));

        // Initial registration with v1_ prefix and preset apiKey.
        toolkit.registration()
                .mcpClient(client)
                .mcpToolNamePrefix("v1_")
                .presetParameters(Map.of("query", Map.of("apiKey", "secret-1")))
                .apply();
        assertEquals("query v1", toolkit.getTool("v1_query").getDescription());
        Map<?, ?> v1Props =
                (Map<?, ?>) toolkit.getTool("v1_query").getParameters().get("properties");
        assertFalse(v1Props.containsKey("apiKey"), "preset field must be hidden from schema");

        // Failed refresh switching prefix to v2_ preserves v1_query and drops v2_query.
        catalog.set(List.of(parameterized, remoteTool("conflict", "collides under v2_")));
        assertThrows(
                IllegalStateException.class,
                () -> toolkit.registration().mcpClient(client).mcpToolNamePrefix("v2_").apply());
        assertEquals("query v1", toolkit.getTool("v1_query").getDescription());
        assertNull(toolkit.getTool("v2_query"));

        // Succeeding refresh switching prefix to v2_ without preset exposes apiKey and retires v1_.
        catalog.set(List.of(parameterized));
        toolkit.registration().mcpClient(client).mcpToolNamePrefix("v2_").apply();
        assertNull(toolkit.getTool("v1_query"));
        Map<?, ?> v2Props =
                (Map<?, ?>) toolkit.getTool("v2_query").getParameters().get("properties");
        assertTrue(v2Props.containsKey("apiKey"));

        // Failing refresh with unknown propagateMeta override keeps v2_query and wrapper open.
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        toolkit.registration()
                                .mcpClient(client)
                                .mcpToolNamePrefix("v2_")
                                .propagateMeta("dropped_tool", false)
                                .apply());
        assertEquals("query v1", toolkit.getTool("v2_query").getDescription());
        assertEquals(0, client.closeCount());

        // Duplicate remote tool entries in one listTools() response keep the last live entry and
        // roll back cleanly on later failure.
        catalog.set(List.of(remoteTool("query", "dup 1"), remoteTool("query", "dup 2")));
        toolkit.registration().mcpClient(client).mcpToolNamePrefix("v2_").apply();
        assertEquals("dup 2", toolkit.getTool("v2_query").getDescription());

        catalog.set(
                List.of(
                        remoteTool("query", "dup 3"),
                        remoteTool("query", "dup 4"),
                        remoteTool("conflict", "boom")));
        assertThrows(
                IllegalStateException.class,
                () -> toolkit.registration().mcpClient(client).mcpToolNamePrefix("v2_").apply());
        assertEquals("dup 2", toolkit.getTool("v2_query").getDescription());
    }

    @Test
    void localToolReregistrationPreservesExistingGroupMemberships() {
        Toolkit toolkit = new Toolkit();
        toolkit.createToolGroup("inactive-a", "Inactive A", false);
        toolkit.createToolGroup("inactive-b", "Inactive B", false);

        // 1. Direct AgentTool re-registered by reference (ungrouped and into a second group).
        AgentTool directTool = localTool("direct_local", "direct local");
        toolkit.registration().agentTool(directTool).group("inactive-a").apply();
        assertEquals(Set.of("inactive-a"), toolkit.getToolGroupsOf("direct_local"));
        assertTrue(toolkit.getToolSchemas().isEmpty());

        toolkit.registerAgentTool(directTool);
        assertEquals(Set.of("inactive-a"), toolkit.getToolGroupsOf("direct_local"));
        assertTrue(toolkit.getToolSchemas().isEmpty());

        toolkit.registration().agentTool(directTool).group("inactive-b").apply();
        assertEquals(Set.of("inactive-a", "inactive-b"), toolkit.getToolGroupsOf("direct_local"));
        toolkit.registerAgentTool(directTool);
        assertEquals(Set.of("inactive-a", "inactive-b"), toolkit.getToolGroupsOf("direct_local"));
        assertTrue(toolkit.getToolSchemas().isEmpty());

        // 2. Annotated @Tool bean re-registered via registerTool(Object).
        AnnotatedLocalTools annotatedBean = new AnnotatedLocalTools();
        toolkit.registration().tool(annotatedBean).group("inactive-a").apply();
        assertEquals(Set.of("inactive-a"), toolkit.getToolGroupsOf("annotated_local"));

        toolkit.registerTool(annotatedBean);
        assertEquals(Set.of("inactive-a"), toolkit.getToolGroupsOf("annotated_local"));
        assertTrue(toolkit.getToolSchemas().isEmpty());
    }

    static final class AnnotatedLocalTools {
        @Tool(name = "annotated_local", description = "Annotated local tool")
        public String ping() {
            return "pong";
        }
    }

    @Test
    void inactiveToolsRemainUnavailableWhileRollbackIsInProgress() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Toolkit toolkit = new Toolkit(ToolkitConfig.builder().allowToolDeletion(true).build());
            toolkit.registerAgentTool(localTool("conflict_local", "local"));
            toolkit.createToolGroup("group-a", "Inactive A", false);
            PausingToolGroup groupB = new PausingToolGroup("group-b");
            toolkit.registerToolGroup(groupB);

            AtomicReference<List<McpSchema.Tool>> catalog =
                    new AtomicReference<>(List.of(remoteTool("delete_db", "v1")));
            FakeMcpClientWrapper client =
                    new FakeMcpClientWrapper("rollback-window-mcp", () -> Mono.just(catalog.get()));
            toolkit.registration().mcpClient(client).group("group-a").apply();

            // 1. Displaced tool whose prior inactive group was deleted before rollback runs.
            groupB.pauseNextRemovalOf("delete_db");
            catalog.set(
                    List.of(
                            remoteTool("delete_db", "v2"),
                            hookedRemoteTool(
                                    "conflict_local",
                                    "boom",
                                    () -> toolkit.removeToolGroups(List.of("group-a")))));
            Future<?> failingDisplaced =
                    executor.submit(
                            () ->
                                    assertThrows(
                                            IllegalStateException.class,
                                            () ->
                                                    toolkit.registration()
                                                            .mcpClient(client)
                                                            .group("group-b")
                                                            .apply()));
            try {
                groupB.awaitPaused();
                assertFalse(
                        toolkit.getToolSchemas().stream()
                                .anyMatch(s -> "delete_db".equals(s.getName())),
                        "displaced inactive tool must not become visible mid-rollback");
                assertNull(toolkit.getTool("delete_db"));
                ToolResultBlock midCall =
                        toolkit.callTool(
                                        ToolCallParam.builder()
                                                .toolUseBlock(
                                                        ToolUseBlock.builder()
                                                                .id("c1")
                                                                .name("delete_db")
                                                                .input(Map.of())
                                                                .build())
                                                .build())
                                .block(Duration.ofSeconds(5));
                assertEquals(
                        ToolResultState.ERROR,
                        midCall.getState(),
                        "inactive tool must not be callable mid-rollback");
            } finally {
                groupB.releasePaused();
            }
            failingDisplaced.get(10, TimeUnit.SECONDS);
            assertNull(toolkit.getTool("delete_db"));

            // 2. Brand-new tool added into an inactive group by a failing refresh.
            groupB.pauseNextRemovalOf("brand_new_secret");
            catalog.set(
                    List.of(
                            remoteTool("brand_new_secret", "v1"),
                            remoteTool("conflict_local", "boom")));
            Future<?> failingAddition =
                    executor.submit(
                            () ->
                                    assertThrows(
                                            IllegalStateException.class,
                                            () ->
                                                    toolkit.registration()
                                                            .mcpClient(client)
                                                            .group("group-b")
                                                            .apply()));
            try {
                groupB.awaitPaused();
                assertFalse(
                        toolkit.getToolSchemas().stream()
                                .anyMatch(s -> "brand_new_secret".equals(s.getName())),
                        "newly added inactive tool must not become visible mid-rollback");
                assertNull(toolkit.getTool("brand_new_secret"));
            } finally {
                groupB.releasePaused();
            }
            failingAddition.get(10, TimeUnit.SECONDS);
            assertNull(toolkit.getTool("brand_new_secret"));
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void capturedInactiveBindingsRemainUnavailableAcrossRollbackAndEmptyCatalogRetirement()
            throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            Toolkit toolkit = new Toolkit(ToolkitConfig.builder().allowToolDeletion(true).build());
            toolkit.registerAgentTool(localTool("conflict_local", "local"));
            toolkit.createToolGroup("group-a", "Inactive A", false);
            toolkit.createToolGroup("group-b", "Inactive B", false);
            toolkit.createToolGroup("granted-active", "Granted Active", true);
            CapabilitySurface restrictedSurface =
                    new CapabilitySurface(Set.of(), Set.of("granted-active"), Set.of("p0"));

            // "p0" hashes to 3520 (bucket 0 in ConcurrentHashMap sizes 16/32/64), so
            // ToolSchemaProvider visits it after snapshotting getAllRegisteredTools() and before
            // checking "p9_secret" or "p8_new_secret".
            PausingProbeTool schemaProbe = new PausingProbeTool("p0");
            toolkit.registerAgentTool(schemaProbe);

            AtomicReference<List<McpSchema.Tool>> catalog =
                    new AtomicReference<>(List.of(remoteTool("p9_secret", "v1")));
            FakeMcpClientWrapper client =
                    new FakeMcpClientWrapper(
                            "captured-binding-mcp", () -> Mono.just(catalog.get()));
            toolkit.registration().mcpClient(client).group("group-a").apply();

            // 1a. Rollback of displaced inactive tool whose prior group was deleted.
            catalog.set(
                    List.of(
                            remoteTool("p9_secret", "v2"),
                            hookedRemoteTool(
                                    "conflict_local",
                                    "boom",
                                    () -> toolkit.removeToolGroups(List.of("group-a")))));
            CapturedReadOutcome rbDisplaced =
                    runWithCapturedReaders(
                            executor,
                            toolkit,
                            schemaProbe,
                            "rb",
                            "p9_secret",
                            () ->
                                    assertThrows(
                                            IllegalStateException.class,
                                            () ->
                                                    toolkit.registration()
                                                            .mcpClient(client)
                                                            .group("group-b")
                                                            .apply()));
            assertNull(toolkit.getTool("p9_secret"));
            int rbCalls = client.callCount();

            // 1b. Rollback of newly-added inactive tool ("p8_new_secret") captured mid-batch.
            CountDownLatch newCallEntered = new CountDownLatch(1);
            CountDownLatch newRelease = new CountDownLatch(1);
            AtomicReference<Future<List<ToolSchema>>> newSchemaFuture = new AtomicReference<>();
            AtomicReference<Future<ToolResultBlock>> newCallFuture = new AtomicReference<>();
            catalog.set(
                    List.of(
                            remoteTool("p8_new_secret", "v1"),
                            hookedRemoteTool(
                                    "conflict_local",
                                    "boom",
                                    () -> {
                                        schemaProbe.armPause();
                                        newSchemaFuture.set(
                                                executor.submit(() -> toolkit.getToolSchemas()));
                                        newCallFuture.set(
                                                submitPausedBeforeMetadataCall(
                                                        executor,
                                                        toolkit,
                                                        "rb-new",
                                                        "p8_new_secret",
                                                        newCallEntered,
                                                        newRelease));
                                        try {
                                            schemaProbe.awaitPaused();
                                            assertTrue(newCallEntered.await(10, TimeUnit.SECONDS));
                                        } catch (InterruptedException e) {
                                            Thread.currentThread().interrupt();
                                            throw new AssertionError(e);
                                        }
                                    })));
            assertThrows(
                    IllegalStateException.class,
                    () -> toolkit.registration().mcpClient(client).group("group-b").apply());
            assertNull(toolkit.getTool("p8_new_secret"));
            schemaProbe.releasePaused();
            newRelease.countDown();
            List<ToolSchema> newRbSchemas = newSchemaFuture.get().get(10, TimeUnit.SECONDS);
            ToolResultBlock newRbResult = newCallFuture.get().get(10, TimeUnit.SECONDS);

            // 1c. Temporary granted-active refresh that fails and rolls back to inactive group-b:
            // release pre-captured readers mid-batch while "p9_secret" is live in "granted-active".
            catalog.set(List.of(remoteTool("p9_secret", "v1")));
            toolkit.registration().mcpClient(client).group("group-b").apply();

            schemaProbe.armPause();
            Future<List<ToolSchema>> abaSchemas =
                    executor.submit(
                            () ->
                                    toolkit.getToolSchemas(
                                            List.of("granted-active"),
                                            ToolRequestConfig.NONE,
                                            restrictedSurface));
            schemaProbe.awaitPaused();

            CountDownLatch abaGrantEntered = new CountDownLatch(1);
            CountDownLatch abaGrantRelease = new CountDownLatch(1);
            RuntimeContext abaRc =
                    pausingAfterResolveContext(abaGrantEntered, abaGrantRelease, true);
            abaRc.put(CapabilitySurface.class, restrictedSurface);
            Future<ToolResultBlock> abaCall =
                    submitPausedCall(executor, toolkit, "rb-aba", "p9_secret", abaRc);
            assertTrue(abaGrantEntered.await(10, TimeUnit.SECONDS));

            AtomicReference<List<ToolSchema>> abaSchemasMidBatch = new AtomicReference<>();
            AtomicReference<ToolResultBlock> abaCallMidBatch = new AtomicReference<>();
            catalog.set(
                    List.of(
                            remoteTool("p9_secret", "v2"),
                            hookedRemoteTool(
                                    "conflict_local",
                                    "boom",
                                    () -> {
                                        assertEquals(
                                                Set.of("granted-active"),
                                                toolkit.getToolGroupsOf("p9_secret"));
                                        schemaProbe.releasePaused();
                                        abaGrantRelease.countDown();
                                        try {
                                            abaSchemasMidBatch.set(
                                                    abaSchemas.get(10, TimeUnit.SECONDS));
                                            abaCallMidBatch.set(abaCall.get(10, TimeUnit.SECONDS));
                                        } catch (Exception e) {
                                            throw new AssertionError(e);
                                        }
                                    })));
            assertThrows(
                    IllegalStateException.class,
                    () -> toolkit.registration().mcpClient(client).group("granted-active").apply());
            assertEquals(Set.of("group-b"), toolkit.getToolGroupsOf("p9_secret"));

            // 2. Successful empty-catalog retirement.
            catalog.set(List.of());
            CapturedReadOutcome retired =
                    runWithCapturedReaders(
                            executor,
                            toolkit,
                            schemaProbe,
                            "ret",
                            "p9_secret",
                            () ->
                                    toolkit.registration()
                                            .mcpClient(client)
                                            .group("group-b")
                                            .apply());
            assertNull(toolkit.getTool("p9_secret"));
            int totalCalls = client.callCount();

            assertAll(
                    () ->
                            assertFalse(
                                    rbDisplaced.schemas().stream()
                                            .anyMatch(s -> "p9_secret".equals(s.getName()))),
                    () ->
                            assertEquals(
                                    ToolResultState.ERROR, rbDisplaced.preMetaResult().getState()),
                    () ->
                            assertEquals(
                                    ToolResultState.ERROR,
                                    rbDisplaced.preActiveResult().getState()),
                    () -> assertEquals(0, rbCalls),
                    () ->
                            assertFalse(
                                    newRbSchemas.stream()
                                            .anyMatch(s -> "p8_new_secret".equals(s.getName()))),
                    () -> assertEquals(ToolResultState.ERROR, newRbResult.getState()),
                    () ->
                            assertFalse(
                                    abaSchemasMidBatch.get().stream()
                                            .anyMatch(s -> "p9_secret".equals(s.getName()))),
                    () -> assertEquals(ToolResultState.ERROR, abaCallMidBatch.get().getState()),
                    () ->
                            assertFalse(
                                    retired.schemas().stream()
                                            .anyMatch(s -> "p9_secret".equals(s.getName()))),
                    () -> assertEquals(ToolResultState.ERROR, retired.preMetaResult().getState()),
                    () -> assertEquals(ToolResultState.ERROR, retired.preActiveResult().getState()),
                    () -> assertEquals(0, totalCalls));
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private record CapturedReadOutcome(
            List<ToolSchema> schemas,
            ToolResultBlock preMetaResult,
            ToolResultBlock preActiveResult) {}

    private static CapturedReadOutcome runWithCapturedReaders(
            ExecutorService executor,
            Toolkit toolkit,
            PausingProbeTool schemaProbe,
            String idPrefix,
            String toolName,
            Runnable cleanup)
            throws Exception {
        schemaProbe.armPause();
        Future<List<ToolSchema>> schemas = executor.submit(() -> toolkit.getToolSchemas());
        schemaProbe.awaitPaused();

        CountDownLatch preMetaEntered = new CountDownLatch(1);
        CountDownLatch preActiveEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<ToolResultBlock> callPreMeta =
                submitPausedBeforeMetadataCall(
                        executor, toolkit, idPrefix + "-1", toolName, preMetaEntered, release);
        Future<ToolResultBlock> callPreActive =
                submitPausedCall(
                        executor,
                        toolkit,
                        idPrefix + "-2",
                        toolName,
                        pausingAfterResolveContext(preActiveEntered, release, false));
        assertTrue(preMetaEntered.await(10, TimeUnit.SECONDS));
        assertTrue(preActiveEntered.await(10, TimeUnit.SECONDS));

        cleanup.run();

        schemaProbe.releasePaused();
        release.countDown();
        return new CapturedReadOutcome(
                schemas.get(10, TimeUnit.SECONDS),
                callPreMeta.get(10, TimeUnit.SECONDS),
                callPreActive.get(10, TimeUnit.SECONDS));
    }

    private static Future<ToolResultBlock> submitPausedBeforeMetadataCall(
            ExecutorService executor,
            Toolkit toolkit,
            String callId,
            String toolName,
            CountDownLatch entered,
            CountDownLatch release) {
        ToolUseBlock callSpy =
                spy(ToolUseBlock.builder().id(callId).name(toolName).input(Map.of()).build());
        AtomicInteger nameReads = new AtomicInteger();
        doAnswer(
                        invocation -> {
                            // 1st getName() resolves AgentTool; 2nd runs right before
                            // getRegisteredTool.
                            if (nameReads.incrementAndGet() == 2) {
                                entered.countDown();
                                assertTrue(release.await(10, TimeUnit.SECONDS));
                            }
                            return invocation.callRealMethod();
                        })
                .when(callSpy)
                .getName();
        return executor.submit(
                () ->
                        toolkit.callTool(ToolCallParam.builder().toolUseBlock(callSpy).build())
                                .block(Duration.ofSeconds(5)));
    }

    private static Future<ToolResultBlock> submitPausedCall(
            ExecutorService executor,
            Toolkit toolkit,
            String callId,
            String toolName,
            RuntimeContext runtimeContext) {
        return executor.submit(
                () ->
                        toolkit.callTool(
                                        ToolCallParam.builder()
                                                .toolUseBlock(
                                                        ToolUseBlock.builder()
                                                                .id(callId)
                                                                .name(toolName)
                                                                .input(Map.of())
                                                                .build())
                                                .runtimeContext(runtimeContext)
                                                .build())
                                .block(Duration.ofSeconds(5)));
    }

    private static RuntimeContext pausingAfterResolveContext(
            CountDownLatch entered, CountDownLatch release, boolean pauseAtGrantCheck) {
        RuntimeContext rc = spy(RuntimeContext.empty());
        CountDownLatch once = new CountDownLatch(1);
        Answer<Object> pauseOnce =
                invocation -> {
                    if (once.getCount() > 0) {
                        once.countDown();
                        entered.countDown();
                        assertTrue(release.await(10, TimeUnit.SECONDS));
                    }
                    return invocation.callRealMethod();
                };
        if (pauseAtGrantCheck) {
            doAnswer(pauseOnce).when(rc).get(CapabilitySurface.class);
        } else {
            doAnswer(pauseOnce).when(rc).getAgentState();
        }
        return rc;
    }

    private static final class PausingProbeTool implements AgentTool {
        private final String name;
        private volatile boolean armed;
        private volatile CountDownLatch paused = new CountDownLatch(1);
        private volatile CountDownLatch release = new CountDownLatch(1);

        private PausingProbeTool(String name) {
            this.name = name;
        }

        private void armPause() {
            this.paused = new CountDownLatch(1);
            this.release = new CountDownLatch(1);
            this.armed = true;
        }

        private void awaitPaused() throws InterruptedException {
            assertTrue(paused.await(10, TimeUnit.SECONDS));
        }

        private void releasePaused() {
            release.countDown();
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public String getDescription() {
            if (armed) {
                armed = false;
                paused.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
            return "probe";
        }

        @Override
        public Map<String, Object> getParameters() {
            return Map.of("type", "object", "properties", Map.of());
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            return Mono.just(ToolResultBlock.text("probe"));
        }
    }

    @Test
    void failedRefreshRollbackPreservesConcurrentManualGroupAdditions() {
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().allowToolDeletion(true).build());
        toolkit.registerAgentTool(localTool("conflict_local", "local"));
        toolkit.createToolGroup("group-a", "Inactive A", false);
        toolkit.createToolGroup("group-b", "Inactive B", false);
        toolkit.createToolGroup("manual-active", "Manual Active", true);
        toolkit.createToolGroup("ephemeral-src", "Ephemeral Inactive", false);
        toolkit.createToolGroup("manual-inactive", "Manual Inactive", false);

        AtomicReference<List<McpSchema.Tool>> catalog =
                new AtomicReference<>(List.of(remoteTool("search", "v1")));
        FakeMcpClientWrapper client =
                new FakeMcpClientWrapper("manual-group-mcp", () -> Mono.just(catalog.get()));
        toolkit.registration().mcpClient(client).group("group-a").apply();

        // 1. Manual addToolToGroup completed while refresh is in flight must survive rollback.
        catalog.set(
                List.of(
                        remoteTool("search", "v2"),
                        hookedRemoteTool(
                                "conflict_local",
                                "boom",
                                () -> toolkit.addToolToGroup("manual-active", "search"))));
        assertThrows(
                IllegalStateException.class,
                () -> toolkit.registration().mcpClient(client).group("group-b").apply());
        assertEquals("v1", toolkit.getTool("search").getDescription());
        assertEquals(Set.of("group-a", "manual-active"), toolkit.getToolGroupsOf("search"));
        assertTrue(
                toolkit.getToolSchemas().stream().anyMatch(s -> "search".equals(s.getName())),
                "surviving manual-active membership must keep tool exposed");

        // 2. Target group already manually attached before refresh must not be stripped on
        // rollback.
        toolkit.addToolToGroup("group-b", "search");
        catalog.set(List.of(remoteTool("search", "v2"), remoteTool("conflict_local", "boom")));
        assertThrows(
                IllegalStateException.class,
                () -> toolkit.registration().mcpClient(client).group("group-b").apply());
        assertEquals(
                Set.of("group-a", "manual-active", "group-b"), toolkit.getToolGroupsOf("search"));

        // 3. Prior registration group deleted during refresh while concurrent manual inactive group
        // was added keeps restored v1 bound under the surviving manual inactive group.
        AtomicReference<List<McpSchema.Tool>> migratedCatalog =
                new AtomicReference<>(List.of(remoteTool("migrated", "v1")));
        FakeMcpClientWrapper migratedClient =
                new FakeMcpClientWrapper("migrated-mcp", () -> Mono.just(migratedCatalog.get()));
        toolkit.registration().mcpClient(migratedClient).group("ephemeral-src").apply();

        migratedCatalog.set(
                List.of(
                        remoteTool("migrated", "v2"),
                        hookedRemoteTool(
                                "conflict_local",
                                "boom",
                                () -> {
                                    toolkit.addToolToGroup("manual-inactive", "migrated");
                                    toolkit.removeToolGroups(List.of("ephemeral-src"));
                                })));
        assertThrows(
                IllegalStateException.class,
                () -> toolkit.registration().mcpClient(migratedClient).group("group-b").apply());
        assertEquals("v1", toolkit.getTool("migrated").getDescription());
        assertEquals(Set.of("manual-inactive"), toolkit.getToolGroupsOf("migrated"));
        assertFalse(
                toolkit.getToolSchemas().stream().anyMatch(s -> "migrated".equals(s.getName())));
    }

    @Test
    void rollbackAndRefreshRemainScopedToOriginalToolGroupInstances() {
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().allowToolDeletion(true).build());
        toolkit.registerAgentTool(localTool("conflict_local", "local"));
        toolkit.createToolGroup("recreated-a", "Original Inactive A", false);
        toolkit.createToolGroup("group-b", "Inactive B", false);
        toolkit.createToolGroup("keep-inactive", "Keep Inactive", false);
        toolkit.createToolGroup("recreated-b", "Original Inactive B", false);

        // 1. Deleted + recreated prior group A must not receive rolled-back inactive tool.
        AtomicReference<List<McpSchema.Tool>> catalogA =
                new AtomicReference<>(List.of(remoteTool("doomed_tool", "v1")));
        FakeMcpClientWrapper clientA =
                new FakeMcpClientWrapper("recreated-a-mcp", () -> Mono.just(catalogA.get()));
        toolkit.registration().mcpClient(clientA).group("recreated-a").apply();

        catalogA.set(
                List.of(
                        remoteTool("doomed_tool", "v2"),
                        hookedRemoteTool(
                                "conflict_local",
                                "boom",
                                () -> {
                                    toolkit.removeToolGroups(List.of("recreated-a"));
                                    toolkit.createToolGroup("recreated-a", "New Active A", true);
                                })));
        assertThrows(
                IllegalStateException.class,
                () -> toolkit.registration().mcpClient(clientA).group("group-b").apply());
        assertNull(toolkit.getTool("doomed_tool"));
        assertFalse(
                toolkit.getToolSchemas().stream().anyMatch(s -> "doomed_tool".equals(s.getName())));

        // 2. Deleted + recreated target group B with explicit manual addition must survive
        // rollback when another group keeps the tool registered; and recreating old A with an
        // explicit manual addition must survive a subsequent succeeding refresh.
        toolkit.createToolGroup("ephemeral-a", "Old Reg Group", false);
        AtomicReference<List<McpSchema.Tool>> catalogB =
                new AtomicReference<>(List.of(remoteTool("kept_tool", "v1")));
        FakeMcpClientWrapper clientB =
                new FakeMcpClientWrapper("recreated-b-mcp", () -> Mono.just(catalogB.get()));
        toolkit.registration().mcpClient(clientB).group("ephemeral-a").apply();
        toolkit.addToolToGroup("keep-inactive", "kept_tool");

        catalogB.set(
                List.of(
                        remoteTool("kept_tool", "v2"),
                        hookedRemoteTool(
                                "conflict_local",
                                "boom",
                                () -> {
                                    toolkit.removeToolGroups(List.of("recreated-b"));
                                    toolkit.createToolGroup("recreated-b", "New Active B", true);
                                    toolkit.addToolToGroup("recreated-b", "kept_tool");
                                })));
        assertThrows(
                IllegalStateException.class,
                () -> toolkit.registration().mcpClient(clientB).group("recreated-b").apply());
        assertEquals("v1", toolkit.getTool("kept_tool").getDescription());
        assertEquals(
                Set.of("ephemeral-a", "keep-inactive", "recreated-b"),
                toolkit.getToolGroupsOf("kept_tool"));

        toolkit.removeToolGroups(List.of("ephemeral-a"));
        toolkit.createToolGroup("ephemeral-a", "Recreated Active A", true);
        toolkit.addToolToGroup("ephemeral-a", "kept_tool");
        catalogB.set(List.of(remoteTool("kept_tool", "v2")));
        toolkit.registration().mcpClient(clientB).group("group-b").apply();
        assertEquals("v2", toolkit.getTool("kept_tool").getDescription());
        assertEquals(
                Set.of("keep-inactive", "recreated-b", "ephemeral-a", "group-b"),
                toolkit.getToolGroupsOf("kept_tool"));
    }

    @Test
    void copyToolkitNeverExposesInactiveToolRetiredOrRemovedConcurrently() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Toolkit source = new Toolkit(ToolkitConfig.builder().allowToolDeletion(true).build());
            source.createToolGroup("inactive", "Inactive", false);

            AtomicReference<List<McpSchema.Tool>> catalog =
                    new AtomicReference<>(List.of(remoteTool("retired_secret", "v1")));
            FakeMcpClientWrapper client =
                    new FakeMcpClientWrapper("copy-race-mcp", () -> Mono.just(catalog.get()));
            source.registration().mcpClient(client).group("inactive").apply();

            CountDownLatch enteredExclusion = new CountDownLatch(1);
            CountDownLatch releaseExclusion = new CountDownLatch(1);
            AgentTool pausingExcluded =
                    new AgentTool() {
                        @Override
                        public String getName() {
                            enteredExclusion.countDown();
                            try {
                                assertTrue(releaseExclusion.await(10, TimeUnit.SECONDS));
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError(e);
                            }
                            return "unrelated_excluded";
                        }

                        @Override
                        public String getDescription() {
                            return "excluded";
                        }

                        @Override
                        public Map<String, Object> getParameters() {
                            return Map.of("type", "object", "properties", Map.of());
                        }

                        @Override
                        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                            return Mono.just(ToolResultBlock.text("excluded"));
                        }
                    };

            Future<Toolkit> copiedFuture =
                    executor.submit(() -> source.copyExcludingTools(List.of(pausingExcluded)));
            assertTrue(enteredExclusion.await(10, TimeUnit.SECONDS));

            // Empty-catalog refresh retires "retired_secret" between registry and group reads.
            catalog.set(List.of());
            source.registration().mcpClient(client).group("inactive").apply();
            assertNull(source.getTool("retired_secret"));

            releaseExclusion.countDown();
            Toolkit copied = copiedFuture.get(10, TimeUnit.SECONDS);

            assertFalse(
                    copied.getToolSchemas().stream()
                            .anyMatch(s -> "retired_secret".equals(s.getName())),
                    "copied toolkit must not advertise retired inactive tool as ungrouped");

            // Also cover Toolkit.copy() racing mid-removal (empty-catalog retirement &
            // removeToolGroups) paused inside ToolGroup.removeTool.
            PausingToolGroup pausingGroup = new PausingToolGroup("pausing-inactive");
            source.registerToolGroup(pausingGroup);
            catalog.set(List.of(remoteTool("retired_mid_copy", "v1")));
            source.registration().mcpClient(client).group("pausing-inactive").apply();

            pausingGroup.pauseNextRemovalOf("retired_mid_copy");
            catalog.set(List.of());
            Future<?> retiring =
                    executor.submit(
                            () ->
                                    source.registration()
                                            .mcpClient(client)
                                            .group("pausing-inactive")
                                            .apply());
            ExecutorService copyRunner = Executors.newSingleThreadExecutor();
            try {
                pausingGroup.awaitPaused();
                Future<Toolkit> midCopy = copyRunner.submit(source::copy);
                pausingGroup.releasePaused();
                retiring.get(10, TimeUnit.SECONDS);
                Toolkit copiedDuringRetire = midCopy.get(10, TimeUnit.SECONDS);
                assertNull(copiedDuringRetire.getTool("retired_mid_copy"));
                assertFalse(
                        copiedDuringRetire.getToolSchemas().stream()
                                .anyMatch(s -> "retired_mid_copy".equals(s.getName())));

                // Same for removeToolGroups deleting an inactive group ("doomed-g1") before
                // toolRegistry.removeTools runs.
                source.createToolGroup("doomed-g1", "Doomed Inactive", false);
                catalog.set(List.of(remoteTool("group_removed_secret", "v1")));
                source.registration().mcpClient(client).group("doomed-g1").apply();
                pausingGroup.pauseNextGetTools();
                Future<?> groupRemoval =
                        executor.submit(
                                () ->
                                        source.removeToolGroups(
                                                List.of("doomed-g1", "pausing-inactive")));
                pausingGroup.awaitPaused();
                assertFalse(
                        source.getToolSchemas().stream()
                                .anyMatch(s -> "group_removed_secret".equals(s.getName())));
                Future<Toolkit> midGroupRemovalCopy = copyRunner.submit(source::copy);
                pausingGroup.releasePaused();
                groupRemoval.get(10, TimeUnit.SECONDS);
                Toolkit copiedDuringGroupRemoval = midGroupRemovalCopy.get(10, TimeUnit.SECONDS);
                assertNull(copiedDuringGroupRemoval.getTool("group_removed_secret"));
                assertFalse(
                        copiedDuringGroupRemoval.getToolSchemas().stream()
                                .anyMatch(s -> "group_removed_secret".equals(s.getName())));

                // Re-registering the orphaned name concurrently with removeToolGroups must wait for
                // atomic removal rather than hitting a tombstone duplicate-registration error.
                source.createToolGroup("doomed-g2", "Doomed Inactive 2", false);
                source.registerToolGroup(pausingGroup);
                catalog.set(List.of(remoteTool("rebound_after_drop", "v1")));
                source.registration().mcpClient(client).group("doomed-g2").apply();
                pausingGroup.pauseNextGetTools();
                Future<?> secondGroupRemoval =
                        executor.submit(
                                () ->
                                        source.removeToolGroups(
                                                List.of("doomed-g2", "pausing-inactive")));
                pausingGroup.awaitPaused();
                Future<?> rebound =
                        copyRunner.submit(
                                () ->
                                        source.registerAgentTool(
                                                localTool("rebound_after_drop", "fresh local")));
                pausingGroup.releasePaused();
                secondGroupRemoval.get(10, TimeUnit.SECONDS);
                rebound.get(10, TimeUnit.SECONDS);
                assertEquals("fresh local", source.getTool("rebound_after_drop").getDescription());

                // Concurrent Toolkit.copy() during active refresh (v1 -> v2) and rollback (v2 ->
                // v1) must never observe a transiently-removed live tool.
                source.registerAgentTool(localTool("conflict_copy", "local"));
                source.createToolGroup("active-a", "Active A", true);
                source.createToolGroup("active-b", "Active B", true);
                AtomicReference<List<McpSchema.Tool>> liveCatalog =
                        new AtomicReference<>(List.of(remoteTool("live_refresh", "v1")));
                FakeMcpClientWrapper liveClient =
                        new FakeMcpClientWrapper(
                                "live-copy-mcp", () -> Mono.just(liveCatalog.get()));
                source.registration().mcpClient(liveClient).group("active-a").apply();

                AtomicBoolean keepRefreshing = new AtomicBoolean(true);
                Future<?> refresher =
                        executor.submit(
                                () -> {
                                    for (int i = 0; keepRefreshing.get() && i < 60; i++) {
                                        liveCatalog.set(
                                                List.of(remoteTool("live_refresh", "v2-" + i)));
                                        source.registration()
                                                .mcpClient(liveClient)
                                                .group("active-b")
                                                .apply();
                                        liveCatalog.set(
                                                List.of(
                                                        remoteTool("live_refresh", "v3-" + i),
                                                        remoteTool("conflict_copy", "boom")));
                                        assertThrows(
                                                IllegalStateException.class,
                                                () ->
                                                        source.registration()
                                                                .mcpClient(liveClient)
                                                                .group("active-a")
                                                                .apply());
                                    }
                                });
                for (int i = 0; i < 100; i++) {
                    Toolkit snapshot = source.copy();
                    assertNotNull(
                            snapshot.getTool("live_refresh"),
                            "concurrent copy() must never drop an active refreshing/rolling-back"
                                    + " tool");
                    assertTrue(
                            snapshot.getToolSchemas().stream()
                                    .anyMatch(s -> "live_refresh".equals(s.getName())));
                }
                keepRefreshing.set(false);
                refresher.get(10, TimeUnit.SECONDS);
            } finally {
                pausingGroup.releasePaused();
                copyRunner.shutdownNow();
                copyRunner.awaitTermination(5, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static final class PausingToolGroup extends ToolGroup {
        private volatile String targetTool;
        private volatile boolean pauseGetTools;
        private volatile CountDownLatch paused = new CountDownLatch(1);
        private volatile CountDownLatch release = new CountDownLatch(1);

        private PausingToolGroup(String name) {
            super(name, "Pausing inactive group", false, ToolGroupScope.META, Set.of());
        }

        private void pauseNextRemovalOf(String toolName) {
            this.paused = new CountDownLatch(1);
            this.release = new CountDownLatch(1);
            this.targetTool = toolName;
        }

        private void pauseNextGetTools() {
            this.paused = new CountDownLatch(1);
            this.release = new CountDownLatch(1);
            this.pauseGetTools = true;
        }

        private void awaitPaused() throws InterruptedException {
            assertTrue(paused.await(10, TimeUnit.SECONDS));
        }

        private void releasePaused() {
            release.countDown();
        }

        @Override
        public Set<String> getTools() {
            Set<String> snapshot = super.getTools();
            if (pauseGetTools) {
                pauseGetTools = false;
                paused.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
            return snapshot;
        }

        @Override
        public void removeTool(String toolName) {
            super.removeTool(toolName);
            if (toolName.equals(targetTool)) {
                targetTool = null;
                paused.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }
        }
    }

    private static McpSchema.Tool hookedRemoteTool(
            String name, String description, Runnable onCreateTool) {
        AtomicInteger calls = new AtomicInteger();
        McpSchema.Tool tool = mock(McpSchema.Tool.class);
        when(tool.name()).thenReturn(name);
        when(tool.inputSchema()).thenReturn(Map.of("type", "object", "properties", Map.of()));
        when(tool.description())
                .thenAnswer(
                        invocation -> {
                            if (calls.incrementAndGet() == 1) {
                                onCreateTool.run();
                            }
                            return description;
                        });
        return tool;
    }

    /**
     * Fires strictly on the 2nd {@code entrySet()} read: pass 1 in {@code McpClientManager.createTool}
     * reads {@code keySet()} (1st read), then {@code Toolkit.registerAgentTool} runs {@code
     * validateGroupExists}, and {@code new RegisteredToolFunction(...)} copies presets (2nd read)
     * right before entering {@code ToolRegistry.compute}.
     */
    private static Map<String, Object> afterValidatePresetHook(Runnable afterValidate) {
        AtomicInteger reads = new AtomicInteger();
        return new AbstractMap<>() {
            @Override
            public Set<Entry<String, Object>> entrySet() {
                if (reads.incrementAndGet() == 2) {
                    afterValidate.run();
                }
                return Set.of();
            }
        };
    }

    private static Map<String, Object> pausingPresetMap(
            CountDownLatch entered, CountDownLatch release) {
        CountDownLatch once = new CountDownLatch(1);
        return new AbstractMap<>() {
            @Override
            public Set<Entry<String, Object>> entrySet() {
                if (once.getCount() > 0) {
                    once.countDown();
                    entered.countDown();
                    try {
                        assertTrue(release.await(10, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }
                return Set.of();
            }
        };
    }

    private static final class RecordingToolGroup extends ToolGroup {
        private final AtomicInteger removeCalls = new AtomicInteger();

        private RecordingToolGroup(String name) {
            super(name, "Recording inactive group", false, ToolGroupScope.META, Set.of());
        }

        @Override
        public void removeTool(String toolName) {
            removeCalls.incrementAndGet();
            super.removeTool(toolName);
        }

        private void resetCounts() {
            removeCalls.set(0);
        }

        private int removeCalls() {
            return removeCalls.get();
        }
    }

    private static McpSchema.Tool remoteTool(String name, String description) {
        return McpSchema.Tool.builder(name, Map.of("type", "object", "properties", Map.of()))
                .description(description)
                .build();
    }

    private static AgentTool localTool(String name, String description) {
        return new AgentTool() {
            @Override
            public String getName() {
                return name;
            }

            @Override
            public String getDescription() {
                return description;
            }

            @Override
            public Map<String, Object> getParameters() {
                return Map.of("type", "object", "properties", Map.of());
            }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                return Mono.just(ToolResultBlock.text(description));
            }
        };
    }

    private static final class FakeMcpClientWrapper extends McpClientWrapper {
        private final Supplier<Mono<List<McpSchema.Tool>>> listToolsSupplier;
        private final AtomicInteger closeCount = new AtomicInteger();
        private final AtomicInteger callCount = new AtomicInteger();

        private FakeMcpClientWrapper(
                String name, Supplier<Mono<List<McpSchema.Tool>>> listToolsSupplier) {
            super(name);
            this.listToolsSupplier = listToolsSupplier;
        }

        @Override
        public Mono<Void> initialize() {
            initialized = true;
            return Mono.empty();
        }

        @Override
        public Mono<List<McpSchema.Tool>> listTools() {
            return listToolsSupplier.get();
        }

        @Override
        public Mono<McpSchema.CallToolResult> callTool(
                String toolName, Map<String, Object> arguments) {
            return callTool(toolName, arguments, null);
        }

        @Override
        public Mono<McpSchema.CallToolResult> callTool(
                String toolName, Map<String, Object> arguments, Map<String, Object> meta) {
            callCount.incrementAndGet();
            return Mono.just(
                    McpSchema.CallToolResult.builder().content(List.of()).isError(false).build());
        }

        @Override
        public void close() {
            initialized = false;
            closeCount.incrementAndGet();
        }

        int closeCount() {
            return closeCount.get();
        }

        int callCount() {
            return callCount.get();
        }
    }
}
