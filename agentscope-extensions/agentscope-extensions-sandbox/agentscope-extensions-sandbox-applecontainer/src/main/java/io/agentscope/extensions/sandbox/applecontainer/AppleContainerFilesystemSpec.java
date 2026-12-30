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

import io.agentscope.harness.agent.filesystem.spec.SandboxFilesystemSpec;
import io.agentscope.harness.agent.sandbox.SandboxClient;
import io.agentscope.harness.agent.sandbox.SandboxReleasePolicy;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.snapshot.NoopSnapshotSpec;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec;

/** Configures a sandbox filesystem backed by the macOS Apple Container CLI. */
public class AppleContainerFilesystemSpec extends SandboxFilesystemSpec {

    private String image = AppleContainerSandboxClientOptions.DEFAULT_IMAGE;
    private WorkspaceSpec workspace = new WorkspaceSpec();

    @Override
    public AppleContainerFilesystemSpec releasePolicy(SandboxReleasePolicy policy) {
        super.releasePolicy(policy);
        return this;
    }

    public AppleContainerFilesystemSpec image(String image) {
        this.image = image;
        return this;
    }

    public AppleContainerFilesystemSpec workspaceRoot(String workspaceRoot) {
        workspace.setRoot(workspaceRoot);
        return this;
    }

    @Override
    public AppleContainerFilesystemSpec snapshotSpec(SandboxSnapshotSpec snapshotSpec) {
        super.snapshotSpec(snapshotSpec);
        return this;
    }

    /** Keeps a previously configured root unless the supplied workspace specifies its own. */
    public AppleContainerFilesystemSpec workspaceSpec(WorkspaceSpec workspaceSpec) {
        WorkspaceSpec next = workspaceSpec == null ? new WorkspaceSpec() : workspaceSpec.copy();
        if (!next.isRootExplicitlySet() && workspace.isRootExplicitlySet()) {
            next.setRoot(workspace.getRoot());
        }
        workspace = next;
        return this;
    }

    @Override
    protected SandboxClient<?> createClient() {
        return new AppleContainerSandboxClient();
    }

    @Override
    protected AppleContainerSandboxClientOptions clientOptions() {
        return new AppleContainerSandboxClientOptions()
                .image(image)
                .workspaceRoot(workspace.getRoot());
    }

    @Override
    protected SandboxSnapshotSpec snapshotSpec() {
        return new NoopSnapshotSpec();
    }

    @Override
    protected WorkspaceSpec workspaceSpec() {
        return workspace;
    }
}
