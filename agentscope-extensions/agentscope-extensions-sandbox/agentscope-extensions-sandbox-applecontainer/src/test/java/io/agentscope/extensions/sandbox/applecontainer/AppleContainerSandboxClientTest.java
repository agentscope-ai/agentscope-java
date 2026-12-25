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
package io.agentscope.extensions.sandbox.applecontainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxAcquireResult;
import io.agentscope.harness.agent.sandbox.SandboxContext;
import io.agentscope.harness.agent.sandbox.SandboxException.SandboxConfigurationException;
import io.agentscope.harness.agent.sandbox.SandboxLease;
import io.agentscope.harness.agent.sandbox.SandboxManager;
import io.agentscope.harness.agent.sandbox.SandboxReleasePolicy;
import io.agentscope.harness.agent.sandbox.SessionSandboxStateStore;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.layout.FileEntry;
import io.agentscope.harness.agent.sandbox.snapshot.LocalSandboxSnapshot;
import io.agentscope.harness.agent.sandbox.snapshot.LocalSnapshotSpec;
import io.agentscope.harness.agent.sandbox.snapshot.NoopSnapshotSpec;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotClient;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotSpec;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class AppleContainerSandboxClientTest {

    private final AppleContainerCli cli = mock(AppleContainerCli.class);
    private final AppleContainerSandboxClient client = new AppleContainerSandboxClient(cli);

    @Test
    void filesystemSpecUsesHarnessReleasePolicyAndConsistentWorkspaceRoot(@TempDir Path snapshots) {
        LocalSnapshotSpec snapshot = new LocalSnapshotSpec(snapshots);
        AppleContainerFilesystemSpec spec =
                new AppleContainerFilesystemSpec()
                        .workspaceRoot("/project")
                        .workspaceSpec(new WorkspaceSpec())
                        .releasePolicy(SandboxReleasePolicy.RETAIN)
                        .snapshotSpec(snapshot);
        SandboxContext context = spec.toSandboxContext();
        assertSame(snapshot, context.getSnapshotSpec());
        assertInstanceOf(AppleContainerSandboxClient.class, context.getClient());
        assertTrue(context.getClient().supportsRetention());
        assertEquals(SandboxReleasePolicy.RETAIN, context.getReleasePolicy());
        assertEquals("/project", context.getWorkspaceSpec().getRoot());
        assertEquals("/project", context.getClientOptions().getWorkspaceRoot());
        assertEquals("applecontainer", context.getClientOptions().getType());
    }

    @Test
    void stateRoundTripKeepsIdentityAndRebindsRemoteSnapshotClient() throws Exception {
        WorkspaceSpec workspace = new WorkspaceSpec();
        workspace.setRoot("/project");
        RemoteSnapshotSpec original = new RemoteSnapshotSpec(mock(RemoteSnapshotClient.class));
        Sandbox sandbox =
                client.create(
                        workspace,
                        original,
                        new AppleContainerSandboxClientOptions().image("custom:1"));
        verify(cli).checkHost();
        verify(cli).checkCli();
        AppleContainerSandboxState state = (AppleContainerSandboxState) sandbox.getState();
        state.setContainerId("agentscope-" + state.getSessionId());
        state.setSnapshot(original.build("archive-id"));
        state.setWorkspaceRootReady(true);
        state.setWorkspaceProjectionHash("hash");
        state.setProjectedWorkspacePaths(List.of("skills/test.md"));

        RemoteSnapshotClient storage = mock(RemoteSnapshotClient.class);
        String json = client.serializeState(state);
        assertTrue(json.contains("\"type\":\"applecontainer\""));
        AppleContainerSandboxState restored =
                (AppleContainerSandboxState)
                        client.deserializeState(json, new RemoteSnapshotSpec(storage));
        assertEquals(state.getSessionId(), restored.getSessionId());
        assertEquals(state.getContainerId(), restored.getContainerId());
        assertEquals("custom:1", restored.getImage());
        assertEquals("/project", restored.getWorkspaceSpec().getRoot());
        assertTrue(restored.isWorkspaceRootReady());
        assertEquals("hash", restored.getWorkspaceProjectionHash());
        assertEquals(state.getProjectedWorkspacePaths(), restored.getProjectedWorkspacePaths());
        assertFalse(restored.getSnapshot().isRestorable());
        verify(storage).exists(state.getSnapshot().getId());
        assertFalse(client.resume(restored).isRunning());
    }

    @ParameterizedTest
    @EnumSource(SandboxReleasePolicy.class)
    void retainedAllocationKeepsItsImageAndRoot(SandboxReleasePolicy policy) throws Exception {
        Sandbox previous =
                client.create(
                        null,
                        null,
                        new AppleContainerSandboxClientOptions()
                                .image("first:1")
                                .workspaceRoot("/project"));
        AppleContainerSandboxState state = (AppleContainerSandboxState) previous.getState();
        state.setContainerId("agentscope-" + state.getSessionId());
        state.setWorkspaceRootReady(true);
        state.setWorkspaceProjectionHash("hash");
        state.setProjectedWorkspacePaths(List.of(".skills-cache/review.txt"));
        SandboxContext context =
                new AppleContainerFilesystemSpec()
                        .image("next:2")
                        .workspaceRoot("/next")
                        .releasePolicy(policy)
                        .toSandboxContext();
        AppleContainerSandboxState restored = reacquire(previous, context);
        verify(cli, times(2)).checkHost();
        verify(cli).checkCli();
        assertEquals(state.getContainerId(), restored.getContainerId());
        assertEquals("first:1", restored.getImage());
        assertEquals("/project", restored.getWorkspaceSpec().getRoot());
        assertTrue(restored.isWorkspaceRootReady());
        assertEquals("hash", restored.getWorkspaceProjectionHash());
        assertEquals(state.getProjectedWorkspacePaths(), restored.getProjectedWorkspacePaths());
    }

    @Test
    void plainResumePreservesImplicitRootAndInvalidatesProjectionOnExplicitChange() {
        Sandbox previous =
                client.create(
                        null,
                        null,
                        new AppleContainerSandboxClientOptions().workspaceRoot("/project"));
        AppleContainerSandboxState state =
                (AppleContainerSandboxState)
                        client.deserializeState(client.serializeState(previous.getState()));
        state.setWorkspaceRootReady(true);
        state.setWorkspaceProjectionHash("hash");
        state.setProjectedWorkspacePaths(List.of("skills/test.md"));
        state.setWorkspaceSpec(new WorkspaceSpec());
        client.resume(state);
        assertEquals("/project", state.getWorkspaceSpec().getRoot());
        assertTrue(state.isWorkspaceRootReady());

        state.getWorkspaceSpec().setRoot("/next");
        client.resume(state, new AppleContainerSandboxClientOptions().workspaceRoot("/ignored"));
        assertEquals("/next", state.getWorkspaceSpec().getRoot());
        assertFalse(state.isWorkspaceRootReady());
        assertNull(state.getWorkspaceProjectionHash());
        assertNull(state.getProjectedWorkspacePaths());
    }

    @Test
    void afterDeleteUsesCurrentImageAndSessionScopedSnapshot(@TempDir Path snapshots)
            throws Exception {
        Sandbox previous = client.create(null, new NoopSnapshotSpec(), null);
        client.delete(previous);
        SandboxContext context =
                new AppleContainerFilesystemSpec()
                        .image("next:2")
                        .snapshotSpec(new LocalSnapshotSpec(snapshots))
                        .toSandboxContext();
        AppleContainerSandboxState restored = reacquire(previous, context);
        assertEquals(previous.getState().getSessionId(), restored.getSessionId());
        assertEquals("next:2", restored.getImage());
        assertInstanceOf(LocalSandboxSnapshot.class, restored.getSnapshot());
        assertEquals(restored.getSessionId(), restored.getSnapshot().getId());
        assertFalse(
                client.deserializeState(client.serializeState(restored), new NoopSnapshotSpec())
                        .getSnapshot()
                        .isPersistenceEnabled());
    }

    private AppleContainerSandboxState reacquire(Sandbox previous, SandboxContext context)
            throws Exception {
        SessionSandboxStateStore store =
                new SessionSandboxStateStore(new InMemoryAgentStateStore(), "apple-test");
        SandboxManager manager = new SandboxManager(client, store, store.getAgentId());
        RuntimeContext call = RuntimeContext.builder().sessionId("session").build();
        manager.persistState(SandboxAcquireResult.selfManaged(previous), context, call);
        SandboxAcquireResult result = manager.acquire(context, call);
        try (SandboxLease ignored = result.getLease()) {
            return (AppleContainerSandboxState) result.getSandbox().getState();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"relative", "/", "/workspace/../escape", "/./a", "/a//b", "/bad\\path"})
    void validatesGuestPathsBeforeInvokingTheCli(String root) {
        assertThrows(
                SandboxConfigurationException.class,
                () ->
                        client.create(
                                null,
                                null,
                                new AppleContainerSandboxClientOptions().workspaceRoot(root)));
        verifyNoInteractions(cli);
    }

    @Test
    void rejectsForeignStateFlagLikeImagesAndHostMaterialization() {
        assertThrows(
                SandboxConfigurationException.class,
                () -> client.deserializeState("{\"type\":\"docker\"}"));
        assertThrows(
                SandboxConfigurationException.class,
                () ->
                        client.create(
                                null,
                                null,
                                new AppleContainerSandboxClientOptions()
                                        .image("--volume=/tmp:/workspace")));
        WorkspaceSpec workspace = new WorkspaceSpec();
        workspace.getEntries().put("file", new FileEntry("data"));
        assertThrows(
                SandboxConfigurationException.class, () -> client.create(workspace, null, null));
        verifyNoInteractions(cli);
    }
}
