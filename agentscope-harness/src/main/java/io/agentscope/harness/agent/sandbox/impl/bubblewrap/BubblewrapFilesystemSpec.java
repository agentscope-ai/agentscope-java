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

import io.agentscope.harness.agent.filesystem.spec.SandboxFilesystemSpec;
import io.agentscope.harness.agent.sandbox.SandboxClient;
import io.agentscope.harness.agent.sandbox.SandboxClientOptions;
import io.agentscope.harness.agent.sandbox.SandboxReleasePolicy;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.snapshot.NoopSnapshotSpec;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Sandbox filesystem spec for the Linux Bubblewrap ({@code bwrap}) local sandbox backend.
 *
 * <p>Provides lightweight Linux namespace isolation ({@code --unshare-all}, private {@code /proc}
 * and {@code /dev}, read-write workspace and {@code /tmp} bind mounts, read-only system mounts)
 * without requiring a container daemon.
 */
public class BubblewrapFilesystemSpec extends SandboxFilesystemSpec {

    private SandboxClient<?> client;
    private final BubblewrapSandboxClientOptions options = new BubblewrapSandboxClientOptions();
    private SandboxSnapshotSpec snapshotSpec = new NoopSnapshotSpec();
    private WorkspaceSpec defaultWorkspaceSpec = new WorkspaceSpec();

    public BubblewrapFilesystemSpec client(SandboxClient<?> client) {
        this.client = client;
        return this;
    }

    @Override
    public BubblewrapFilesystemSpec releasePolicy(SandboxReleasePolicy policy) {
        super.releasePolicy(policy);
        return this;
    }

    public BubblewrapFilesystemSpec bwrapBinary(String bwrapBinary) {
        options.bwrapBinary(bwrapBinary);
        return this;
    }

    public BubblewrapFilesystemSpec workspaceRoot(String workspaceRoot) {
        options.workspaceRoot(workspaceRoot);
        return this;
    }

    /**
     * Configure whether host networking remains accessible inside the sandbox ({@code --share-net}).
     * Defaults to {@code false} (network unshared).
     *
     * @param allowNetwork {@code true} to share host networking, {@code false} to keep isolated
     * @return this spec
     */
    public BubblewrapFilesystemSpec allowNetwork(boolean allowNetwork) {
        options.allowNetwork(allowNetwork);
        return this;
    }

    public BubblewrapFilesystemSpec hostBaseDir(String hostBaseDir) {
        options.hostBaseDir(hostBaseDir);
        return this;
    }

    public BubblewrapFilesystemSpec hostCacheDir(String hostCacheDir) {
        options.hostCacheDir(hostCacheDir);
        return this;
    }

    public BubblewrapFilesystemSpec environment(Map<String, String> environment) {
        options.setEnvironment(
                environment != null ? new LinkedHashMap<>(environment) : new LinkedHashMap<>());
        return this;
    }

    public BubblewrapFilesystemSpec additionalArgs(String... additionalArgs) {
        options.additionalArgs(additionalArgs);
        return this;
    }

    public BubblewrapFilesystemSpec additionalArgs(List<String> additionalArgs) {
        if (additionalArgs != null) {
            options.additionalArgs(additionalArgs.toArray(String[]::new));
        }
        return this;
    }

    public BubblewrapFilesystemSpec snapshotSpec(SandboxSnapshotSpec snapshotSpec) {
        this.snapshotSpec = snapshotSpec != null ? snapshotSpec : new NoopSnapshotSpec();
        return this;
    }

    public BubblewrapFilesystemSpec workspaceSpec(WorkspaceSpec workspaceSpec) {
        this.defaultWorkspaceSpec = workspaceSpec != null ? workspaceSpec : new WorkspaceSpec();
        return this;
    }

    @Override
    protected SandboxClient<?> createClient() {
        return client != null ? client : options.createClient();
    }

    @Override
    protected SandboxClientOptions clientOptions() {
        return options;
    }

    @Override
    protected SandboxSnapshotSpec snapshotSpec() {
        return snapshotSpec;
    }

    @Override
    protected WorkspaceSpec workspaceSpec() {
        return defaultWorkspaceSpec;
    }
}
