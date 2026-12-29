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
package io.agentscope.extensions.sandbox.opensandbox;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.harness.agent.sandbox.ExecResult;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxState;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.snapshot.NoopSnapshotSpec;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSandboxSnapshot;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotClient;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotSpec;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshot;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OpenSandboxClientTest {

    @Test
    void createCopiesMergedCreationSettingsIntoState() {
        OpenSandboxClientOptions defaults = new OpenSandboxClientOptions();
        defaults.setImage("ubuntu:24.04");
        defaults.setResourceLimits(Map.of("cpu", "2", "memory", "4Gi"));
        RecordingSdk sdk = new RecordingSdk();
        OpenSandboxClient client = new OpenSandboxClient(defaults, null, sdk);

        OpenSandbox sandbox = (OpenSandbox) client.create(workspace("/workspace"), null, null);
        OpenSandboxState state = (OpenSandboxState) sandbox.getState();

        assertEquals("ubuntu:24.04", state.getImage());
        assertEquals(Map.of("cpu", "2", "memory", "4Gi"), state.getResourceLimits());
        assertTrue(state.isSandboxOwned());
    }

    @Test
    void supportsRetentionForReusingLiveSandboxes() {
        assertTrue(new OpenSandboxClient().supportsRetention());
    }

    @Test
    void resumeRejectsAnotherProviderState() {
        OpenSandboxClient client = new OpenSandboxClient();

        assertThrows(IllegalArgumentException.class, () -> client.resume(new SandboxState() {}));
        assertThrows(IllegalArgumentException.class, () -> client.resume(null));
    }

    @Test
    void callOptionsAndSnapshotOverrideDefaults() throws Exception {
        OpenSandboxClientOptions defaults = new OpenSandboxClientOptions();
        defaults.setApiKey("default-key");
        RecordingSdk sdk = new RecordingSdk();
        OpenSandboxClient client = new OpenSandboxClient(defaults, null, sdk);
        OpenSandboxClientOptions call = new OpenSandboxClientOptions();
        call.setEndpoint("https://sandbox.example.com:8443");
        call.setApiKey("call-key");
        call.setImage("ubuntu:24.04");
        call.setEntrypoint(List.of("sleep", "infinity"));
        call.setResourceLimits(Map.of("cpu", "4", "memory", "8Gi"));
        call.setSandboxTimeoutSeconds(901);
        call.setReadyTimeoutSeconds(41);
        call.setRequestTimeoutSeconds(42);
        call.setRenewalExtendSeconds(600);
        call.setUseServerProxy(true);
        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);

        OpenSandbox sandbox =
                (OpenSandbox) client.create(workspace("/custom"), ignored -> snapshot, call);
        OpenSandboxState state = (OpenSandboxState) sandbox.getState();
        sandbox.start();

        assertEquals("ubuntu:24.04", state.getImage());
        assertEquals(List.of("sleep", "infinity"), state.getEntrypoint());
        assertEquals(Map.of("cpu", "4", "memory", "8Gi"), state.getResourceLimits());
        assertEquals(901, state.getSandboxTimeoutSeconds());
        assertSame(snapshot, state.getSnapshot());
        assertEquals("https://sandbox.example.com:8443", sdk.lastOptions.getEndpoint());
        assertEquals("call-key", sdk.lastOptions.getApiKey());
        assertEquals(41, sdk.lastOptions.getReadyTimeoutSeconds());
        assertEquals(42, sdk.lastOptions.getRequestTimeoutSeconds());
        assertEquals(600, sdk.lastOptions.getRenewalExtendSeconds());
        assertTrue(sdk.lastOptions.isUseServerProxy());
    }

    @Test
    void callOptionsOverrideOnlyExplicitValues() throws Exception {
        OpenSandboxClientOptions defaults = new OpenSandboxClientOptions();
        defaults.setEndpoint("https://sandbox.example.com:8443");
        defaults.setApiKey("default-key");
        defaults.setImage("ubuntu:24.04");
        defaults.setRenewalExtendSeconds(300);
        defaults.setUseServerProxy(true);
        RecordingSdk sdk = new RecordingSdk();
        OpenSandboxClient client = new OpenSandboxClient(defaults, null, sdk);
        OpenSandboxClientOptions call = new OpenSandboxClientOptions();
        call.setApiKey("call-key");

        OpenSandbox sandbox = (OpenSandbox) client.create(workspace("/workspace"), null, call);
        sandbox.start();

        assertEquals("https://sandbox.example.com:8443", sdk.lastOptions.getEndpoint());
        assertEquals("call-key", sdk.lastOptions.getApiKey());
        assertEquals("ubuntu:24.04", sdk.lastOptions.getImage());
        assertEquals(300, sdk.lastOptions.getRenewalExtendSeconds());
        assertTrue(sdk.lastOptions.isUseServerProxy());
    }

    @Test
    void explicitZeroRenewalDisablesConfiguredDefault() throws Exception {
        OpenSandboxClientOptions defaults = new OpenSandboxClientOptions();
        defaults.setRenewalExtendSeconds(600);
        RecordingSdk sdk = new RecordingSdk();
        OpenSandboxClient client = new OpenSandboxClient(defaults, null, sdk);
        OpenSandboxClientOptions call = new OpenSandboxClientOptions();
        call.setRenewalExtendSeconds(0);

        OpenSandbox sandbox = (OpenSandbox) client.create(workspace("/workspace"), null, call);
        sandbox.start();

        assertEquals(0, sdk.lastOptions.getRenewalExtendSeconds());
    }

    @Test
    void nullApiKeyDoesNotOverrideConfiguredDefault() throws Exception {
        OpenSandboxClientOptions defaults = new OpenSandboxClientOptions();
        defaults.setApiKey("default-key");
        RecordingSdk sdk = new RecordingSdk();
        OpenSandboxClient client = new OpenSandboxClient(defaults, null, sdk);
        OpenSandboxClientOptions call = new OpenSandboxClientOptions();
        call.setApiKey(null);

        OpenSandbox sandbox = (OpenSandbox) client.create(workspace("/workspace"), null, call);
        sandbox.start();

        assertEquals("default-key", sdk.lastOptions.getApiKey());
    }

    @Test
    void createWithNullInputsUsesIndependentDefaults() {
        RecordingSdk sdk = new RecordingSdk();
        OpenSandboxClient client = new OpenSandboxClient(null, null, sdk);

        OpenSandbox sandbox = (OpenSandbox) client.create(null, null, null);
        OpenSandboxState state = (OpenSandboxState) sandbox.getState();

        assertEquals("ubuntu:22.04", state.getImage());
        assertEquals("/workspace", state.getWorkspaceSpec().getRoot());
    }

    @Test
    void nullSdkAllowsLazyOfficialClientConstruction() {
        OpenSandboxClient client = new OpenSandboxClient(null, null, null);

        OpenSandbox sandbox = (OpenSandbox) client.create(null, null, null);
        OpenSandboxState state = (OpenSandboxState) sandbox.getState();

        assertEquals("ubuntu:22.04", state.getImage());
    }

    @Test
    void resumeRetainsProvidedState() {
        RecordingSdk sdk = new RecordingSdk();
        OpenSandboxClient client = new OpenSandboxClient(new OpenSandboxClientOptions(), null, sdk);
        OpenSandboxState state = new OpenSandboxState();
        state.setWorkspaceSpec(workspace("/resumed"));

        OpenSandbox resumed = (OpenSandbox) client.resume(state);

        assertSame(state, resumed.getState());
    }

    @Test
    void resumeCallOptionsOverrideClientDefaults() throws Exception {
        OpenSandboxClientOptions defaults = new OpenSandboxClientOptions();
        defaults.setEndpoint("https://default.example.com");
        defaults.setApiKey("default-key");
        defaults.setReadyTimeoutSeconds(30);
        defaults.setRequestTimeoutSeconds(30);
        defaults.setUseServerProxy(false);
        RecordingSdk sdk = new RecordingSdk();
        OpenSandboxClient client = new OpenSandboxClient(defaults, null, sdk);
        OpenSandboxClientOptions call = new OpenSandboxClientOptions();
        call.setEndpoint("https://sandbox.example.com:8443");
        call.setApiKey("call-key");
        call.setSandboxTimeoutSeconds(901);
        call.setReadyTimeoutSeconds(41);
        call.setRequestTimeoutSeconds(42);
        call.setUseServerProxy(true);
        OpenSandboxState state = new OpenSandboxState();
        state.setSandboxId("sandbox-existing");
        state.setWorkspaceSpec(workspace("/resumed"));

        OpenSandbox resumed = (OpenSandbox) client.resume(state, call);
        resumed.start();

        assertSame(state, resumed.getState());
        assertEquals("sandbox-existing", sdk.lastConnectedId);
        assertEquals(901, state.getSandboxTimeoutSeconds());
        assertEquals(List.of(Duration.ofSeconds(901)), sdk.renewedTimeouts);
        assertEquals("https://sandbox.example.com:8443", sdk.lastConnectOptions.getEndpoint());
        assertEquals("call-key", sdk.lastConnectOptions.getApiKey());
        assertEquals(41, sdk.lastConnectOptions.getReadyTimeoutSeconds());
        assertEquals(42, sdk.lastConnectOptions.getRequestTimeoutSeconds());
        assertTrue(sdk.lastConnectOptions.isUseServerProxy());
    }

    @Test
    void resumeWithoutCallTimeoutKeepsPersistedTimeout() throws Exception {
        OpenSandboxClientOptions defaults = new OpenSandboxClientOptions();
        defaults.setSandboxTimeoutSeconds(600);
        RecordingSdk sdk = new RecordingSdk();
        OpenSandboxClient client = new OpenSandboxClient(defaults, null, sdk);
        OpenSandboxState state = new OpenSandboxState();
        state.setSandboxId("sandbox-existing");
        state.setSandboxTimeoutSeconds(901);
        state.setWorkspaceSpec(workspace("/resumed"));

        OpenSandbox resumed = (OpenSandbox) client.resume(state);
        resumed.start();

        assertEquals(901, state.getSandboxTimeoutSeconds());
        assertEquals(List.of(Duration.ofSeconds(901)), sdk.renewedTimeouts);
    }

    @Test
    void createRejectsRelativeWorkspaceRoot() {
        OpenSandboxClient client = new OpenSandboxClient();

        assertThrows(
                SandboxException.SandboxConfigurationException.class,
                () -> client.create(workspace("relative-workspace"), null, null));
    }

    @Test
    void resumeRejectsMissingWorkspaceRoot() {
        OpenSandboxClient client = new OpenSandboxClient();
        OpenSandboxState state = new OpenSandboxState();
        state.setSandboxId("sandbox-existing");
        state.setWorkspaceSpec(workspace(null));

        assertThrows(
                SandboxException.SandboxConfigurationException.class, () -> client.resume(state));
    }

    @Test
    void deleteHandlesNullSuccessAndFailure() throws Exception {
        OpenSandboxClient client = new OpenSandboxClient();
        Sandbox successful = mock(Sandbox.class);
        Sandbox failing = mock(Sandbox.class);
        doThrow(new IOException("shutdown failed")).when(failing).shutdown();

        client.delete(null);
        client.delete(successful);
        SandboxException.SandboxRuntimeException failure =
                assertThrows(
                        SandboxException.SandboxRuntimeException.class,
                        () -> client.delete(failing));

        verify(successful).shutdown();
        assertInstanceOf(IOException.class, failure.getCause());
    }

    @Test
    void clientSerializationRoundTripsState() {
        OpenSandboxClient client = new OpenSandboxClient();
        OpenSandboxState state = new OpenSandboxState();
        state.setSessionId("session-serialized");
        state.setWorkspaceSpec(workspace("/workspace"));

        String json = client.serializeState(state);
        SandboxState restored = client.deserializeState(json);

        OpenSandboxState decoded = assertInstanceOf(OpenSandboxState.class, restored);
        assertEquals("session-serialized", decoded.getSessionId());
    }

    @Test
    void clientSerializationWrapsMapperFailures() throws Exception {
        ObjectMapper mapper = mock(ObjectMapper.class);
        JsonProcessingException failure = new JsonProcessingException("broken") {};
        when(mapper.writeValueAsString(any())).thenThrow(failure);
        when(mapper.readValue(anyString(), eq(SandboxState.class))).thenThrow(failure);
        OpenSandboxClient client =
                new OpenSandboxClient(new OpenSandboxClientOptions(), mapper, new RecordingSdk());

        assertThrows(
                SandboxException.SandboxConfigurationException.class,
                () -> client.serializeState(new OpenSandboxState()));
        assertThrows(
                SandboxException.SandboxConfigurationException.class,
                () -> client.deserializeState("{}"));
    }

    @Test
    void deserializeStateRebindsRemoteSnapshotClientFromSpec() throws Exception {
        OpenSandboxClient client = new OpenSandboxClient();
        RemoteSnapshotClient snapshotClient = mock(RemoteSnapshotClient.class);
        when(snapshotClient.download("snapshot-1"))
                .thenReturn(new ByteArrayInputStream(new byte[] {7}));
        OpenSandboxState state = new OpenSandboxState();
        state.setSessionId("session-remote");
        state.setSnapshot(new RemoteSandboxSnapshot("snapshot-1"));
        String json = client.serializeState(state);

        SandboxState restored =
                client.deserializeState(json, new RemoteSnapshotSpec(snapshotClient));

        SandboxSnapshot snapshot =
                assertInstanceOf(RemoteSandboxSnapshot.class, restored.getSnapshot());
        assertEquals("snapshot-1", snapshot.getId());
        try (InputStream archive = snapshot.restore()) {
            assertArrayEquals(new byte[] {7}, archive.readAllBytes());
        }
        verify(snapshotClient).download("snapshot-1");
    }

    @Test
    void deserializeStateWithoutRemoteSpecSkipsRebinding() {
        OpenSandboxClient client = new OpenSandboxClient();
        OpenSandboxState state = new OpenSandboxState();
        state.setSessionId("session-local");
        state.setSnapshot(new RemoteSandboxSnapshot("snapshot-1"));
        String json = client.serializeState(state);

        SandboxState restored = client.deserializeState(json, new NoopSnapshotSpec());

        assertEquals("snapshot-1", restored.getSnapshot().getId());
    }

    private static WorkspaceSpec workspace(String root) {
        WorkspaceSpec spec = new WorkspaceSpec();
        spec.setRoot(root);
        return spec;
    }

    private static final class RecordingSdk implements OpenSandboxSdk {
        private OpenSandboxClientOptions lastOptions;
        private OpenSandboxClientOptions lastConnectOptions;
        private String lastConnectedId;
        private final List<Duration> renewedTimeouts = new ArrayList<>();
        private final Handle handle =
                new Handle() {
                    @Override
                    public String id() {
                        return lastConnectedId != null ? lastConnectedId : "sandbox-created";
                    }

                    @Override
                    public ExecResult exec(
                            String command, String workingDirectory, int timeoutSeconds) {
                        return new ExecResult(0, "", "", false);
                    }

                    @Override
                    public InputStream read(String absolutePath) {
                        return new ByteArrayInputStream(new byte[0]);
                    }

                    @Override
                    public void write(String absolutePath, byte[] content) {}

                    @Override
                    public void renew(Duration timeout) {
                        renewedTimeouts.add(timeout);
                    }

                    @Override
                    public void close() {}
                };

        @Override
        public Handle create(OpenSandboxState state, OpenSandboxClientOptions options) {
            lastOptions = options;
            return handle;
        }

        @Override
        public Handle connect(String sandboxId, OpenSandboxClientOptions options) {
            lastConnectOptions = options;
            lastConnectedId = sandboxId;
            return handle;
        }

        @Override
        public void kill(String sandboxId, OpenSandboxClientOptions options) {}

        @Override
        public boolean isNotFound(Throwable error) {
            return false;
        }
    }
}
