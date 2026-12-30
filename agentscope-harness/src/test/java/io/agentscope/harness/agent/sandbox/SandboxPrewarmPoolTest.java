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
package io.agentscope.harness.agent.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerFilesystemSpec;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerSandboxClient;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerSandboxClientOptions;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.Disposable;

class SandboxPrewarmPoolTest {
    private final CountDownLatch started = new CountDownLatch(1);
    private final CountDownLatch finish = new CountDownLatch(1);
    private WorkspaceSpec blank;
    private SandboxSnapshotSpec initialSnapshot;
    private boolean fail;
    private final CountDownLatch deleted = new CountDownLatch(1);
    private final AtomicInteger creates = new AtomicInteger();
    private final AtomicInteger deletes = new AtomicInteger();
    private final PrewarmableSandbox first = mock(PrewarmableSandbox.class);
    private final PrewarmableSandbox next = mock(PrewarmableSandbox.class);
    private final DockerSandboxClient client =
            new DockerSandboxClient() {
                @Override
                public Sandbox create(
                        WorkspaceSpec spec,
                        SandboxSnapshotSpec snapshot,
                        DockerSandboxClientOptions options) {
                    if (creates.incrementAndGet() == 1) {
                        blank = spec;
                        initialSnapshot = snapshot;
                        return first;
                    }
                    return next;
                }

                @Override
                public void delete(Sandbox sandbox) {
                    if (sandbox == first) {
                        deletes.incrementAndGet();
                        deleted.countDown();
                    }
                }
            };
    private final DockerFilesystemSpec spec = new DockerFilesystemSpec().client(client);
    private final SandboxContext context = spec.toSandboxContext();
    private static final Duration WAIT = Duration.ofSeconds(10);

    SandboxPrewarmPoolTest() throws Exception {
        doAnswer(
                        call -> {
                            started.countDown();
                            if (!finish.await(10, TimeUnit.SECONDS))
                                throw new IllegalStateException("Build stalled");
                            if (fail) throw new IllegalStateException("Build failed");
                            return null;
                        })
                .when(first)
                .prewarm();
        when(first.isFresh()).thenReturn(true);
        when(next.isFresh()).thenReturn(true);
    }

    @Test
    void attachesWorkspaceOnlyAfterCheckout(@TempDir Path dir) throws Exception {
        SandboxState state = new SandboxState() {};
        state.setSessionId("warm");
        when(first.getState()).thenReturn(state);
        SandboxContext request = spec.toSandboxContext(dir);
        var manager =
                new SandboxManager(
                        client,
                        new SessionSandboxStateStore(new InMemoryAgentStateStore(), "agent"),
                        "agent");
        try {
            manager.startPrewarming(new SandboxPrewarmConfig(1, 1, WAIT), request);
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(blank.getEntries().isEmpty());
            assertNull(initialSnapshot);
            finish.countDown();
            var result = manager.acquireAsync(request, RuntimeContext.empty()).block(WAIT);
            assertSame(first, result.getSandbox());
            assertFalse(state.getWorkspaceSpec().getEntries().isEmpty());
            assertTrue(blank.getEntries().isEmpty());
            manager.release(result);
        } finally {
            finish.countDown();
            manager.close();
        }
    }

    @Test
    void failedReservationYieldsEmptyWithoutRetryLoop() throws Exception {
        fail = true;
        try (var pool = new SandboxPrewarmPool(new SandboxPrewarmConfig(1, 1, WAIT), context)) {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var claim = pool.checkout(context).toFuture();
            finish.countDown();
            assertNull(claim.get(5, TimeUnit.SECONDS));
        } finally {
            finish.countDown();
        }
        assertEquals(1, creates.get());
        verify(first).cleanupAfterStartFailure();
    }

    @Test
    void timeoutStartsOneColdSandboxWithoutCancellingTheBuild() throws Exception {
        var manager =
                new SandboxManager(
                        client,
                        new SessionSandboxStateStore(new InMemoryAgentStateStore(), "agent"),
                        "agent");
        try {
            manager.startPrewarming(new SandboxPrewarmConfig(1, 1, Duration.ZERO), context);
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var result = manager.acquireAsync(context, RuntimeContext.empty()).block(WAIT);
            assertSame(next, result.getSandbox());
            assertEquals(2, creates.get());
            manager.release(result);
        } finally {
            finish.countDown();
            manager.close();
        }
        assertEquals(1, deletes.get());
    }

    @Test
    void staleSandboxIsDeletedOnce() throws Exception {
        when(first.isFresh()).thenReturn(false);
        try (var pool = new SandboxPrewarmPool(new SandboxPrewarmConfig(1, 1, WAIT), context)) {
            finish.countDown();
            assertNull(pool.checkout(context).block(WAIT));
        }
        assertEquals(1, deletes.get());
    }

    @Test
    void incompatibleWorkspaceLeavesTheReservationUntouched() throws Exception {
        SandboxContext other = spec.toSandboxContext();
        try (var pool = new SandboxPrewarmPool(new SandboxPrewarmConfig(1, 1, WAIT), context)) {
            finish.countDown();
            other.getWorkspaceSpec().setRoot("/different");
            assertNull(pool.checkout(other).block(WAIT));
            other.getWorkspaceSpec().setRoot(context.getWorkspaceSpec().getRoot());
            other.getWorkspaceSpec().getEnvironment().put("SESSION", "private");
            assertNull(pool.checkout(other).block(WAIT));
            assertSame(first, pool.checkout(context).block(WAIT));
        }
    }

    @Test
    void reservesOnceAndDoesNotWaitForAnEmptyPool() throws Exception {
        try (var pool = new SandboxPrewarmPool(new SandboxPrewarmConfig(1, 1, WAIT), context)) {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            var claim = pool.checkout(context).toFuture();
            assertFalse(claim.isDone());
            assertNull(pool.checkout(context).block(Duration.ofSeconds(1)));
            assertEquals(1, creates.get());
            finish.countDown();
            assertSame(first, claim.get(5, TimeUnit.SECONDS));
            assertSame(next, pool.checkout(context).block(WAIT));
        } finally {
            finish.countDown();
        }
        assertEquals(0, deletes.get());
    }

    @Test
    void returnsLateBlankSandboxToVacantSlot() throws Exception {
        try (var pool =
                new SandboxPrewarmPool(new SandboxPrewarmConfig(1, 1, Duration.ZERO), context)) {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertNull(pool.checkout(context).block(WAIT));
            finish.countDown();
            reactor.core.publisher.Flux.interval(Duration.ofMillis(5))
                    .filter(t -> pool.readyCount() == 1)
                    .next()
                    .block(WAIT);
            assertSame(first, pool.checkout(context).block(WAIT));
            verify(first, org.mockito.Mockito.times(2)).isFresh();
        }
        assertEquals(0, deletes.get());
    }

    @Test
    void deletesLateSandboxOnceWhenReplacementHasReservedCapacity() throws Exception {
        try (var pool =
                new SandboxPrewarmPool(new SandboxPrewarmConfig(1, 2, Duration.ZERO), context)) {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertNull(pool.checkout(context).block(WAIT));
            finish.countDown();
            assertTrue(deleted.await(5, TimeUnit.SECONDS));
        }
        assertEquals(1, deletes.get());
    }

    @Test
    void closeWaitsForUnclaimedBuildAndDeletesOnlyOnce() throws Exception {
        var pool = new SandboxPrewarmPool(new SandboxPrewarmConfig(1, 1, WAIT), context);
        assertTrue(started.await(5, TimeUnit.SECONDS));
        CompletableFuture<Void> closing = CompletableFuture.runAsync(pool::close);
        finish.countDown();
        closing.get(5, TimeUnit.SECONDS);
        pool.close();
        assertEquals(1, deletes.get());
        verify(first, never()).start();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancellationReleasesGuardBeforeBuildFinishes(boolean streaming, @TempDir Path dir)
            throws Exception {
        CountDownLatch guard = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        spec.prewarm(new SandboxPrewarmConfig(1, 1, WAIT))
                .isolationScope(IsolationScope.USER)
                .executionGuard(
                        key -> {
                            guard.countDown();
                            return released::countDown;
                        });
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("prewarm-test");
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("pool-test")
                        .workspace(dir.toString())
                        .filesystem(spec)
                        .model(model)
                        .stateStore(new InMemoryAgentStateStore())
                        .disableSubagents()
                        .build()) {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            Msg msg = Msg.builder().role(MsgRole.USER).textContent("hi").build();
            RuntimeContext ctx = RuntimeContext.builder().userId("alice").sessionId("s1").build();
            Disposable subscription =
                    streaming
                            ? agent.streamEvents(java.util.List.of(msg), ctx).subscribe()
                            : agent.call(msg, ctx).subscribe();
            try {
                assertTrue(guard.await(5, TimeUnit.SECONDS));
                subscription.dispose();
                assertTrue(released.await(5, TimeUnit.SECONDS));
                assertEquals(1, creates.get());
            } finally {
                finish.countDown();
            }
        }
        assertEquals(1, deletes.get());
    }
}
