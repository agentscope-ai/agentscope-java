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
package io.agentscope.harness.agent.filesystem.spec;

import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.sandbox.SandboxClient;
import io.agentscope.harness.agent.sandbox.SandboxClientOptions;
import io.agentscope.harness.agent.sandbox.SandboxContext;
import io.agentscope.harness.agent.sandbox.SandboxExecutionGuard;
import io.agentscope.harness.agent.sandbox.SandboxPrewarmConfig;
import io.agentscope.harness.agent.sandbox.SandboxReleasePolicy;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.layout.WorkspaceEntry;
import io.agentscope.harness.agent.sandbox.layout.WorkspaceProjectionEntry;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Declarative sandbox filesystem configuration.
 *
 * <p>Unlike {@code AbstractFilesystem}, this type is not a runtime filesystem implementation.
 * It only describes how to create a sandbox-backed filesystem at build time.
 */
public abstract class SandboxFilesystemSpec {

    /**
     * Entry key under which the workspace projection entry is registered on the {@link
     * WorkspaceSpec}. Shared with consumers that adjust the projection per call (e.g. {@code
     * SandboxLifecycleMiddleware}'s {@code .skills-cache} narrowing) so the key cannot drift.
     */
    public static final String WORKSPACE_PROJECTION_ENTRY_KEY = "__workspace_projection__";

    private static final List<String> DEFAULT_WORKSPACE_PROJECTION_ROOTS =
            List.of("AGENTS.md", "skills", "subagents", "knowledge", ".skills-cache");

    private IsolationScope isolationScope;
    private SandboxPrewarmConfig prewarmConfig = SandboxPrewarmConfig.builder().build();

    private SandboxReleasePolicy releasePolicy = SandboxReleasePolicy.DELETE;
    private SandboxSnapshotSpec snapshotSpecOverride;
    private SandboxExecutionGuard executionGuard;
    private boolean workspaceProjectionEnabled = true;
    private List<String> workspaceProjectionRoots = DEFAULT_WORKSPACE_PROJECTION_ROOTS;

    /**
     * Keep blank, single-use sandboxes ready for new sessions. Disabled by default.
     *
     * @param config limits for the pool owned by this agent
     * @return this specification
     */
    public SandboxFilesystemSpec prewarm(SandboxPrewarmConfig config) {
        prewarmConfig = Objects.requireNonNull(config);
        return this;
    }

    /** @return the configured pool limits, disabled by default */
    public SandboxPrewarmConfig getPrewarmConfig() {
        return prewarmConfig;
    }

    protected abstract SandboxClient<?> createClient();

    protected abstract SandboxClientOptions clientOptions();

    protected abstract SandboxSnapshotSpec snapshotSpec();

    protected abstract WorkspaceSpec workspaceSpec();

    /**
     * Sets the per-call release policy. RETAIN requires a retention-capable backend and a stable
     * isolation key. Callers must serialize writes to that key, using an execution guard where
     * appropriate. Explicit sandbox close/delete still destroys resources regardless of this
     * setting.
     */
    public SandboxFilesystemSpec releasePolicy(SandboxReleasePolicy policy) {
        this.releasePolicy = Objects.requireNonNull(policy, "releasePolicy must not be null");
        return this;
    }

    /** Returns the release policy for SDK-managed sandboxes. */
    public SandboxReleasePolicy getReleasePolicy() {
        return releasePolicy;
    }

    public SandboxFilesystemSpec isolationScope(IsolationScope scope) {
        this.isolationScope = scope;
        return this;
    }

    public IsolationScope getIsolationScope() {
        return isolationScope;
    }

    public SandboxFilesystemSpec snapshotSpec(SandboxSnapshotSpec snapshotSpec) {
        this.snapshotSpecOverride = snapshotSpec;
        return this;
    }

    public SandboxSnapshotSpec getSnapshotSpecOverride() {
        return snapshotSpecOverride;
    }

    /**
     * Sets a {@link SandboxExecutionGuard} that serialises concurrent executions on the same
     * isolation slot.
     *
     * <p>This is relevant whenever callers can share an isolation slot, including concurrent
     * calls for the same {@link io.agentscope.harness.agent.IsolationScope#SESSION} key. It is
     * required for {@link SandboxReleasePolicy#RETAIN}, which reuses one live sandbox. {@link
     * io.agentscope.harness.agent.IsolationScope#AGENT} and {@link
     * io.agentscope.harness.agent.IsolationScope#GLOBAL} scopes need it for shared persistent
     * state even without retention. When {@code null} (default), no guard is applied and the
     * existing no-lock behaviour is preserved.
     *
     * @param executionGuard the guard to apply, or {@code null} for no guard
     * @return this spec
     */
    public SandboxFilesystemSpec executionGuard(SandboxExecutionGuard executionGuard) {
        this.executionGuard = executionGuard;
        return this;
    }

    public SandboxExecutionGuard getExecutionGuard() {
        return executionGuard;
    }

    public SandboxFilesystemSpec workspaceProjectionEnabled(boolean enabled) {
        this.workspaceProjectionEnabled = enabled;
        return this;
    }

    public SandboxFilesystemSpec workspaceProjectionRoots(List<String> includeRoots) {
        this.workspaceProjectionRoots =
                includeRoots != null
                        ? List.copyOf(includeRoots)
                        : DEFAULT_WORKSPACE_PROJECTION_ROOTS;
        return this;
    }

    public final SandboxContext toSandboxContext(Path hostWorkspaceRoot) {
        SandboxClient<?> client =
                Objects.requireNonNull(createClient(), "sandbox client is required");
        WorkspaceSpec withProjection = buildWorkspaceSpecWithProjection(hostWorkspaceRoot);
        return SandboxContext.builder()
                .client(client)
                .clientOptions(clientOptions())
                .snapshotSpec(snapshotSpecOverride != null ? snapshotSpecOverride : snapshotSpec())
                .workspaceSpec(withProjection)
                .isolationScope(isolationScope)
                .releasePolicy(releasePolicy)
                .build();
    }

    public final SandboxContext toSandboxContext() {
        return toSandboxContext(null);
    }

    private WorkspaceSpec buildWorkspaceSpecWithProjection(Path hostWorkspaceRoot) {
        WorkspaceSpec base = workspaceSpec();
        WorkspaceSpec effective = base != null ? base.copy() : new WorkspaceSpec();
        if (!workspaceProjectionEnabled || hostWorkspaceRoot == null) {
            return effective;
        }
        WorkspaceProjectionEntry projection = new WorkspaceProjectionEntry();
        projection.setSourceRoot(hostWorkspaceRoot.toAbsolutePath().normalize().toString());
        projection.setIncludeRoots(workspaceProjectionRoots);

        Map<String, WorkspaceEntry> entries = new LinkedHashMap<>(effective.getEntries());
        entries.put(WORKSPACE_PROJECTION_ENTRY_KEY, projection);
        effective.setEntries(entries);
        return effective;
    }
}
