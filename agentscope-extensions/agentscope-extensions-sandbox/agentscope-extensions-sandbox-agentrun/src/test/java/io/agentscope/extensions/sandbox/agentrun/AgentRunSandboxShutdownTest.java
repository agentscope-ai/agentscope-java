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
package io.agentscope.extensions.sandbox.agentrun;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshot;
import org.junit.jupiter.api.Test;

class AgentRunSandboxShutdownTest {

    private static AgentRunSandboxState state(String id, boolean owned) {
        AgentRunSandboxState state = new AgentRunSandboxState();
        state.setSandboxId(id);
        state.setSandboxOwned(owned);
        state.setWorkspaceRoot(AgentRunSandboxState.DEFAULT_WORKSPACE_ROOT);
        WorkspaceSpec ws = new WorkspaceSpec();
        ws.setRoot(AgentRunSandboxState.DEFAULT_WORKSPACE_ROOT);
        state.setWorkspaceSpec(ws);
        return state;
    }

    private static AgentRunSandboxClientOptions options() {
        AgentRunSandboxClientOptions opt = new AgentRunSandboxClientOptions();
        opt.setApiKey("test-key");
        opt.setTemplateName("agentscope-default");
        return opt;
    }

    @Test
    void shutdown_whenNotOwned_keepsMcpOpenAndSkipsDelete() throws Exception {
        AgentRunMcpChannel mcp = mock(AgentRunMcpChannel.class);
        AgentRunDataPlaneHttp http = mock(AgentRunDataPlaneHttp.class);

        AgentRunSandbox sandbox =
                new AgentRunSandbox(state("sbx-shared", false), options(), http, mcp);
        sandbox.shutdown();

        verify(mcp, never()).close();
        verify(http, never()).deleteSandbox("sbx-shared");
    }

    @Test
    void shutdown_whenOwned_closesMcpAndDeletesSandbox() throws Exception {
        AgentRunMcpChannel mcp = mock(AgentRunMcpChannel.class);
        AgentRunDataPlaneHttp http = mock(AgentRunDataPlaneHttp.class);

        AgentRunSandbox sandbox =
                new AgentRunSandbox(state("sbx-owned", true), options(), http, mcp);
        sandbox.shutdown();

        verify(mcp, times(1)).close();
        verify(http, times(1)).deleteSandbox("sbx-owned");
    }

    @Test
    void closeAfterFailedStartSkipsNasSyncAndSnapshotPersistence() throws Exception {
        AgentRunMcpChannel mcp = mock(AgentRunMcpChannel.class);
        AgentRunDataPlaneHttp http = mock(AgentRunDataPlaneHttp.class);
        RuntimeException connectFailure = new RuntimeException("mcp connect failed");
        doThrow(connectFailure).when(mcp).connect();

        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);
        when(snapshot.isPersistenceEnabled()).thenReturn(true);

        AgentRunSandboxState state = state("sbx-nas", true);
        state.setWorkspaceOnNas(true);
        state.setSnapshot(snapshot);

        AgentRunSandbox sandbox = new AgentRunSandbox(state, options(), http, mcp);

        RuntimeException thrown = assertThrows(RuntimeException.class, sandbox::start);
        assertSame(connectFailure, thrown);

        sandbox.close();

        verify(mcp, never()).exec(any(), any(), anyInt());
        verify(snapshot, never()).persist(any());
        verify(mcp, times(1)).close();
        verify(http, times(1)).deleteSandbox("sbx-nas");
    }
}
