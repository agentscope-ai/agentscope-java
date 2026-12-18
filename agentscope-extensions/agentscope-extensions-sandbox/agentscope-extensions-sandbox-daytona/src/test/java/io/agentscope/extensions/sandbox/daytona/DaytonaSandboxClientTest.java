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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.agentscope.harness.agent.sandbox.SandboxErrorCode;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class DaytonaSandboxClientTest {

    private final DaytonaSandboxClient client = new DaytonaSandboxClient();
    private final DaytonaHttp http = mock(DaytonaHttp.class);

    @Test
    void deletesOwnedSandbox() throws Exception {
        client.delete(sandbox(true));

        verify(http).deleteSandbox("sandbox-1");
    }

    @Test
    void leavesExternallyManagedSandboxAlone() {
        client.delete(sandbox(false));

        verifyNoInteractions(http);
    }

    @Test
    void reportsDeletionFailure() throws Exception {
        IOException failure = new IOException("Connection failed");
        doThrow(failure).when(http).deleteSandbox("sandbox-1");

        SandboxException.SandboxRuntimeException error =
                assertThrows(
                        SandboxException.SandboxRuntimeException.class,
                        () -> client.delete(sandbox(true)));

        assertEquals(SandboxErrorCode.WORKSPACE_STOP_ERROR, error.getErrorCode());
        assertSame(failure, error.getCause());
    }

    private DaytonaSandbox sandbox(boolean owned) {
        DaytonaSandboxState state = new DaytonaSandboxState();
        state.setSandboxId("sandbox-1");
        state.setSandboxOwned(owned);
        state.setWorkspaceSpec(new WorkspaceSpec());
        return new DaytonaSandbox(state, http);
    }
}
