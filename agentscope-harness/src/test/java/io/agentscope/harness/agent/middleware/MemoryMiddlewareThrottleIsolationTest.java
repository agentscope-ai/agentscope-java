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
package io.agentscope.harness.agent.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.model.Model;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.coordination.LocalPeriodicGate;
import io.agentscope.harness.agent.coordination.PeriodicGate;
import io.agentscope.harness.agent.coordination.StoreBackedPeriodicGate;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.memory.MemoryBackgroundTasks;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.agentscope.harness.agent.memory.MemoryConsolidator;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.WorkspaceMode;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Flush and maintenance must retain independent windows when sharing a periodic gate. */
class MemoryMiddlewareThrottleIsolationTest {

    private static final RuntimeContext RC =
            RuntimeContext.builder().userId("alice").sessionId("session-1").build();

    @BeforeEach
    void resetLocalGate() {
        LocalPeriodicGate.clearForTests();
    }

    @AfterEach
    void awaitBackgroundTasks() {
        assertTrue(MemoryBackgroundTasks.awaitQuiescence(5, TimeUnit.SECONDS));
        LocalPeriodicGate.clearForTests();
    }

    static Stream<Arguments> gateConfigurations() {
        return Stream.of(false, true)
                .flatMap(
                        storeBacked ->
                                Arrays.stream(IsolationScope.values())
                                        .flatMap(
                                                scope ->
                                                        Stream.of(false, true)
                                                                .map(
                                                                        maintenanceFirst ->
                                                                                Arguments.of(
                                                                                        storeBacked,
                                                                                        scope,
                                                                                        maintenanceFirst))));
    }

    @ParameterizedTest
    @MethodSource("gateConfigurations")
    void flushAndMaintenanceHaveIndependentWindows(
            boolean storeBacked, IsolationScope scope, boolean maintenanceFirst) {
        PeriodicGate gate =
                storeBacked
                        ? new StoreBackedPeriodicGate(new InMemoryStore())
                        : new LocalPeriodicGate();
        WorkspaceManager workspace = mock(WorkspaceManager.class);
        MemoryConsolidator consolidator = mock(MemoryConsolidator.class);
        when(consolidator.consolidate(RC)).thenReturn(Mono.empty());
        MemoryFlushMiddleware flush = flush(scope, gate);
        MemoryMaintenanceMiddleware maintenance = maintenance(workspace, consolidator, scope, gate);

        if (maintenanceFirst) {
            runMaintenance(maintenance);
            verify(consolidator).consolidate(RC);
            assertTrue(
                    flush.shouldFlushNow(RC), "maintenance must not consume the first flush slot");
        } else {
            assertTrue(flush.shouldFlushNow(RC));
            runMaintenance(maintenance);
            verify(consolidator).consolidate(RC);
        }

        assertFalse(flush.shouldFlushNow(RC), "repeated flush must respect its own gap");
        runMaintenance(maintenance);
        verify(consolidator, times(1)).consolidate(RC);

        // Rebuilding middleware must preserve both windows for the same isolation key.
        assertFalse(flush(scope, gate).shouldFlushNow(RC));
        runMaintenance(maintenance(workspace, consolidator, scope, gate));
        verify(consolidator, times(1)).consolidate(RC);
    }

    private static MemoryFlushMiddleware flush(IsolationScope scope, PeriodicGate gate) {
        return new MemoryFlushMiddleware(
                null,
                null,
                null,
                MemoryConfig.FlushTrigger.throttled(Duration.ofHours(1)),
                scope,
                gate);
    }

    @ParameterizedTest
    @EnumSource(IsolationScope.class)
    void sharedChildClaimsTheParentsMemorySlot(IsolationScope scope) {
        var store = new InMemoryStore();
        var builder =
                HarnessAgent.builder()
                        .agentId("parent")
                        .model(mock(Model.class))
                        .filesystem(
                                new RemoteFilesystemSpec(store).remoteOnly().isolationScope(scope))
                        .subagent(
                                SubagentDeclaration.builder()
                                        .name("private-worker")
                                        .description("Isolated")
                                        .workspaceMode(WorkspaceMode.ISOLATED)
                                        .build())
                        .memory(
                                MemoryConfig.builder()
                                        .flushTrigger(
                                                MemoryConfig.FlushTrigger.throttled(
                                                        Duration.ofHours(1)))
                                        .build());
        RuntimeContext childCall =
                RuntimeContext.builder().userId("alice").sessionId("child").build();
        var entries = builder.buildSubagentEntries(null);
        try (var parent = builder.build();
                var child = child(entries, "general-purpose");
                var isolated = child(entries, "private-worker")) {
            var parentFs = parent.getWorkspaceManager().getFilesystem();
            var childFs = child.getWorkspaceManager().getFilesystem();
            assertTrue(parentFs.write(RC, "memory/probe.md", "shared").isSuccess());
            assertTrue(childFs.exists(childCall, "memory/probe.md"));
            assertFalse(
                    isolated.getWorkspaceManager()
                            .getFilesystem()
                            .exists(childCall, "memory/probe.md"));
            assertTrue(flushOf(parent).shouldFlushNow(RC));
            assertFalse(flushOf(child).shouldFlushNow(childCall));
            assertTrue(flushOf(isolated).shouldFlushNow(childCall));
            assertEquals(
                    maintenanceOf(parent).timerKeyFor(RC),
                    maintenanceOf(child).timerKeyFor(childCall));
            assertEquals(
                    scope == IsolationScope.SESSION, flushOf(parent).shouldFlushNow(childCall));
        }
    }

    private static HarnessAgent child(List<SubagentEntry> entries, String name) {
        return (HarnessAgent)
                entries.stream()
                        .filter(e -> e.name().equals(name))
                        .findFirst()
                        .orElseThrow()
                        .factory()
                        .create(RC);
    }

    private static MemoryMaintenanceMiddleware maintenanceOf(HarnessAgent agent) {
        return agent.getDelegate().getMiddlewares().stream()
                .filter(MemoryMaintenanceMiddleware.class::isInstance)
                .map(MemoryMaintenanceMiddleware.class::cast)
                .findFirst()
                .orElseThrow();
    }

    @Test
    void hostlessCompositeDoesNotRequireARemoteMemoryRoute() {
        var fs = new CompositeFilesystem(mock(AbstractFilesystem.class), Map.of());
        var flush =
                new MemoryFlushMiddleware(
                        new WorkspaceManager(null, fs),
                        null,
                        null,
                        MemoryConfig.FlushTrigger.throttled(Duration.ofHours(1)),
                        IsolationScope.SESSION);
        assertTrue(flush.shouldFlushNow(RC));
        assertFalse(flush.shouldFlushNow(RC));
    }

    private static MemoryFlushMiddleware flushOf(HarnessAgent agent) {
        return agent.getDelegate().getMiddlewares().stream()
                .filter(MemoryFlushMiddleware.class::isInstance)
                .map(MemoryFlushMiddleware.class::cast)
                .findFirst()
                .orElseThrow();
    }

    private static MemoryMaintenanceMiddleware maintenance(
            WorkspaceManager workspace,
            MemoryConsolidator consolidator,
            IsolationScope scope,
            PeriodicGate gate) {
        return new MemoryMaintenanceMiddleware(
                workspace, consolidator, 90, Duration.ofHours(24), scope, gate);
    }

    private static void runMaintenance(MemoryMaintenanceMiddleware middleware) {
        middleware
                .onAgent(
                        null,
                        RC,
                        new AgentInput(List.of()),
                        input -> Flux.just(new AgentEndEvent("reply-1")))
                .collectList()
                .block(Duration.ofSeconds(5));
        assertTrue(
                MemoryBackgroundTasks.awaitQuiescence(5, TimeUnit.SECONDS),
                "maintenance must finish before verifying consolidation");
    }
}
