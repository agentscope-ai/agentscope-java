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
package io.agentscope.extensions.sandbox.floo;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxClient;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxState;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.json.HarnessSandboxJacksonModule;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** {@link SandboxClient} for Floo. */
public class FlooSandboxClient implements SandboxClient<FlooSandboxClientOptions> {

    private static final Logger log = LoggerFactory.getLogger(FlooSandboxClient.class);

    private final ObjectMapper objectMapper;
    private final FlooSandboxClientOptions defaultOptions;

    public FlooSandboxClient() {
        this(new FlooSandboxClientOptions(), null);
    }

    public FlooSandboxClient(
            FlooSandboxClientOptions defaultOptions, ObjectMapper objectMapper) {
        this.defaultOptions =
                defaultOptions != null ? defaultOptions : new FlooSandboxClientOptions();
        this.objectMapper =
                objectMapper != null
                        ? objectMapper
                        : new ObjectMapper()
                                .findAndRegisterModules()
                                .registerModule(new HarnessSandboxJacksonModule())
                                .registerModule(new FlooHarnessSandboxJacksonModule());
    }

    @Override
    public Sandbox create(
            WorkspaceSpec workspaceSpec,
            SandboxSnapshotSpec snapshotSpec,
            FlooSandboxClientOptions options) {
        String sessionId = UUID.randomUUID().toString();
        FlooSandboxClientOptions merged = merge(options);

        FlooSandboxState state = new FlooSandboxState();
        state.setSessionId(sessionId);
        state.setWorkspaceSpec(workspaceSpec);
        state.setWorkspaceRoot(merged.getWorkspaceRoot());
        state.setImage(merged.getImage());
        state.setSandboxOwned(true);
        state.setWorkspaceRootReady(false);

        if (snapshotSpec != null) {
            state.setSnapshot(snapshotSpec.build(sessionId));
        }

        log.debug("[sandbox-floo] Creating sandbox sessionId={}", sessionId);
        return new FlooSandbox(state, new FlooHttp(merged));
    }

    @Override
    public Sandbox resume(SandboxState state) {
        if (!(state instanceof FlooSandboxState d)) {
            throw new IllegalArgumentException(
                    "Expected FlooSandboxState but got: " + state.getClass().getName());
        }
        return new FlooSandbox(d, new FlooHttp(merge(null)));
    }

    @Override
    public void delete(Sandbox sandbox) {}

    @Override
    public String serializeState(SandboxState state) {
        try {
            return objectMapper.writeValueAsString(state);
        } catch (Exception e) {
            throw new SandboxException.SandboxConfigurationException(
                    "Failed to serialize Floo sandbox state", e);
        }
    }

    @Override
    public SandboxState deserializeState(String json) {
        try {
            return objectMapper.readValue(json, SandboxState.class);
        } catch (Exception e) {
            throw new SandboxException.SandboxConfigurationException(
                    "Failed to deserialize Floo sandbox state", e);
        }
    }

    private FlooSandboxClientOptions merge(FlooSandboxClientOptions call) {
        FlooSandboxClientOptions o = copy(defaultOptions);
        if (call == null) {
            return o;
        }
        if (call.getApiKey() != null) {
            o.setApiKey(call.getApiKey());
        }
        if (call.getApiBaseUrl() != null) {
            o.setApiBaseUrl(call.getApiBaseUrl());
        }
        if (call.getImage() != null) {
            o.setImage(call.getImage());
        }
        if (call.getWorkspaceRoot() != null) {
            o.setWorkspaceRoot(call.getWorkspaceRoot());
        }
        if (call.getHttpClient() != null) {
            o.setHttpClient(call.getHttpClient());
        }
        o.setConnectTimeoutSeconds(call.getConnectTimeoutSeconds());
        o.setReadTimeoutSeconds(call.getReadTimeoutSeconds());
        o.setMaxRetries(call.getMaxRetries());
        return o;
    }

    private static FlooSandboxClientOptions copy(FlooSandboxClientOptions src) {
        FlooSandboxClientOptions o = new FlooSandboxClientOptions();
        o.setApiKey(src.getApiKey());
        o.setApiBaseUrl(src.getApiBaseUrl());
        o.setImage(src.getImage());
        o.setWorkspaceRoot(src.getWorkspaceRoot());
        o.setHttpClient(src.getHttpClient());
        o.setConnectTimeoutSeconds(src.getConnectTimeoutSeconds());
        o.setReadTimeoutSeconds(src.getReadTimeoutSeconds());
        o.setMaxRetries(src.getMaxRetries());
        return o;
    }
}
