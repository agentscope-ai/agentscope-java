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
package io.agentscope.harness.agent.gateway;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import java.util.Optional;

/**
 * Rebuilds a subagent {@link Agent} instance from its type id. Used by {@link HarnessGateway} to
 * recover an exposed subagent on a node that does not hold the live instance (after a restart or
 * when a request is routed to a different replica).
 *
 * <p>Typically backed by
 * {@code DefaultAgentManager::createAgentIfPresent}. The rebuilt agent is invoked with the
 * {@code sessionId} carried by the {@link SubagentRecord}, so a distributed
 * {@link io.agentscope.core.state.AgentStateStore} restores the prior conversation history.
 */
@FunctionalInterface
public interface SubagentMaterializer {

    /** Trusted parent workspace identity for rebuilding a remote-only child. */
    record WorkspaceOwner(String agentId, String userId, String sessionId) {}

    static Optional<Agent> fromHarness(
            HarnessAgent parent, String agentId, RuntimeContext parentRc) {
        WorkspaceOwner owner = parentRc != null ? parentRc.get(WorkspaceOwner.class) : null;
        if (owner != null && !parent.getNamespaceAgentId().equals(owner.agentId())) {
            return Optional.empty();
        }
        if (owner == null && !acceptsLegacyContext(parent, parentRc)) {
            return Optional.empty();
        }
        var manager = parent.getSubagentAgentManager(parentRc);
        return manager == null ? Optional.empty() : manager.createAgentIfPresent(agentId, parentRc);
    }

    private static boolean acceptsLegacyContext(HarnessAgent parent, RuntimeContext context) {
        var workspace = parent.getWorkspaceManager();
        if (workspace != null
                && workspace.getWorkspace() == null
                && workspace.getFilesystem() instanceof CompositeFilesystem composite
                && composite.getDefaultBackend() instanceof RemoteFilesystem remote) {
            // Check admission without loading declarations or catching failures from a factory.
            try {
                remote.storageNamespace(context);
            } catch (IllegalArgumentException invalidIdentity) {
                return false;
            }
        }
        return true;
    }

    /**
     * Materializes an agent of the given type.
     *
     * @param agentId the subagent type identifier
     * @param parentRc the recorded parent workspace context when present, otherwise the child
     *     session context
     * @return the rebuilt agent, or {@link Optional#empty()} if the type is unknown / not spawnable
     */
    Optional<Agent> materialize(String agentId, RuntimeContext parentRc);
}
