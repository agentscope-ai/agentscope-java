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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxClient;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxState;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.json.HarnessSandboxJacksonModule;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSandboxSnapshot;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotSpec;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec;
import java.util.UUID;

/** {@link SandboxClient} backed by OpenSandbox. */
public class OpenSandboxClient implements SandboxClient<OpenSandboxClientOptions> {
    private final ObjectMapper objectMapper;
    private final OpenSandboxClientOptions defaultOptions;
    private final OpenSandboxSdk sdk;

    public OpenSandboxClient() {
        this(new OpenSandboxClientOptions(), null);
    }

    public OpenSandboxClient(OpenSandboxClientOptions defaultOptions, ObjectMapper objectMapper) {
        this(defaultOptions, objectMapper, new OfficialOpenSandboxSdk());
    }

    OpenSandboxClient(
            OpenSandboxClientOptions defaultOptions,
            ObjectMapper objectMapper,
            OpenSandboxSdk sdk) {
        this.defaultOptions =
                defaultOptions != null
                        ? OpenSandboxClientOptions.copyOf(defaultOptions)
                        : new OpenSandboxClientOptions();
        this.objectMapper =
                objectMapper != null
                        ? objectMapper
                        : new ObjectMapper()
                                .findAndRegisterModules()
                                .registerModule(new HarnessSandboxJacksonModule())
                                .registerModule(new OpenSandboxHarnessSandboxJacksonModule());
        this.sdk = sdk != null ? sdk : new OfficialOpenSandboxSdk();
    }

    @Override
    public Sandbox create(
            WorkspaceSpec workspaceSpec,
            SandboxSnapshotSpec snapshotSpec,
            OpenSandboxClientOptions options) {
        OpenSandboxClientOptions merged = merge(options);
        OpenSandboxState state = new OpenSandboxState();
        state.setSessionId(UUID.randomUUID().toString());
        WorkspaceSpec effectiveWorkspaceSpec =
                workspaceSpec != null ? workspaceSpec.copy() : new WorkspaceSpec();
        requireAbsoluteWorkspaceRoot(effectiveWorkspaceSpec.getRoot());
        state.setWorkspaceSpec(effectiveWorkspaceSpec);
        state.setImage(merged.getImage());
        state.setEntrypoint(merged.getEntrypoint());
        state.setResourceLimits(merged.getResourceLimits());
        state.setSandboxTimeoutSeconds(merged.getSandboxTimeoutSeconds());
        state.setSandboxOwned(true);
        state.setWorkspaceRootReady(false);
        if (snapshotSpec != null) {
            state.setSnapshot(snapshotSpec.build(state.getSessionId()));
        }
        return new OpenSandbox(state, merged, sdk);
    }

    @Override
    public Sandbox resume(SandboxState state) {
        return resume(state, null);
    }

    @Override
    public Sandbox resume(SandboxState state, OpenSandboxClientOptions options) {
        if (!(state instanceof OpenSandboxState openSandboxState)) {
            throw new IllegalArgumentException(
                    "Expected OpenSandboxState but got "
                            + (state == null ? "null" : state.getClass().getName()));
        }
        OpenSandboxClientOptions merged = merge(options);
        requireAbsoluteWorkspaceRoot(
                openSandboxState.getWorkspaceSpec() == null
                        ? null
                        : openSandboxState.getWorkspaceSpec().getRoot());
        if (options == null || !options.isSandboxTimeoutSecondsSet()) {
            merged.setSandboxTimeoutSeconds(openSandboxState.getSandboxTimeoutSeconds());
        }
        openSandboxState.setSandboxTimeoutSeconds(merged.getSandboxTimeoutSeconds());
        return new OpenSandbox(openSandboxState, merged, sdk);
    }

    @Override
    public void delete(Sandbox sandbox) {
        if (sandbox != null) {
            try {
                sandbox.shutdown();
            } catch (Exception e) {
                throw new SandboxException.SandboxRuntimeException(
                        "Failed to delete OpenSandbox", e);
            }
        }
    }

    /**
     * OpenSandbox supports reusing live instances between SDK-managed calls. {@code start()}
     * refreshes the provider timeout on every resume, {@code stop()} only closes the connection,
     * and {@code shutdown()}/{@code delete()} remain destructive.
     */
    @Override
    public boolean supportsRetention() {
        return true;
    }

    @Override
    public String serializeState(SandboxState state) {
        try {
            return objectMapper.writeValueAsString(state);
        } catch (Exception e) {
            throw new SandboxException.SandboxConfigurationException(
                    "Failed to serialize OpenSandbox state", e);
        }
    }

    @Override
    public SandboxState deserializeState(String json) {
        try {
            return objectMapper.readValue(json, SandboxState.class);
        } catch (Exception e) {
            throw new SandboxException.SandboxConfigurationException(
                    "Failed to deserialize OpenSandbox state", e);
        }
    }

    /**
     * {@link RemoteSandboxSnapshot} serializes only its id, so a restored snapshot has no
     * storage client; re-inject it from the live spec before the snapshot is used.
     */
    @Override
    public SandboxState deserializeState(String json, SandboxSnapshotSpec snapshotSpec) {
        SandboxState state = deserializeState(json);
        if (state != null
                && snapshotSpec instanceof RemoteSnapshotSpec remote
                && state.getSnapshot() instanceof RemoteSandboxSnapshot snapshot
                && snapshot.getId() != null) {
            state.setSnapshot(new RemoteSandboxSnapshot(remote.getClient(), snapshot.getId()));
        }
        return state;
    }

    private OpenSandboxClientOptions merge(OpenSandboxClientOptions call) {
        OpenSandboxClientOptions merged = OpenSandboxClientOptions.copyOf(defaultOptions);
        if (call == null) {
            return merged;
        }
        if (call.isEndpointSet()) {
            merged.setEndpoint(call.getEndpoint());
        }
        if (call.isApiKeySet()) {
            merged.setApiKey(call.getApiKey());
        }
        if (call.isImageSet()) {
            merged.setImage(call.getImage());
        }
        if (call.isEntrypointSet()) {
            merged.setEntrypoint(call.getEntrypoint());
        }
        if (call.isResourceLimitsSet()) {
            merged.setResourceLimits(call.getResourceLimits());
        }
        if (call.isSandboxTimeoutSecondsSet()) {
            merged.setSandboxTimeoutSeconds(call.getSandboxTimeoutSeconds());
        }
        if (call.isReadyTimeoutSecondsSet()) {
            merged.setReadyTimeoutSeconds(call.getReadyTimeoutSeconds());
        }
        if (call.isRequestTimeoutSecondsSet()) {
            merged.setRequestTimeoutSeconds(call.getRequestTimeoutSeconds());
        }
        if (call.isRenewalExtendSecondsSet()) {
            merged.setRenewalExtendSeconds(call.getRenewalExtendSeconds());
        }
        if (call.isUseServerProxySet()) {
            merged.setUseServerProxy(call.isUseServerProxy());
        }
        return merged;
    }

    static void requireAbsoluteWorkspaceRoot(String workspaceRoot) {
        if (workspaceRoot == null
                || workspaceRoot.isBlank()
                || !workspaceRoot.strip().startsWith("/")) {
            throw new SandboxException.SandboxConfigurationException(
                    "OpenSandbox workspaceRoot must be an absolute in-sandbox path but was: "
                            + workspaceRoot);
        }
    }
}
