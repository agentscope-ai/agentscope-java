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
package io.agentscope.extensions.sandbox.daytona;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshot;
import org.junit.jupiter.api.Test;

class DaytonaSandboxStartTest {

    @Test
    void failedBackendStartDeletesOwnedSandboxWithoutArchiving() throws Exception {
        DaytonaHttp http = mock(DaytonaHttp.class);
        when(http.createSandbox()).thenReturn("new-sandbox");
        RuntimeException failure = new RuntimeException("backend unavailable");
        doThrow(failure).when(http).startSandbox("new-sandbox");
        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);
        when(snapshot.isPersistenceEnabled()).thenReturn(true);
        DaytonaSandboxState state = new DaytonaSandboxState();
        state.setWorkspaceSpec(new WorkspaceSpec());
        state.setSandboxOwned(true);
        state.setSnapshot(snapshot);
        DaytonaSandbox sandbox = new DaytonaSandbox(state, http);

        assertSame(failure, assertThrows(RuntimeException.class, sandbox::start));
        sandbox.close();

        verify(http, never()).execute(any(), any(), any(), anyInt());
        verify(snapshot, never()).persist(any());
        verify(http).deleteSandbox("new-sandbox");
    }
}
