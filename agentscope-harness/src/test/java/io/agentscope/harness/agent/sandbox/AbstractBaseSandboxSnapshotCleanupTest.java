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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshot;
import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

class AbstractBaseSandboxSnapshotCleanupTest {

    @Test
    void missingWorkspaceProbeTreatsExitOneAsMissing() throws Exception {
        InputStream archive = mock(InputStream.class);
        AbstractBaseSandbox sandbox = sandboxForProbe(archive);
        doReturn(new ExecResult(1, "", "missing", false))
                .when(sandbox)
                .doExec(any(), any(), anyInt());

        sandbox.start();

        verify(sandbox).doSetupWorkspace();
        verify(sandbox).doHydrateWorkspace(archive);
        assertTrue(sandbox.getState().isWorkspaceRootReady());
    }

    @Test
    void unknownProbeFailurePreservesReadyMetadataWithoutRestoring() throws Exception {
        AbstractBaseSandbox sandbox = sandboxForProbe(null);
        sandbox.getState().setWorkspaceProjectionHash("previous-projection");
        doThrow(new SandboxException.ExecException(2, "", "probe failed"))
                .when(sandbox)
                .doExec(any(), any(), anyInt());

        assertThrows(SandboxException.WorkspaceStartException.class, sandbox::start);

        assertTrue(sandbox.getState().isWorkspaceRootReady());
        assertEquals("previous-projection", sandbox.getState().getWorkspaceProjectionHash());
        verify(sandbox, never()).doSetupWorkspace();
        verify(sandbox, never()).doHydrateWorkspace(any());
    }

    @Test
    void unknownProbeFailureOnNewAllocationInvalidatesStaleMetadata() throws Exception {
        AbstractBaseSandbox sandbox = sandboxForProbe(null);
        sandbox.getState().setWorkspaceProjectionHash("stale-projection");
        doReturn(true).when(sandbox).isSandboxAllocationCreatedDuringStart();
        doThrow(new SandboxException.ExecException(2, "", "probe failed"))
                .when(sandbox)
                .doExec(any(), any(), anyInt());

        assertThrows(SandboxException.WorkspaceStartException.class, sandbox::start);

        assertFalse(sandbox.getState().isWorkspaceRootReady());
        assertNull(sandbox.getState().getWorkspaceProjectionHash());
        verify(sandbox, never()).doSetupWorkspace();
        verify(sandbox, never()).doHydrateWorkspace(any());
    }

    @Test
    void workspaceMutationFailureInvalidatesProjectionMetadata() throws Exception {
        InputStream archive = mock(InputStream.class);
        AbstractBaseSandbox sandbox = sandboxForProbe(archive);
        sandbox.getState().setWorkspaceProjectionHash("previous-projection");
        doReturn(new ExecResult(1, "", "missing", false))
                .when(sandbox)
                .doExec(any(), any(), anyInt());
        doThrow(new IOException("restore failed")).when(sandbox).doHydrateWorkspace(any());

        SandboxException.WorkspaceStartException failure =
                assertThrows(SandboxException.WorkspaceStartException.class, sandbox::start);

        assertEquals("restore failed", failure.getCause().getMessage());
        assertFalse(sandbox.getState().isWorkspaceRootReady());
        assertNull(sandbox.getState().getWorkspaceProjectionHash());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closesSnapshotAfterSuccessfulHydration(boolean previouslyReady) throws Exception {
        InputStream archive = mock(InputStream.class);
        AbstractBaseSandbox sandbox = sandboxForRestore(previouslyReady, archive);

        sandbox.start();

        InOrder order = inOrder(sandbox, archive);
        order.verify(sandbox).doSetupWorkspace();
        order.verify(sandbox).doHydrateWorkspace(archive);
        order.verify(archive).close();
        assertTrue(sandbox.isRunning());
        assertTrue(sandbox.getState().isWorkspaceRootReady());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closesOpenedSnapshotWhenWorkspaceSetupFails(boolean previouslyReady) throws Exception {
        InputStream archive = mock(InputStream.class);
        AbstractBaseSandbox sandbox = sandboxForRestore(previouslyReady, archive);
        IOException setupFailure = new IOException("workspace setup failed");
        doThrow(setupFailure).when(sandbox).doSetupWorkspace();

        SandboxException.WorkspaceStartException failure =
                assertThrows(SandboxException.WorkspaceStartException.class, sandbox::start);

        assertSame(setupFailure, failure.getCause());
        assertFalse(sandbox.isRunning());
        assertFalse(sandbox.getState().isWorkspaceRootReady());
        verify(sandbox, never()).doHydrateWorkspace(any());
        verify(archive).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesSetupFailureWhenClosingSnapshotAlsoFails(boolean previouslyReady)
            throws Exception {
        InputStream archive = mock(InputStream.class);
        IOException closeFailure = new IOException("archive close failed");
        doThrow(closeFailure).when(archive).close();
        AbstractBaseSandbox sandbox = sandboxForRestore(previouslyReady, archive);
        IOException setupFailure = new IOException("workspace setup failed");
        doThrow(setupFailure).when(sandbox).doSetupWorkspace();

        SandboxException.WorkspaceStartException failure =
                assertThrows(SandboxException.WorkspaceStartException.class, sandbox::start);

        assertSame(setupFailure, failure.getCause());
        verify(archive).close();
        assertArrayEquals(new Throwable[] {closeFailure}, setupFailure.getSuppressed());
    }

    @Test
    void stopSkipsPersistenceWhenStartFailed() throws Exception {
        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);
        when(snapshot.isRestorable()).thenReturn(true);
        when(snapshot.isPersistenceEnabled()).thenReturn(true);
        when(snapshot.restore()).thenThrow(new IOException("restore failed"));
        SandboxState state = stateWithSnapshot(snapshot, true);
        AbstractBaseSandbox sandbox = sandboxWithState(state);
        doReturn(false).when(sandbox).probeWorkspaceRootForPreservedResume();

        assertThrows(SandboxException.WorkspaceStartException.class, sandbox::start);
        sandbox.stop();

        verify(sandbox, never()).doPersistWorkspace();
        verify(snapshot, never()).persist(any());
        assertFalse(state.isWorkspaceRootReady());
        assertFalse(sandbox.isRunning());
    }

    @Test
    void closeAfterFailedStartShutsDownWithoutPersistingSnapshot() throws Exception {
        InputStream archive = InputStream.nullInputStream();
        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);
        when(snapshot.isRestorable()).thenReturn(true);
        when(snapshot.isPersistenceEnabled()).thenReturn(true);
        when(snapshot.restore()).thenReturn(archive);
        SandboxState state = stateWithSnapshot(snapshot, true);
        AbstractBaseSandbox sandbox = sandboxWithState(state);
        doReturn(false).when(sandbox).probeWorkspaceRootForPreservedResume();
        doThrow(new IOException("workspace setup failed")).when(sandbox).doSetupWorkspace();

        assertThrows(SandboxException.WorkspaceStartException.class, sandbox::start);
        sandbox.close();

        verify(sandbox, never()).doPersistWorkspace();
        verify(snapshot, never()).persist(any());
        verify(sandbox).shutdown();
        assertFalse(state.isWorkspaceRootReady());
    }

    @Test
    void prepareFailurePropagatesOriginalExceptionAndSkipsPersistenceOnClose() throws Exception {
        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);
        when(snapshot.isPersistenceEnabled()).thenReturn(true);
        SandboxState state = stateWithSnapshot(snapshot, true);
        AbstractBaseSandbox sandbox = sandboxWithState(state);
        IOException prepareFailure = new IOException("backend unavailable");
        doThrow(prepareFailure).when(sandbox).doPrepareSandbox();

        IOException thrown = assertThrows(IOException.class, sandbox::start);

        assertSame(prepareFailure, thrown);
        assertTrue(sandbox.isStartFailed());
        assertFalse(sandbox.isRunning());
        assertTrue(state.isWorkspaceRootReady());

        sandbox.close();

        verify(sandbox, never()).doPersistWorkspace();
        verify(snapshot, never()).persist(any());
        verify(sandbox).shutdown();
        assertTrue(state.isWorkspaceRootReady());
    }

    @Test
    void stopPersistsAfterStartSucceedsOnRetry() throws Exception {
        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);
        when(snapshot.isRestorable()).thenReturn(true, false);
        when(snapshot.isPersistenceEnabled()).thenReturn(true);
        when(snapshot.restore()).thenThrow(new IOException("transient restore failure"));
        SandboxState state = stateWithSnapshot(snapshot, false);
        AbstractBaseSandbox sandbox = sandboxWithState(state);
        doReturn(InputStream.nullInputStream()).when(sandbox).doPersistWorkspace();

        assertThrows(SandboxException.WorkspaceStartException.class, sandbox::start);
        sandbox.stop();
        verify(snapshot, never()).persist(any());

        sandbox.start();
        assertTrue(sandbox.isRunning());
        assertFalse(sandbox.isStartFailed());

        sandbox.stop();

        verify(sandbox).doPersistWorkspace();
        verify(snapshot).persist(any());
        assertTrue(state.isWorkspaceRootReady());
        assertFalse(sandbox.isRunning());
    }

    @Test
    void restartFailureClearsRunningAndSkipsPersistence() throws Exception {
        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);
        when(snapshot.isRestorable()).thenReturn(false);
        when(snapshot.isPersistenceEnabled()).thenReturn(true);
        SandboxState state = stateWithSnapshot(snapshot, false);
        AbstractBaseSandbox sandbox = sandboxWithState(state);

        sandbox.start();
        assertTrue(sandbox.isRunning());
        assertTrue(state.isWorkspaceRootReady());

        doReturn(false).when(sandbox).probeWorkspaceRootForPreservedResume();
        doThrow(new IOException("workspace setup failed")).when(sandbox).doSetupWorkspace();

        assertThrows(SandboxException.WorkspaceStartException.class, sandbox::start);
        assertFalse(sandbox.isRunning());
        assertFalse(state.isWorkspaceRootReady());

        sandbox.stop();

        verify(sandbox, never()).doPersistWorkspace();
        verify(snapshot, never()).persist(any());
        assertFalse(state.isWorkspaceRootReady());
    }

    @Test
    void stopPersistsAfterSuccessfulStart() throws Exception {
        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);
        when(snapshot.isRestorable()).thenReturn(false);
        when(snapshot.isPersistenceEnabled()).thenReturn(true);
        SandboxState state = stateWithSnapshot(snapshot, false);
        AbstractBaseSandbox sandbox = sandboxWithState(state);
        doReturn(InputStream.nullInputStream()).when(sandbox).doPersistWorkspace();

        sandbox.start();
        assertTrue(sandbox.isRunning());

        sandbox.stop();

        verify(sandbox).doPersistWorkspace();
        verify(snapshot).persist(any());
        assertTrue(state.isWorkspaceRootReady());
        assertFalse(sandbox.isRunning());
    }

    @Test
    void stopPersistsWithoutPriorStartForResumedHandles() throws Exception {
        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);
        when(snapshot.isPersistenceEnabled()).thenReturn(true);
        SandboxState state = stateWithSnapshot(snapshot, false);
        AbstractBaseSandbox sandbox = sandboxWithState(state);
        doReturn(InputStream.nullInputStream()).when(sandbox).doPersistWorkspace();

        sandbox.stop();

        verify(sandbox).doPersistWorkspace();
        verify(snapshot).persist(any());
        assertTrue(state.isWorkspaceRootReady());
    }

    private SandboxState stateWithSnapshot(SandboxSnapshot snapshot, boolean previouslyReady) {
        SandboxState state = new SandboxState() {};
        state.setWorkspaceSpec(new WorkspaceSpec());
        state.setWorkspaceRootReady(previouslyReady);
        state.setSnapshot(snapshot);
        return state;
    }

    private AbstractBaseSandbox sandboxWithState(SandboxState state) {
        return mock(
                AbstractBaseSandbox.class,
                withSettings().useConstructor(state).defaultAnswer(CALLS_REAL_METHODS));
    }

    private AbstractBaseSandbox sandboxForRestore(boolean previouslyReady, InputStream archive)
            throws Exception {
        AbstractBaseSandbox sandbox = sandboxForProbe(archive, previouslyReady);
        doReturn(false).when(sandbox).probeWorkspaceRootForPreservedResume();
        return sandbox;
    }

    private AbstractBaseSandbox sandboxForProbe(InputStream archive) throws Exception {
        return sandboxForProbe(archive, true);
    }

    private AbstractBaseSandbox sandboxForProbe(InputStream archive, boolean previouslyReady)
            throws Exception {
        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);
        if (archive != null) {
            when(snapshot.isRestorable()).thenReturn(true);
            when(snapshot.restore()).thenReturn(archive);
        }
        SandboxState state = new SandboxState() {};
        state.setWorkspaceSpec(new WorkspaceSpec());
        state.setWorkspaceRootReady(previouslyReady);
        state.setSnapshot(snapshot);
        AbstractBaseSandbox sandbox =
                mock(
                        AbstractBaseSandbox.class,
                        withSettings().useConstructor(state).defaultAnswer(CALLS_REAL_METHODS));
        doReturn("/workspace").when(sandbox).getWorkspaceRoot();
        return sandbox;
    }
}
