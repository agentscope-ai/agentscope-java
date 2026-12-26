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
package io.agentscope.harness.agent.sandbox.impl.bubblewrap;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxClient;
import io.agentscope.harness.agent.sandbox.SandboxErrorCode;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxState;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.json.HarnessSandboxJacksonModule;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSandboxSnapshot;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotSpec;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshot;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link SandboxClient} implementation for the Linux Bubblewrap ({@code bwrap}) local sandbox
 * backend.
 *
 * <p>Manages isolated host workspace and {@code /tmp} bind-mount directories and executes sandboxed
 * commands via {@code bwrap} without requiring a background container daemon.
 */
public class BubblewrapSandboxClient implements SandboxClient<BubblewrapSandboxClientOptions> {

    private static final Logger log = LoggerFactory.getLogger(BubblewrapSandboxClient.class);

    private final ObjectMapper objectMapper;

    public BubblewrapSandboxClient() {
        this.objectMapper =
                new ObjectMapper()
                        .findAndRegisterModules()
                        .registerModule(new HarnessSandboxJacksonModule());
    }

    public BubblewrapSandboxClient(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public Sandbox create(
            WorkspaceSpec workspaceSpec,
            SandboxSnapshotSpec snapshotSpec,
            BubblewrapSandboxClientOptions options) {
        String sessionId = UUID.randomUUID().toString();
        String bwrapBinary =
                options != null
                                && options.getBwrapBinary() != null
                                && !options.getBwrapBinary().isBlank()
                        ? options.getBwrapBinary().strip()
                        : "bwrap";
        WorkspaceSpec effectiveSpec =
                workspaceSpec != null ? workspaceSpec.copy() : new WorkspaceSpec();
        String workspaceRoot;
        if (options != null && options.isWorkspaceRootExplicitlySet()) {
            workspaceRoot =
                    options.getWorkspaceRoot() == null ? "" : options.getWorkspaceRoot().strip();
        } else if (workspaceSpec != null && workspaceSpec.isRootExplicitlySet()) {
            workspaceRoot = workspaceSpec.getRoot() == null ? "" : workspaceSpec.getRoot().strip();
        } else {
            workspaceRoot =
                    options != null
                                    && options.getWorkspaceRoot() != null
                                    && !options.getWorkspaceRoot().isBlank()
                            ? options.getWorkspaceRoot().strip()
                            : "/workspace";
        }

        BubblewrapSandbox.validateWorkspaceMountPath(workspaceRoot);
        effectiveSpec.setRoot(workspaceRoot);

        BubblewrapSandboxState state = new BubblewrapSandboxState();
        state.setSessionId(sessionId);
        state.setWorkspaceSpec(effectiveSpec);
        state.setBwrapBinary(bwrapBinary);
        state.setWorkspaceRoot(workspaceRoot);
        state.setDirectoriesOwned(true);
        state.setWorkspaceRootReady(false);

        if (options != null) {
            state.setAllowNetwork(options.isAllowNetwork());
            state.setHostBaseDir(options.getHostBaseDir());
            state.setHostCacheDir(options.getHostCacheDir());
            if (options.getEnvironment() != null) {
                state.setEnvironment(new LinkedHashMap<>(options.getEnvironment()));
            }
            if (options.getAdditionalArgs() != null) {
                state.setAdditionalArgs(new ArrayList<>(options.getAdditionalArgs()));
            }
        }

        if (snapshotSpec != null) {
            state.setSnapshot(snapshotSpec.build(sessionId));
        }

        log.debug(
                "[sandbox-bwrap] Creating new sandbox: id={}, allowNetwork={}",
                sessionId,
                state.isAllowNetwork());
        return new BubblewrapSandbox(state);
    }

    @Override
    public Sandbox resume(SandboxState state) {
        if (!(state instanceof BubblewrapSandboxState bwrapState)) {
            throw new IllegalArgumentException(
                    "Expected BubblewrapSandboxState but got: "
                            + (state == null ? "null" : state.getClass().getName()));
        }
        BubblewrapSandbox.validateWorkspaceMountPath(bwrapState.getWorkspaceRoot());
        log.debug(
                "[sandbox-bwrap] Resuming sandbox: id={}, hostWorkdir={}",
                bwrapState.getSessionId(),
                bwrapState.getHostWorkdir());
        return new BubblewrapSandbox(bwrapState);
    }

    @Override
    public Sandbox resume(SandboxState state, BubblewrapSandboxClientOptions options) {
        BubblewrapSandbox sandbox = (BubblewrapSandbox) resume(state);
        if (options != null) {
            BubblewrapSandboxState bwrapState = (BubblewrapSandboxState) sandbox.getState();
            if (options.getBwrapBinary() != null && !options.getBwrapBinary().isBlank()) {
                bwrapState.setBwrapBinary(options.getBwrapBinary().strip());
            }
            bwrapState.setAllowNetwork(options.isAllowNetwork());
            if (options.getHostBaseDir() != null) {
                bwrapState.setHostBaseDir(options.getHostBaseDir());
            }
            if (options.getHostCacheDir() != null) {
                bwrapState.setHostCacheDir(options.getHostCacheDir());
            }
            if (options.getEnvironment() != null && !options.getEnvironment().isEmpty()) {
                bwrapState.setEnvironment(new LinkedHashMap<>(options.getEnvironment()));
            }
            if (options.getAdditionalArgs() != null && !options.getAdditionalArgs().isEmpty()) {
                bwrapState.setAdditionalArgs(new ArrayList<>(options.getAdditionalArgs()));
            }
        }
        return sandbox;
    }

    @Override
    public void delete(Sandbox sandbox) {
        if (!(sandbox instanceof BubblewrapSandbox)) {
            throw new IllegalArgumentException("Expected a BubblewrapSandbox");
        }
        try {
            // Explicit deletion must not persist a final workspace snapshot.
            sandbox.shutdown();
        } catch (Exception e) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_STOP_ERROR,
                    "Failed to delete Bubblewrap sandbox",
                    e);
        }
    }

    /** Bubblewrap supports retaining host workspace bind directories between calls. */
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
                    "Failed to serialize Bubblewrap sandbox state", e);
        }
    }

    @Override
    public SandboxState deserializeState(String json) {
        try {
            return objectMapper.readValue(json, SandboxState.class);
        } catch (Exception e) {
            throw new SandboxException.SandboxConfigurationException(
                    "Failed to deserialize Bubblewrap sandbox state", e);
        }
    }

    @Override
    public SandboxState deserializeState(String json, SandboxSnapshotSpec snapshotSpec) {
        try {
            SandboxState state = objectMapper.readValue(json, SandboxState.class);
            rebindRemoteSnapshot(state, snapshotSpec);
            return state;
        } catch (Exception e) {
            throw new SandboxException.SandboxConfigurationException(
                    "Failed to deserialize Bubblewrap sandbox state", e);
        }
    }

    private static void rebindRemoteSnapshot(SandboxState state, SandboxSnapshotSpec snapshotSpec) {
        if (!(snapshotSpec instanceof RemoteSnapshotSpec remoteSnapshotSpec)) {
            return;
        }
        SandboxSnapshot snapshot = state.getSnapshot();
        if (!(snapshot instanceof RemoteSandboxSnapshot)) {
            return;
        }
        state.setSnapshot(
                new RemoteSandboxSnapshot(remoteSnapshotSpec.getClient(), snapshot.getId()));
    }
}
