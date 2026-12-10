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
package io.agentscope.extensions.sandbox.kubernetes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.extensions.sandbox.kubernetes.client.CommandExecutor;
import io.agentscope.extensions.sandbox.kubernetes.client.CreateSandboxOptions;
import io.agentscope.extensions.sandbox.kubernetes.client.Filesystem;
import io.agentscope.extensions.sandbox.kubernetes.client.SandboxClient;
import io.agentscope.extensions.sandbox.kubernetes.client.model.ExecutionResult;
import io.agentscope.harness.agent.filesystem.sandbox.PinnedSandboxFilesystem;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxReleasePolicy;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshot;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.io.InputStream;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedConstruction;

class KubernetesSandboxRetentionTest {

    private static final String CLAIM = "claim-1";
    private static final String NAMESPACE = "default";

    @Test
    void clientAndFilesystemSpecSupportRetention() {
        KubernetesSandboxClient client = new KubernetesSandboxClient();
        KubernetesFilesystemSpec spec = new KubernetesFilesystemSpec();

        assertTrue(client.supportsRetention());
        assertEquals(spec, spec.releasePolicy(SandboxReleasePolicy.RETAIN));
        assertEquals(SandboxReleasePolicy.RETAIN, spec.toSandboxContext().getReleasePolicy());
        assertTrue(spec.toSandboxContext().getClient().supportsRetention());
    }

    @Test
    void resumeOfNonOwnedStateRequiresPersistedClaimName() {
        KubernetesSandboxClient client = new KubernetesSandboxClient();
        KubernetesSandboxState deleted = state(true);
        deleted.setClaimName(null);
        deleted.setClaimOwned(false);

        assertThrows(
                SandboxException.SandboxConfigurationException.class, () -> client.resume(deleted));
    }

    @Test
    void publicHandleWithoutClaimNameReportsSuccessfulStart() throws Exception {
        KubernetesSandboxState state = state(false);
        state.setClaimName(null);
        var sdkSandbox = activeSandbox("external-sandbox");
        CommandExecutor commands = successfulCommands(sdkSandbox);
        when(commands.run(anyString())).thenReturn(new ExecutionResult("", "", 0));
        KubernetesSandbox sandbox = new KubernetesSandbox(state, sdkSandbox);

        sandbox.start();

        assertTrue(sandbox.isRunning());
        assertTrue(new PinnedSandboxFilesystem(sandbox).isSandboxRunning());
    }

    @ParameterizedTest
    @ValueSource(strings = {"shutdown", "close", "clientDelete"})
    void ownedPublicHandleWithoutStateIdentityStillDeletesSdkClaim(String operation)
            throws Exception {
        KubernetesSandboxState state = state(true);
        state.setClaimName(null);
        var sdkSandbox = activeSandbox("external-sandbox");
        when(sdkSandbox.claimName()).thenReturn("sdk-claim").thenReturn(null);
        KubernetesSandbox sandbox = new KubernetesSandbox(state, sdkSandbox);

        switch (operation) {
            case "shutdown" -> sandbox.shutdown();
            case "close" -> sandbox.close();
            case "clientDelete" -> new KubernetesSandboxClient().delete(sandbox);
            default -> throw new AssertionError(operation);
        }
        sandbox.shutdown();

        verify(sdkSandbox).terminate();
        assertNull(state.getClaimName());
        assertFalse(state.isWorkspaceRootReady());
        assertNull(state.getWorkspaceProjectionHash());
    }

    @Test
    void resumeOfClearedOwnedStateReportsNoAllocation() {
        KubernetesSandboxClient client = new KubernetesSandboxClient();
        KubernetesSandboxState deleted = state(false);
        deleted.setClaimName(null);

        assertThrows(
                SandboxException.SandboxNotAllocatedException.class, () -> client.resume(deleted));
    }

    @Test
    void serializedStateResumeReusesClaimAndExplicitDeleteClearsState() throws Exception {
        KubernetesSandboxClientOptions options = new KubernetesSandboxClientOptions();
        options.setKubernetesClient(mock(KubernetesClient.class));
        KubernetesSandboxClient client = new KubernetesSandboxClient(options);
        KubernetesSandboxState restored =
                (KubernetesSandboxState)
                        client.deserializeState(client.serializeState(state(true)));
        io.agentscope.extensions.sandbox.kubernetes.client.Sandbox sdkSandbox =
                activeSandbox("sandbox-1");
        successfulCommands(sdkSandbox);

        try (MockedConstruction<SandboxClient> clients =
                mockConstruction(
                        SandboxClient.class,
                        (sdk, context) ->
                                when(sdk.getSandbox(CLAIM, NAMESPACE)).thenReturn(sdkSandbox))) {
            KubernetesSandbox resumed = (KubernetesSandbox) client.resume(restored);
            resumed.start();
            resumed.stop();
            resumed.onRetained();

            assertEquals(CLAIM, restored.getClaimName());
            verify(clients.constructed().get(0)).getSandbox(CLAIM, NAMESPACE);
            verify(clients.constructed().get(0), never())
                    .createSandbox(any(CreateSandboxOptions.class));

            client.delete(resumed);

            verify(sdkSandbox).terminate();
            assertNull(restored.getClaimName());
            assertNull(restored.getSandboxName());
            assertFalse(restored.isWorkspaceRootReady());
            assertNull(restored.getWorkspaceProjectionHash());
        }
    }

    @Test
    void metadataFailureAfterConfirmedCreateCleansUpNewClaimOnce() {
        KubernetesSandboxClientOptions options = new KubernetesSandboxClientOptions();
        options.setKubernetesClient(mock(KubernetesClient.class));
        options.setWarmPoolName("pool");
        KubernetesSandboxClient client = new KubernetesSandboxClient(options);
        io.agentscope.extensions.sandbox.kubernetes.client.Sandbox sdkSandbox =
                activeSandbox("sandbox-1");
        when(sdkSandbox.getPodIp()).thenThrow(new IllegalStateException("metadata failed"));

        try (MockedConstruction<SandboxClient> clients =
                mockConstruction(
                        SandboxClient.class,
                        (sdk, context) ->
                                when(sdk.createSandbox(any(CreateSandboxOptions.class)))
                                        .thenReturn(sdkSandbox))) {
            SandboxException.SandboxRuntimeException error =
                    assertThrows(
                            SandboxException.SandboxRuntimeException.class,
                            () -> client.create(new WorkspaceSpec(), null, null));

            assertTrue(error.getMessage().contains("metadata failed"), error::getMessage);
            verify(sdkSandbox).terminate();
            verify(clients.constructed().get(0)).createSandbox(any(CreateSandboxOptions.class));
        }
    }

    @Test
    void retainedReleaseReconnectsSameClaimWithoutTerminatingIt() throws Exception {
        KubernetesSandboxState state = state(true);
        SandboxClient sdkClient = mock(SandboxClient.class);
        io.agentscope.extensions.sandbox.kubernetes.client.Sandbox first =
                activeSandbox("sandbox-1");
        io.agentscope.extensions.sandbox.kubernetes.client.Sandbox second =
                activeSandbox("sandbox-1");
        CommandExecutor firstCommands = successfulCommands(first);
        CommandExecutor secondCommands = successfulCommands(second);
        AtomicBoolean firstActive = new AtomicBoolean(true);
        when(first.isActive()).thenAnswer(invocation -> firstActive.get());
        doAnswer(
                        invocation -> {
                            firstActive.set(false);
                            return null;
                        })
                .when(first)
                .closeConnection();
        when(sdkClient.getSandbox(CLAIM, NAMESPACE)).thenReturn(second);
        KubernetesSandbox sandbox = new KubernetesSandbox(state, sdkClient, first, true);

        sandbox.start();
        sandbox.stop();
        sandbox.onRetained();
        sandbox.start();
        sandbox.stop();
        sandbox.onRetained();

        verify(sdkClient).getSandbox(CLAIM, NAMESPACE);
        verify(sdkClient, never()).createSandbox(any(CreateSandboxOptions.class));
        verify(first, never()).terminate();
        verify(second, never()).terminate();
        verify(first).closeConnection();
        verify(second).closeConnection();
        verify(firstCommands).run(anyString(), any(Duration.class));
        verify(secondCommands).run(anyString(), any(Duration.class));
        assertEquals(CLAIM, state.getClaimName());
        assertTrue(state.isWorkspaceRootReady());
        assertFalse(sandbox.isRunning());
    }

    @Test
    void failedFirstStartDeletesOnlyConfirmedNewClaim() throws Exception {
        KubernetesSandboxState state = state(true);
        io.agentscope.extensions.sandbox.kubernetes.client.Sandbox sdkSandbox =
                activeSandbox("sandbox-1");
        failingProbe(sdkSandbox);
        KubernetesSandbox sandbox = new KubernetesSandbox(state, null, sdkSandbox, true);

        assertThrows(SandboxException.WorkspaceStartException.class, sandbox::start);
        sandbox.cleanupAfterStartFailure();

        verify(sdkSandbox).terminate();
        verify(sdkSandbox).closeConnection();
        assertNull(state.getClaimName());
        assertNull(state.getSandboxName());
        assertFalse(state.isWorkspaceRootReady());
        assertNull(state.getWorkspaceProjectionHash());
    }

    @Test
    void failedStartOfRetainedClaimPreservesResourceAndWorkspaceMetadata() throws Exception {
        KubernetesSandboxState state = state(true);
        io.agentscope.extensions.sandbox.kubernetes.client.Sandbox sdkSandbox =
                activeSandbox("sandbox-1");
        failingProbe(sdkSandbox);
        KubernetesSandbox sandbox = new KubernetesSandbox(state, null, sdkSandbox, false);

        assertThrows(SandboxException.WorkspaceStartException.class, sandbox::start);
        sandbox.cleanupAfterStartFailure();

        verify(sdkSandbox, never()).terminate();
        verify(sdkSandbox).closeConnection();
        assertEquals(CLAIM, state.getClaimName());
        assertTrue(state.isWorkspaceRootReady());
        assertEquals("projection-before-start", state.getWorkspaceProjectionHash());
    }

    @Test
    void failedLaterStartDoesNotDeleteClaimCreatedForInitialStart() throws Exception {
        KubernetesSandboxState state = state(true);
        SandboxClient sdkClient = mock(SandboxClient.class);
        io.agentscope.extensions.sandbox.kubernetes.client.Sandbox first =
                activeSandbox("sandbox-1");
        io.agentscope.extensions.sandbox.kubernetes.client.Sandbox second =
                activeSandbox("sandbox-1");
        successfulCommands(first);
        failingProbe(second);
        AtomicBoolean firstActive = new AtomicBoolean(true);
        when(first.isActive()).thenAnswer(invocation -> firstActive.get());
        doAnswer(
                        invocation -> {
                            firstActive.set(false);
                            return null;
                        })
                .when(first)
                .closeConnection();
        when(sdkClient.getSandbox(CLAIM, NAMESPACE)).thenReturn(second);
        KubernetesSandbox sandbox = new KubernetesSandbox(state, sdkClient, first, true);

        sandbox.start();
        sandbox.stop();
        sandbox.onRetained();
        assertThrows(SandboxException.WorkspaceStartException.class, sandbox::start);
        sandbox.cleanupAfterStartFailure();

        verify(first, never()).terminate();
        verify(second, never()).terminate();
        assertEquals(CLAIM, state.getClaimName());
        assertTrue(state.isWorkspaceRootReady());
        assertEquals("projection-before-start", state.getWorkspaceProjectionHash());
    }

    @Test
    void stopFailureAlsoClosesLocalConnection() {
        KubernetesSandboxState state = state(true);
        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);
        when(snapshot.isPersistenceEnabled()).thenReturn(true);
        state.setSnapshot(snapshot);
        io.agentscope.extensions.sandbox.kubernetes.client.Sandbox sdkSandbox =
                activeSandbox("sandbox-1");
        KubernetesSandbox sandbox =
                new KubernetesSandbox(state, null, sdkSandbox, false) {
                    @Override
                    protected InputStream doPersistWorkspace() {
                        throw new IllegalStateException("persist failed");
                    }
                };
        doThrow(new IllegalStateException("close failed")).when(sdkSandbox).closeConnection();

        IllegalStateException error = assertThrows(IllegalStateException.class, sandbox::stop);

        verify(sdkSandbox).closeConnection();
        verify(sdkSandbox, never()).terminate();
        assertEquals("close failed", error.getSuppressed()[0].getMessage());
        assertEquals(CLAIM, state.getClaimName());
    }

    @Test
    void failedDeleteKeepsIdentityForRetryAndSuccessfulRetryClearsState() throws Exception {
        KubernetesSandboxState state = state(true);
        io.agentscope.extensions.sandbox.kubernetes.client.Sandbox sdkSandbox =
                activeSandbox("sandbox-1");
        doThrow(new IllegalStateException("delete failed"))
                .doNothing()
                .when(sdkSandbox)
                .terminate();
        KubernetesSandbox sandbox = new KubernetesSandbox(state, null, sdkSandbox, false);

        assertThrows(IllegalStateException.class, sandbox::shutdown);
        assertEquals(CLAIM, state.getClaimName());
        assertTrue(state.isWorkspaceRootReady());

        sandbox.shutdown();

        verify(sdkSandbox, times(2)).terminate();
        assertNull(state.getClaimName());
        assertNull(state.getSandboxName());
        assertNull(state.getPodName());
        assertNull(state.getPodIP());
        assertFalse(state.isWorkspaceRootReady());
        assertNull(state.getWorkspaceProjectionHash());
    }

    @Test
    void nonOwnedClaimIsDisconnectedButNeverDeleted() throws Exception {
        KubernetesSandboxState state = state(true);
        state.setClaimOwned(false);
        io.agentscope.extensions.sandbox.kubernetes.client.Sandbox sdkSandbox =
                activeSandbox("sandbox-1");
        successfulCommands(sdkSandbox);
        KubernetesSandbox sandbox = new KubernetesSandbox(state, null, sdkSandbox, false);

        sandbox.start();
        assertTrue(sandbox.isRunning());
        sandbox.shutdown();
        when(sdkSandbox.isActive()).thenReturn(false);

        verify(sdkSandbox).closeConnection();
        verify(sdkSandbox, never()).terminate();
        assertEquals(CLAIM, state.getClaimName());
        assertTrue(state.isWorkspaceRootReady());
        assertFalse(sandbox.isRunning());
    }

    private static KubernetesSandboxState state(boolean workspaceReady) {
        KubernetesSandboxState state = new KubernetesSandboxState();
        state.setSessionId("session-1");
        state.setWorkspaceSpec(new WorkspaceSpec());
        state.setWorkspaceRoot("/workspace");
        state.setNamespace(NAMESPACE);
        state.setClaimName(CLAIM);
        state.setClaimOwned(true);
        state.setWorkspaceRootReady(workspaceReady);
        state.setWorkspaceProjectionHash("projection-before-start");
        return state;
    }

    private static io.agentscope.extensions.sandbox.kubernetes.client.Sandbox activeSandbox(
            String sandboxId) {
        io.agentscope.extensions.sandbox.kubernetes.client.Sandbox sandbox =
                mock(io.agentscope.extensions.sandbox.kubernetes.client.Sandbox.class);
        when(sandbox.isActive()).thenReturn(true);
        when(sandbox.sandboxId()).thenReturn(sandboxId);
        when(sandbox.getPodName()).thenReturn("pod-1");
        when(sandbox.getPodIp()).thenReturn("10.0.0.1");
        when(sandbox.files()).thenReturn(mock(Filesystem.class));
        return sandbox;
    }

    private static CommandExecutor successfulCommands(
            io.agentscope.extensions.sandbox.kubernetes.client.Sandbox sandbox) {
        CommandExecutor commands = mock(CommandExecutor.class);
        when(commands.run(anyString(), any(Duration.class)))
                .thenReturn(new ExecutionResult("", "", 0));
        when(sandbox.commands()).thenReturn(commands);
        return commands;
    }

    private static void failingProbe(
            io.agentscope.extensions.sandbox.kubernetes.client.Sandbox sandbox) {
        CommandExecutor commands = mock(CommandExecutor.class);
        when(commands.run(anyString(), any(Duration.class)))
                .thenThrow(new IllegalStateException("probe failed"));
        when(sandbox.commands()).thenReturn(commands);
    }
}
