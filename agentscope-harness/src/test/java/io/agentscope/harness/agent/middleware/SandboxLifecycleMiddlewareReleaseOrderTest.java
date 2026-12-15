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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.sandbox.AbstractBaseSandbox;
import io.agentscope.harness.agent.sandbox.ExecResult;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxAcquireResult;
import io.agentscope.harness.agent.sandbox.SandboxClient;
import io.agentscope.harness.agent.sandbox.SandboxClientOptions;
import io.agentscope.harness.agent.sandbox.SandboxContext;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxLease;
import io.agentscope.harness.agent.sandbox.SandboxManager;
import io.agentscope.harness.agent.sandbox.SandboxState;
import io.agentscope.harness.agent.sandbox.SessionSandboxStateStore;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshot;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for {@link SandboxLifecycleMiddleware} lifecycle ordering: {@code
 * releaseForCall} must release before persisting session state, and {@code acquireForCall} must
 * clean up without stopping/persisting when sandbox startup fails.
 */
class SandboxLifecycleMiddlewareReleaseOrderTest {

    @Test
    void releaseRunsBeforePersistAndSeesStopMutations() {
        List<String> order = new ArrayList<>();
        AtomicBoolean stopMutation = new AtomicBoolean(false);
        AtomicBoolean mutationVisibleAtPersist = new AtomicBoolean(false);

        RecordingSandbox sandbox = new RecordingSandbox(stopMutation);
        RecordingLease lease = new RecordingLease();
        SessionSandboxStateStore stateStore = mock(SessionSandboxStateStore.class);
        when(stateStore.getAgentId()).thenReturn("order-agent");
        SandboxManager manager =
                new SandboxManager(mock(SandboxClient.class), stateStore, "order-agent") {
                    @Override
                    public SandboxAcquireResult acquire(
                            SandboxContext sandboxContext, RuntimeContext runtimeContext) {
                        return SandboxAcquireResult.selfManaged(sandbox, lease);
                    }

                    @Override
                    public void release(SandboxAcquireResult result) {
                        order.add("release");
                        try {
                            result.getSandbox().stop();
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }

                    @Override
                    public void persistState(
                            SandboxAcquireResult result,
                            SandboxContext sandboxContext,
                            RuntimeContext runtimeContext) {
                        order.add("persist");
                        mutationVisibleAtPersist.set(stopMutation.get());
                    }
                };

        SandboxLifecycleMiddleware mw =
                new SandboxLifecycleMiddleware(manager, new SandboxBackedFilesystem());
        RuntimeContext ctx =
                RuntimeContext.builder()
                        .sessionId("s1")
                        .put(SandboxContext.class, SandboxContext.builder().build())
                        .build();

        mw.acquireForCall(ctx);
        RuntimeContext copied = RuntimeContext.builder(ctx).build();
        SandboxAcquireResult acquired = copied.get(SandboxAcquireResult.class);
        mw.releaseForCall(ctx);
        assertTrue(acquired.isReleased(), "native execution context copies must see release");
        mw.releaseForCall(copied);

        assertEquals(
                List.of("release", "persist"),
                order,
                "release and persist must run once, even with copied runtime contexts");
        assertTrue(
                mutationVisibleAtPersist.get(),
                "mutations made during stop must be visible to the persist below");
        assertTrue(lease.closed, "release must close the call's own lease");
    }

    @Test
    void stopFailureStillPersistsStateRolledBackByStop() throws Exception {
        List<String> order = new ArrayList<>();
        SimpleState state = new SimpleState();
        FailingStopSandbox sandbox = new FailingStopSandbox(state, order);
        RecordingLease lease = new RecordingLease();

        SandboxClient<SandboxClientOptions> client = mock(SandboxClient.class);
        when(client.serializeState(any())).thenAnswer(invocation -> state.snapshotIds.toString());
        List<String> persisted = new ArrayList<>();
        SessionSandboxStateStore store = mock(SessionSandboxStateStore.class);
        when(store.getAgentId()).thenReturn("order-agent");
        doAnswer(
                        invocation -> {
                            order.add("persist");
                            persisted.add(invocation.getArgument(1));
                            return null;
                        })
                .when(store)
                .save(any(), any());
        SandboxManager manager = new SandboxManager(client, store, "order-agent");

        SandboxLifecycleMiddleware mw =
                new SandboxLifecycleMiddleware(manager, new SandboxBackedFilesystem());
        RuntimeContext ctx =
                RuntimeContext.builder()
                        .sessionId("s1")
                        .put(SandboxContext.class, SandboxContext.builder().build())
                        .put(
                                SandboxAcquireResult.class,
                                SandboxAcquireResult.selfManaged(sandbox, lease))
                        .build();

        mw.releaseForCall(ctx);

        assertEquals(
                List.of("stop", "shutdown", "persist"),
                order,
                "a failing stop must not skip shutdown or the state persist that follows release");
        assertEquals(
                List.of("[snap-old]"),
                persisted,
                "the record as revised by the failed stop is what reaches the store");
        assertTrue(lease.closed, "release must close the call's own lease");
    }

    @Test
    void failedStartDiscardsThenReleasesSelfManagedSandbox() throws Exception {
        List<String> lifecycle = new ArrayList<>();
        IOException startFailure = new IOException("snapshot restore failed");
        FailingStartSandbox sandbox = new FailingStartSandbox(lifecycle, startFailure, null);
        RecordingLease lease = new RecordingLease();

        SandboxClient<SandboxClientOptions> client = mock(SandboxClient.class);
        when(client.create(any(), any(), any())).thenReturn(sandbox);
        SessionSandboxStateStore store = mock(SessionSandboxStateStore.class);
        when(store.getAgentId()).thenReturn("order-agent");
        when(store.load(any())).thenReturn(Optional.empty());
        SandboxManager manager = new SandboxManager(client, store, "order-agent", key -> lease);

        SandboxLifecycleMiddleware mw =
                new SandboxLifecycleMiddleware(manager, new SandboxBackedFilesystem());
        RuntimeContext ctx =
                RuntimeContext.builder()
                        .sessionId("s-fail")
                        .put(SandboxContext.class, SandboxContext.builder().build())
                        .build();

        RuntimeException thrown =
                assertThrows(RuntimeException.class, () -> mw.acquireForCall(ctx));

        assertSame(startFailure, thrown.getCause());
        assertEquals(
                List.of("start", "cleanup", "stop", "shutdown"),
                lifecycle,
                "failed start must reclaim its allocation before applying the release policy");
        assertTrue(lease.closed, "failed start must still close the call's lease");
        assertNull(ctx.get(SandboxAcquireResult.class));
        verify(store, never()).save(any(), any());

        mw.releaseForCall(ctx);
        assertEquals(List.of("start", "cleanup", "stop", "shutdown"), lifecycle);
        verify(store, never()).save(any(), any());
    }

    @Test
    void failedStartDoesNotStopOrShutdownUserManagedSandbox() throws Exception {
        List<String> lifecycle = new ArrayList<>();
        IOException startFailure = new IOException("snapshot restore failed");
        FailingStartSandbox external = new FailingStartSandbox(lifecycle, startFailure, null);

        SandboxClient<SandboxClientOptions> client = mock(SandboxClient.class);
        SessionSandboxStateStore store = mock(SessionSandboxStateStore.class);
        when(store.getAgentId()).thenReturn("order-agent");
        SandboxManager manager = new SandboxManager(client, store, "order-agent");

        SandboxLifecycleMiddleware mw =
                new SandboxLifecycleMiddleware(manager, new SandboxBackedFilesystem());
        RuntimeContext ctx =
                RuntimeContext.builder()
                        .sessionId("s-ext-fail")
                        .put(
                                SandboxContext.class,
                                SandboxContext.builder().externalSandbox(external).build())
                        .build();

        RuntimeException thrown =
                assertThrows(RuntimeException.class, () -> mw.acquireForCall(ctx));

        assertSame(startFailure, thrown.getCause());
        assertEquals(List.of("start"), lifecycle);
        assertNull(ctx.get(SandboxAcquireResult.class));
    }

    @Test
    void failedStartClosesLeaseAndPreservesStartupFailureWhenShutdownThrows() throws Exception {
        List<String> lifecycle = new ArrayList<>();
        IOException startFailure = new IOException("snapshot restore failed");
        IOException shutdownFailure = new IOException("shutdown failed");
        FailingStartSandbox sandbox =
                new FailingStartSandbox(lifecycle, startFailure, shutdownFailure);
        RecordingLease lease = new RecordingLease();

        SandboxClient<SandboxClientOptions> client = mock(SandboxClient.class);
        when(client.create(any(), any(), any())).thenReturn(sandbox);
        SessionSandboxStateStore store = mock(SessionSandboxStateStore.class);
        when(store.getAgentId()).thenReturn("order-agent");
        when(store.load(any())).thenReturn(Optional.empty());
        SandboxManager manager = new SandboxManager(client, store, "order-agent", key -> lease);

        SandboxLifecycleMiddleware mw =
                new SandboxLifecycleMiddleware(manager, new SandboxBackedFilesystem());
        RuntimeContext ctx =
                RuntimeContext.builder()
                        .sessionId("s-shutdown-fail")
                        .put(SandboxContext.class, SandboxContext.builder().build())
                        .build();

        RuntimeException thrown =
                assertThrows(RuntimeException.class, () -> mw.acquireForCall(ctx));

        assertSame(startFailure, thrown.getCause());
        assertEquals(List.of("start", "cleanup", "stop", "shutdown"), lifecycle);
        assertTrue(lease.closed);
    }

    @Test
    void postStartFailureReleasesStartedSandbox() throws Exception {
        List<String> lifecycle = new ArrayList<>();
        FailingStartSandbox sandbox = new FailingStartSandbox(lifecycle, null, null);
        RecordingLease lease = new RecordingLease();

        SandboxClient<SandboxClientOptions> client = mock(SandboxClient.class);
        when(client.create(any(), any(), any())).thenReturn(sandbox);
        SessionSandboxStateStore store = mock(SessionSandboxStateStore.class);
        when(store.getAgentId()).thenReturn("order-agent");
        when(store.load(any())).thenReturn(Optional.empty());
        SandboxManager manager = new SandboxManager(client, store, "order-agent", key -> lease);

        SandboxBackedFilesystem filesystemProxy = mock(SandboxBackedFilesystem.class);
        IllegalStateException bindFailure = new IllegalStateException("bind failed");
        doThrow(bindFailure).when(filesystemProxy).setSandbox(sandbox);

        SandboxLifecycleMiddleware mw = new SandboxLifecycleMiddleware(manager, filesystemProxy);
        RuntimeContext ctx =
                RuntimeContext.builder()
                        .sessionId("s-post-start-fail")
                        .put(SandboxContext.class, SandboxContext.builder().build())
                        .build();

        RuntimeException thrown =
                assertThrows(RuntimeException.class, () -> mw.acquireForCall(ctx));

        assertSame(bindFailure, thrown.getCause());
        assertEquals(List.of("start", "stop", "shutdown"), lifecycle);
        assertTrue(lease.closed);
        assertNull(ctx.get(SandboxAcquireResult.class));
    }

    @Test
    void failedStartInMiddlewarePreservesAbstractBaseSandboxSnapshot() throws Exception {
        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);
        when(snapshot.isRestorable()).thenReturn(true);
        when(snapshot.isPersistenceEnabled()).thenReturn(true);
        when(snapshot.restore()).thenThrow(new IOException("snapshot store timeout"));
        SandboxState state = new SandboxState() {};
        state.setWorkspaceSpec(new WorkspaceSpec());
        state.setWorkspaceRootReady(false);
        state.setSnapshot(snapshot);
        AbstractBaseSandbox sandbox =
                mock(
                        AbstractBaseSandbox.class,
                        withSettings().useConstructor(state).defaultAnswer(CALLS_REAL_METHODS));
        RecordingLease lease = new RecordingLease();

        SandboxClient<SandboxClientOptions> client = mock(SandboxClient.class);
        when(client.create(any(), any(), any())).thenReturn(sandbox);
        SessionSandboxStateStore store = mock(SessionSandboxStateStore.class);
        when(store.getAgentId()).thenReturn("order-agent");
        when(store.load(any())).thenReturn(Optional.empty());
        SandboxManager manager = new SandboxManager(client, store, "order-agent", key -> lease);

        SandboxLifecycleMiddleware mw =
                new SandboxLifecycleMiddleware(manager, new SandboxBackedFilesystem());
        RuntimeContext ctx =
                RuntimeContext.builder()
                        .sessionId("s-e2e-fail")
                        .put(SandboxContext.class, SandboxContext.builder().build())
                        .build();

        RuntimeException thrown =
                assertThrows(RuntimeException.class, () -> mw.acquireForCall(ctx));

        assertInstanceOf(SandboxException.WorkspaceStartException.class, thrown.getCause());
        verify(sandbox).stop();
        verify(snapshot, never()).persist(any());
        verify(sandbox).shutdown();
        verify(store, never()).save(any(), any());
        assertTrue(lease.closed);
    }

    /** {@link Sandbox} that records lifecycle invocations and optionally fails on start/shutdown. */
    private static final class FailingStartSandbox implements Sandbox {

        private final List<String> lifecycle;
        private final IOException startFailure;
        private final IOException shutdownFailure;
        private boolean running;

        FailingStartSandbox(
                List<String> lifecycle, IOException startFailure, IOException shutdownFailure) {
            this.lifecycle = lifecycle;
            this.startFailure = startFailure;
            this.shutdownFailure = shutdownFailure;
        }

        @Override
        public void start() throws IOException {
            lifecycle.add("start");
            if (startFailure != null) {
                throw startFailure;
            }
            running = true;
        }

        @Override
        public void stop() {
            lifecycle.add("stop");
            running = false;
        }

        @Override
        public void cleanupAfterStartFailure() {
            lifecycle.add("cleanup");
        }

        @Override
        public void shutdown() throws IOException {
            lifecycle.add("shutdown");
            if (shutdownFailure != null) {
                throw shutdownFailure;
            }
        }

        @Override
        public void close() {}

        @Override
        public boolean isRunning() {
            return running;
        }

        @Override
        public SandboxState getState() {
            return null;
        }

        @Override
        public ExecResult exec(
                RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
            return new ExecResult(0, "", "", false);
        }

        @Override
        public InputStream persistWorkspace() {
            return InputStream.nullInputStream();
        }

        @Override
        public void hydrateWorkspace(InputStream archive) {}
    }

    /**
     * Minimal {@link SandboxState} whose persisted payload is its snapshot record, mirroring how
     * the E2B backend keeps the ids of the snapshots it created.
     */
    private static final class SimpleState extends SandboxState {

        private final List<String> snapshotIds = new ArrayList<>(List.of("snap-old"));
    }

    /**
     * {@link Sandbox} whose stop rolls its record back and then fails, as the E2B backend does when
     * the workspace archive cannot be persisted.
     */
    private static final class FailingStopSandbox implements Sandbox {

        private final SimpleState state;
        private final List<String> order;

        FailingStopSandbox(SimpleState state, List<String> order) {
            this.state = state;
            this.order = order;
        }

        @Override
        public void start() {}

        @Override
        public void stop() throws IOException {
            order.add("stop");
            state.snapshotIds.add("snap-new"); // recorded before the archive is persisted
            state.snapshotIds.remove("snap-new"); // rolled back: the archive never landed
            throw new IOException("workspace archive persist failed");
        }

        @Override
        public void shutdown() {
            order.add("shutdown");
        }

        @Override
        public void close() {}

        @Override
        public boolean isRunning() {
            return true;
        }

        @Override
        public SandboxState getState() {
            return state;
        }

        @Override
        public ExecResult exec(
                RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
            return new ExecResult(0, "", "", false);
        }

        @Override
        public InputStream persistWorkspace() {
            return InputStream.nullInputStream();
        }

        @Override
        public void hydrateWorkspace(InputStream archive) {}
    }

    /** Minimal {@link Sandbox} that records its stop as a shared mutation. */
    private static final class RecordingSandbox implements Sandbox {

        private final AtomicBoolean stopMutation;

        RecordingSandbox(AtomicBoolean stopMutation) {
            this.stopMutation = stopMutation;
        }

        @Override
        public void start() {}

        @Override
        public void stop() {
            stopMutation.set(true);
        }

        @Override
        public void close() {}

        @Override
        public boolean isRunning() {
            return true;
        }

        @Override
        public SandboxState getState() {
            return null;
        }

        @Override
        public ExecResult exec(
                RuntimeContext runtimeContext, String command, Integer timeoutSeconds) {
            return new ExecResult(0, "", "", false);
        }

        @Override
        public InputStream persistWorkspace() {
            return InputStream.nullInputStream();
        }

        @Override
        public void hydrateWorkspace(InputStream archive) {}
    }

    /** {@link SandboxLease} that records whether it was closed. */
    private static final class RecordingLease implements SandboxLease {

        volatile boolean closed;

        @Override
        public void close() {
            closed = true;
        }
    }
}
