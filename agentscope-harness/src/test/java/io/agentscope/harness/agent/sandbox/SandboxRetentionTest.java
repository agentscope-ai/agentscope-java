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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.filesystem.spec.SandboxFilesystemSpec;
import io.agentscope.harness.agent.middleware.SandboxLifecycleMiddleware;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec;
import java.io.IOException;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

class SandboxRetentionTest {
    @SuppressWarnings("unchecked")
    private final SandboxClient<SandboxClientOptions> client = mock(SandboxClient.class);

    private final SessionSandboxStateStore store = mock(SessionSandboxStateStore.class);
    private final SandboxManager manager = createManager();

    private final Sandbox sandbox = mock(Sandbox.class);

    private SandboxManager createManager() {
        when(store.getAgentId()).thenReturn("agent");
        return new SandboxManager(client, store, "agent");
    }

    private SandboxContext context(SandboxReleasePolicy policy) {
        return SandboxContext.builder()
                .isolationScope(IsolationScope.SESSION)
                .releasePolicy(policy)
                .build();
    }

    private RuntimeContext runtime() {
        return RuntimeContext.builder().sessionId("session").build();
    }

    @Test
    void defaultReleaseStillStopsThenShutsDown() throws Exception {
        assertEquals(
                SandboxReleasePolicy.DELETE, SandboxContext.builder().build().getReleasePolicy());
        manager.release(SandboxAcquireResult.selfManaged(sandbox));
        InOrder order = inOrder(sandbox);
        order.verify(sandbox).stop();
        order.verify(sandbox).shutdown();
        verify(sandbox, never()).onRetained();
    }

    @Test
    void retainFlowsThroughFreshAcquireAndPersistBeforeUnlock() throws Exception {
        when(client.supportsRetention()).thenReturn(true);
        when(store.load(any())).thenReturn(Optional.empty());
        when(client.create(any(), any(), any())).thenReturn(sandbox);
        SandboxState state = mock(SandboxState.class);
        when(sandbox.getState()).thenReturn(state);
        when(client.serializeState(state)).thenReturn("saved");
        SandboxLease lease = mock(SandboxLease.class);
        SandboxManager guarded = new SandboxManager(client, store, "agent", key -> lease);
        SandboxContext config = context(SandboxReleasePolicy.RETAIN);
        RuntimeContext ctx = runtime();
        SandboxAcquireResult result = guarded.acquire(config, ctx);
        assertEquals(SandboxReleasePolicy.RETAIN, result.getReleasePolicy());
        ctx.put(SandboxContext.class, config);
        ctx.put(SandboxAcquireResult.class, result);
        new SandboxLifecycleMiddleware(guarded, new SandboxBackedFilesystem()).releaseForCall(ctx);
        InOrder order = inOrder(sandbox, store, lease);
        order.verify(sandbox).stop();
        order.verify(sandbox).onRetained();
        order.verify(store).save(any(), eq("saved"));
        order.verify(lease).close();
        verify(sandbox, never()).shutdown();
    }

    @Test
    void currentPolicyAppliesToResumedState() throws Exception {
        when(client.supportsRetention()).thenReturn(true);
        when(store.load(any())).thenReturn(Optional.of("saved"));
        SandboxState state = mock(SandboxState.class);
        when(client.deserializeState("saved", null)).thenReturn(state);
        when(client.resume(state)).thenReturn(sandbox);
        SandboxAcquireResult result =
                manager.acquire(context(SandboxReleasePolicy.RETAIN), runtime());
        manager.release(result);
        verify(sandbox).onRetained();
        verify(sandbox, never()).shutdown();
        // A subsequent call can turn retention off without changing serialized sandbox state.
        manager.release(manager.acquire(context(SandboxReleasePolicy.DELETE), runtime()));
        verify(sandbox).shutdown();
    }

    @ParameterizedTest
    @EnumSource(SandboxReleasePolicy.class)
    void persistedResumeReceivesCurrentCallOptions(SandboxReleasePolicy policy) throws Exception {
        when(client.supportsRetention()).thenReturn(true);
        when(store.load(any())).thenReturn(Optional.of("saved"));
        SandboxState state = mock(SandboxState.class);
        SandboxClientOptions options = mock(SandboxClientOptions.class);
        when(client.deserializeState("saved", null)).thenReturn(state);
        when(client.resume(state, options)).thenReturn(sandbox);
        SandboxContext config =
                SandboxContext.builder()
                        .clientOptions(options)
                        .isolationScope(IsolationScope.SESSION)
                        .releasePolicy(policy)
                        .build();

        assertSame(sandbox, manager.acquire(config, runtime()).getSandbox());

        verify(client).resume(state, options);
        verify(client, never()).resume(state);
        verify(client, never()).create(any(), any(), any());
    }

    @Test
    void unsupportedBackendRejectedBeforeAcquire() throws Exception {
        when(client.supportsRetention()).thenCallRealMethod();
        assertFalse(client.supportsRetention());
        assertThrows(
                SandboxException.SandboxConfigurationException.class,
                () -> manager.acquire(context(SandboxReleasePolicy.RETAIN), runtime()));
        verify(client, never()).create(any(), any(), any());
        verify(store, never()).load(any());
        verify(store, never()).save(any(), any());
    }

    @Test
    void missingIsolationKeyRejectedBeforeAcquire() throws Exception {
        when(client.supportsRetention()).thenReturn(true);
        assertThrows(
                SandboxException.SandboxConfigurationException.class,
                () ->
                        manager.acquire(
                                context(SandboxReleasePolicy.RETAIN), RuntimeContext.empty()));
        verify(client, never()).create(any(), any(), any());
        verify(store, never()).load(any());
        verify(store, never()).save(any(), any());
    }

    @Test
    void externalSandboxRemainsCallerOwnedEvenWithRetain() throws Exception {
        SandboxContext config =
                SandboxContext.builder()
                        .externalSandbox(sandbox)
                        .releasePolicy(SandboxReleasePolicy.RETAIN)
                        .build();
        SandboxAcquireResult result = manager.acquire(config, null);
        manager.release(result);
        manager.discard(result);
        verify(sandbox, never()).stop();
        verify(sandbox, never()).shutdown();
        verify(sandbox, never()).onRetained();
        verifyNoInteractions(client);
        verify(store, never()).load(any());
        verify(store, never()).save(any(), any());
    }

    @Test
    void explicitStateCanBeRetainedWithoutHarnessIsolationKey() throws Exception {
        when(client.supportsRetention()).thenReturn(true);
        SandboxState state = mock(SandboxState.class);
        when(client.resume(state)).thenReturn(sandbox);
        SandboxContext config =
                SandboxContext.builder()
                        .externalSandboxState(state)
                        .clientOptions(mock(SandboxClientOptions.class))
                        .releasePolicy(SandboxReleasePolicy.RETAIN)
                        .build();
        manager.release(manager.acquire(config, null));
        verify(sandbox).stop();
        verify(sandbox).onRetained();
        verify(sandbox, never()).shutdown();
        verify(store, never()).load(any());
        verify(store, never()).save(any(), any());
        verify(client, never()).resume(any(), any());
    }

    @Test
    void failedSnapshotRetainsLiveWorkspaceWithoutPruning() throws Exception {
        doThrow(new IOException("snapshot unavailable")).when(sandbox).stop();
        manager.release(
                SandboxAcquireResult.selfManaged(sandbox, null, SandboxReleasePolicy.RETAIN));
        verify(sandbox, never()).onRetained();
        verify(sandbox, never()).shutdown();
    }

    @Test
    void failedRetainedMaintenanceDoesNotDestroyWorkspace() throws Exception {
        doThrow(new IOException("maintenance unavailable")).when(sandbox).onRetained();
        assertDoesNotThrow(
                () ->
                        manager.release(
                                SandboxAcquireResult.selfManaged(
                                        sandbox, null, SandboxReleasePolicy.RETAIN)));
        verify(sandbox, never()).shutdown();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedStartDelegatesCleanupWithoutOverwritingSnapshotAndReleasesLease(boolean cleanupFails)
            throws Exception {
        if (cleanupFails) {
            doThrow(new IOException("cleanup failed")).when(sandbox).cleanupAfterStartFailure();
        }
        when(client.supportsRetention()).thenReturn(true);
        when(store.load(any())).thenReturn(Optional.empty());
        when(client.create(any(), any(), any())).thenReturn(sandbox);
        SandboxState state = mock(SandboxState.class);
        when(sandbox.getState()).thenReturn(state);
        when(client.serializeState(state)).thenReturn("saved");
        IOException startFailure = new IOException("start failed");
        doThrow(startFailure).when(sandbox).start();
        SandboxLease lease = mock(SandboxLease.class);
        SandboxManager guarded = new SandboxManager(client, store, "agent", key -> lease);
        RuntimeContext ctx = runtime();
        ctx.put(SandboxContext.class, context(SandboxReleasePolicy.RETAIN));
        SandboxLifecycleMiddleware middleware =
                new SandboxLifecycleMiddleware(guarded, new SandboxBackedFilesystem());
        RuntimeException thrown =
                assertThrows(RuntimeException.class, () -> middleware.acquireForCall(ctx));
        assertSame(
                startFailure,
                thrown.getCause(),
                "the start failure must remain the exception the caller sees");
        verify(sandbox).cleanupAfterStartFailure();
        verify(sandbox, never()).shutdown();
        verify(sandbox, never()).stop();
        verify(store).save(any(), any());
        verify(lease).close();
        assertNull(ctx.get(SandboxAcquireResult.class));
    }

    @Test
    void unavailableStateStoreDoesNotCreateAnotherRetainedSandboxAndReleasesLease()
            throws Exception {
        when(client.supportsRetention()).thenReturn(true);
        when(store.load(any())).thenThrow(new IOException("store unavailable"));
        SandboxLease lease = mock(SandboxLease.class);
        SandboxManager guarded = new SandboxManager(client, store, "agent", key -> lease);
        assertThrows(
                IOException.class,
                () -> guarded.acquire(context(SandboxReleasePolicy.RETAIN), runtime()));
        verify(client, never()).create(any(), any(), any());
        verify(lease).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void noAllocationErrorOutsideResumeDoesNotCreateRetainedSandbox(boolean duringDeserialize)
            throws Exception {
        when(client.supportsRetention()).thenReturn(true);
        var failure = new SandboxException.SandboxNotAllocatedException("not a resume result");
        if (duringDeserialize) {
            when(store.load(any())).thenReturn(Optional.of("saved"));
            when(client.deserializeState("saved", null)).thenThrow(failure);
        } else {
            when(store.load(any())).thenThrow(failure);
        }
        SandboxLease lease = mock(SandboxLease.class);
        SandboxManager guarded = new SandboxManager(client, store, "agent", key -> lease);

        assertSame(
                failure,
                assertThrows(
                        SandboxException.SandboxNotAllocatedException.class,
                        () -> guarded.acquire(context(SandboxReleasePolicy.RETAIN), runtime())));
        verify(client, never()).create(any(), any(), any());
        verify(lease).close();
    }

    @Test
    void unallocatedExplicitStateDoesNotCreateReplacement() throws Exception {
        when(client.supportsRetention()).thenReturn(true);
        SandboxState state = mock(SandboxState.class);
        when(client.resume(state))
                .thenThrow(new SandboxException.SandboxNotAllocatedException("no allocation"));
        SandboxContext config =
                SandboxContext.builder()
                        .externalSandboxState(state)
                        .releasePolicy(SandboxReleasePolicy.RETAIN)
                        .build();

        assertThrows(
                SandboxException.SandboxConfigurationException.class,
                () -> manager.acquire(config, null));
        verify(client, never()).create(any(), any(), any());
        verify(store, never()).load(any());
        verify(store, never()).save(any(), any());
    }

    @Test
    void defaultPolicyStillCreatesSandboxWhenStateStoreIsUnavailable() throws Exception {
        when(store.load(any())).thenThrow(new IOException("store unavailable"));
        when(client.create(any(), any(), any())).thenReturn(sandbox);
        SandboxLease lease = mock(SandboxLease.class);
        SandboxManager guarded = new SandboxManager(client, store, "agent", key -> lease);
        SandboxAcquireResult result =
                guarded.acquire(context(SandboxReleasePolicy.DELETE), runtime());
        assertSame(sandbox, result.getSandbox());
        assertSame(lease, result.getLease());
        assertEquals(SandboxReleasePolicy.DELETE, result.getReleasePolicy());
        verify(lease, never()).close();
        guarded.release(result);
        result.getLease().close();
        InOrder order = inOrder(sandbox, lease);
        order.verify(sandbox).stop();
        order.verify(sandbox).shutdown();
        order.verify(lease).close();
    }

    @Test
    void filesystemPolicyIsValidatedAndCapturedByEachContext() {
        SandboxFilesystemSpec spec =
                new SandboxFilesystemSpec() {
                    @Override
                    protected SandboxClient<?> createClient() {
                        return client;
                    }

                    @Override
                    protected SandboxClientOptions clientOptions() {
                        return null;
                    }

                    @Override
                    protected SandboxSnapshotSpec snapshotSpec() {
                        return null;
                    }

                    @Override
                    protected WorkspaceSpec workspaceSpec() {
                        return new WorkspaceSpec();
                    }
                };
        assertEquals(SandboxReleasePolicy.DELETE, spec.getReleasePolicy());
        SandboxContext defaultContext = spec.toSandboxContext();
        assertSame(spec, spec.releasePolicy(SandboxReleasePolicy.RETAIN));
        assertEquals(SandboxReleasePolicy.RETAIN, spec.getReleasePolicy());
        assertEquals(SandboxReleasePolicy.RETAIN, spec.toSandboxContext().getReleasePolicy());
        assertEquals(SandboxReleasePolicy.DELETE, defaultContext.getReleasePolicy());
        assertThrows(NullPointerException.class, () -> spec.releasePolicy(null));
        assertEquals(SandboxReleasePolicy.RETAIN, spec.toSandboxContext().getReleasePolicy());
    }

    @Test
    void defaultMaintenancePreservesResourcesAndDefaultFailedStartCleanupLeavesThemIntact()
            throws Exception {
        doCallRealMethod().when(sandbox).onRetained();
        doCallRealMethod().when(sandbox).cleanupAfterStartFailure();
        manager.release(
                SandboxAcquireResult.selfManaged(sandbox, null, SandboxReleasePolicy.RETAIN));
        verify(sandbox).stop();
        verify(sandbox, never()).shutdown();
        manager.discard(SandboxAcquireResult.selfManaged(sandbox));
        // The default hook cannot tell which resource this start allocated, so it must neither
        // destroy the instance nor persist the partially initialized workspace again.
        verify(sandbox, never()).shutdown();
        verify(sandbox, times(1)).stop();
    }

    @Test
    void discardWithoutAnAcquiredSandboxIsSafe() throws Exception {
        assertDoesNotThrow(() -> manager.discard(null));
        assertDoesNotThrow(() -> manager.discard(SandboxAcquireResult.selfManaged(null)));
        verifyNoInteractions(sandbox, client);
        verify(store, never()).load(any());
        verify(store, never()).save(any(), any());
    }

    @Test
    void defaultPolicyStillReleasesFailedStartAndClosesLease() throws Exception {
        when(store.load(any())).thenReturn(Optional.empty());
        when(client.create(any(), any(), any())).thenReturn(sandbox);
        IOException failure = new IOException("start failed");
        doThrow(failure).when(sandbox).start();
        SandboxLease lease = mock(SandboxLease.class);
        SandboxManager guarded = new SandboxManager(client, store, "agent", key -> lease);
        RuntimeContext ctx = runtime();
        ctx.put(SandboxContext.class, context(SandboxReleasePolicy.DELETE));
        SandboxLifecycleMiddleware middleware =
                new SandboxLifecycleMiddleware(guarded, new SandboxBackedFilesystem());
        RuntimeException thrown =
                assertThrows(RuntimeException.class, () -> middleware.acquireForCall(ctx));
        assertSame(failure, thrown.getCause());
        InOrder order = inOrder(sandbox, lease);
        order.verify(sandbox).cleanupAfterStartFailure();
        order.verify(sandbox).stop();
        order.verify(sandbox).shutdown();
        order.verify(lease).close();
        verify(store, never()).save(any(), any());
        assertNull(ctx.get(SandboxAcquireResult.class));
    }

    @Test
    void failedStartCleanupFailureDoesNotReplaceTheStartFailure() throws Exception {
        IOException startFailure = new IOException("start failed");
        IOException cleanupFailure = new IOException("cleanup failed");
        when(store.load(any())).thenReturn(Optional.empty());
        when(client.create(any(), any(), any())).thenReturn(sandbox);
        doThrow(startFailure).when(sandbox).start();
        doThrow(cleanupFailure).when(sandbox).cleanupAfterStartFailure();
        SandboxLease lease = mock(SandboxLease.class);
        SandboxManager guarded = new SandboxManager(client, store, "agent", key -> lease);
        RuntimeContext ctx = runtime();
        ctx.put(SandboxContext.class, context(SandboxReleasePolicy.DELETE));
        SandboxLifecycleMiddleware middleware =
                new SandboxLifecycleMiddleware(guarded, new SandboxBackedFilesystem());

        RuntimeException thrown =
                assertThrows(RuntimeException.class, () -> middleware.acquireForCall(ctx));

        assertSame(
                startFailure,
                thrown.getCause(),
                "a failed cleanup is reported, but the caller must still see the start failure");
        assertArrayEquals(
                new Throwable[] {cleanupFailure},
                thrown.getCause().getSuppressed(),
                "the cleanup failure must reach the caller instead of only the server log");
        InOrder order = inOrder(sandbox, lease);
        order.verify(sandbox).cleanupAfterStartFailure();
        order.verify(sandbox).stop();
        order.verify(sandbox).shutdown();
        order.verify(lease).close();
    }

    @Test
    void nullPolicyRejected() {
        assertThrows(
                NullPointerException.class, () -> SandboxContext.builder().releasePolicy(null));
    }
}
