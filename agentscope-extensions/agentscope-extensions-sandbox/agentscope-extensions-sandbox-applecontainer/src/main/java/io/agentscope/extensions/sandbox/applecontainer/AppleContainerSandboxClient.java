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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxClient;
import io.agentscope.harness.agent.sandbox.SandboxErrorCode;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxState;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.json.HarnessSandboxJacksonModule;
import io.agentscope.harness.agent.sandbox.layout.WorkspaceProjectionEntry;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshot;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec;
import java.util.UUID;

/** Creates and resumes SDK-managed Linux containers on Apple Silicon Macs. */
public class AppleContainerSandboxClient
        implements SandboxClient<AppleContainerSandboxClientOptions> {

    private final ObjectMapper objectMapper;
    private final AppleContainerCli cli;

    public AppleContainerSandboxClient() {
        this(new AppleContainerCli());
    }

    AppleContainerSandboxClient(AppleContainerCli cli) {
        this.cli = cli;
        this.objectMapper =
                new ObjectMapper()
                        .findAndRegisterModules()
                        .registerModule(new HarnessSandboxJacksonModule());
        objectMapper.registerSubtypes(AppleContainerSandboxState.class);
    }

    @Override
    public Sandbox create(
            WorkspaceSpec workspaceSpec,
            SandboxSnapshotSpec snapshotSpec,
            AppleContainerSandboxClientOptions options) {
        AppleContainerSandboxState state = new AppleContainerSandboxState();
        state.setSessionId(UUID.randomUUID().toString());
        state.setWorkspaceSpec(workspaceSpec == null ? new WorkspaceSpec() : workspaceSpec.copy());
        if (snapshotSpec != null) {
            state.setSnapshot(snapshotSpec.build(state.getSessionId()));
        }
        return resume(state, options != null ? options : new AppleContainerSandboxClientOptions());
    }

    @Override
    public Sandbox resume(SandboxState state) {
        return resume(state, null);
    }

    @Override
    public Sandbox resume(SandboxState state, AppleContainerSandboxClientOptions options) {
        if (!(state instanceof AppleContainerSandboxState appleState)) {
            throw new IllegalArgumentException("Expected AppleContainerSandboxState");
        }
        WorkspaceSpec workspace = appleState.getWorkspaceSpec();
        if (workspace != null && !workspace.isRootExplicitlySet()) {
            if (options != null) {
                workspace.setRoot(options.getWorkspaceRoot());
            } else if (appleState.previousWorkspaceRoot() != null) {
                workspace.setRoot(appleState.previousWorkspaceRoot());
            }
        }
        AppleContainerSandboxClientOptions replacement = null;
        if (appleState.getContainerId() == null) {
            if (options != null) {
                appleState.setImage(options.getImage());
            }
        } else if (workspace != null) {
            // Revocation must target the original root. Keep this call's settings for a
            // replacement only if inspection confirms that the retained container is gone.
            replacement =
                    new AppleContainerSandboxClientOptions()
                            .image(options != null ? options.getImage() : appleState.getImage())
                            .workspaceRoot(workspace.getRoot());
            if (appleState.previousWorkspaceRoot() != null) {
                workspace.setRoot(appleState.previousWorkspaceRoot());
            }
        }
        validate(appleState);
        cli.checkHost();
        // For a retained ID, start() already checks the CLI with a label-filtered lookup.
        // A transient lookup failure here could make DELETE fall back to a fresh container.
        if (appleState.getContainerId() == null) {
            cli.checkCli();
        }
        return new AppleContainerSandbox(appleState, cli, replacement);
    }

    static void validateSettings(String image, String root) {
        if (image == null || image.isBlank() || image.startsWith("-") || image.contains("\0")) {
            throw new SandboxException.SandboxConfigurationException(
                    "Invalid Apple Container image");
        }
        if (root == null
                || !root.startsWith("/")
                || root.equals("/")
                || !AppleContainerSandbox.isValidPath(root)) {
            throw new SandboxException.SandboxConfigurationException(
                    "Apple Container requires an absolute workspace directory below /");
        }
    }

    static void validate(AppleContainerSandboxState state) {
        WorkspaceSpec workspace = state.getWorkspaceSpec();
        validateSettings(state.getImage(), workspace == null ? null : workspace.getRoot());
        // WorkspaceSpecApplier materializes ordinary entries on the host. A guest path must
        // never be used as a host destination. Projections are applied via the tar transport.
        if (workspace.getEntries().values().stream()
                .anyMatch(entry -> !(entry instanceof WorkspaceProjectionEntry))) {
            throw new SandboxException.SandboxConfigurationException(
                    "Apple Container supports workspace projections only. Use uploadFile for"
                            + " individual files.");
        }
        String id = state.getContainerId();
        if (state.getSessionId() == null
                || !state.getSessionId().matches("[0-9a-f-]{36}")
                || (id != null && !id.matches("agentscope-[0-9a-f-]{36}"))) {
            throw new SandboxException.SandboxConfigurationException(
                    "Invalid Apple Container sandbox identity");
        }
        state.rememberWorkspaceRoot();
    }

    @Override
    public void delete(Sandbox sandbox) {
        if (!(sandbox instanceof AppleContainerSandbox appleSandbox)) {
            throw new IllegalArgumentException("Expected AppleContainerSandbox");
        }
        try {
            appleSandbox.shutdown();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_STOP_ERROR,
                    "Apple Container sandbox deletion interrupted",
                    e);
        }
    }

    @Override
    public boolean supportsRetention() {
        return true;
    }

    @Override
    public String serializeState(SandboxState state) {
        if (state instanceof AppleContainerSandboxState appleState) {
            appleState.checkedWorkspaceRoot();
        }
        try {
            return objectMapper.writeValueAsString(state);
        } catch (Exception e) {
            throw new SandboxException.SandboxConfigurationException(
                    "Failed to serialize Apple Container sandbox state", e);
        }
    }

    @Override
    public SandboxState deserializeState(String json) {
        try {
            AppleContainerSandboxState state =
                    objectMapper.readValue(json, AppleContainerSandboxState.class);
            if (state.getWorkspaceSpec() != null) {
                state.rememberWorkspaceRoot();
            }
            return state;
        } catch (Exception e) {
            throw new SandboxException.SandboxConfigurationException(
                    "Failed to deserialize Apple Container sandbox state", e);
        }
    }

    @Override
    public SandboxState deserializeState(String json, SandboxSnapshotSpec snapshotSpec) {
        SandboxState state = deserializeState(json);
        if (snapshotSpec != null) {
            SandboxSnapshot previous = state.getSnapshot();
            // Rebind the current store while preserving a real archive id. A no-op snapshot
            // uses the same placeholder for every session and cannot identify an archive.
            String id =
                    previous != null && previous.isPersistenceEnabled()
                            ? previous.getId()
                            : state.getSessionId();
            state.setSnapshot(snapshotSpec.build(id));
        }
        return state;
    }
}
