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
package io.agentscope.harness.agent.sandbox.impl.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DockerSandboxOutputTest {

    @ParameterizedTest
    @ValueSource(ints = {524288, 524289})
    void failedCommandPreservesExitAndActualTruncation(int bytes) throws Exception {
        var process = mock(Process.class);
        when(process.getInputStream()).thenReturn(new ByteArrayInputStream(new byte[bytes]));
        when(process.getErrorStream())
                .thenReturn(
                        new ByteArrayInputStream("read failed".getBytes(StandardCharsets.UTF_8)));
        when(process.getOutputStream()).thenReturn(OutputStream.nullOutputStream());
        when(process.waitFor(10, TimeUnit.SECONDS)).thenReturn(true);
        when(process.exitValue()).thenReturn(7);
        var state = new DockerSandboxState();
        state.setWorkspaceSpec(new WorkspaceSpec());
        state.setContainerId("container");
        state.setWorkspaceRoot("/workspace");
        var filesystem = new SandboxBackedFilesystem();
        filesystem.setSandbox(new DockerSandbox(state));
        try (var ignored =
                mockConstruction(
                        ProcessBuilder.class,
                        (builder, context) -> when(builder.start()).thenReturn(process))) {
            var result = filesystem.execute(RuntimeContext.empty(), "exit 7", 10);
            assertEquals(7, result.exitCode());
            assertEquals(bytes > 524288, result.truncated());
            assertEquals("\0".repeat(524288) + "\nread failed", result.output());
        }
    }

    @Test
    void cappedOutputDrainsTheRemainingBufferedStream() throws Exception {
        byte[] output = "x".repeat(128 * 1024).getBytes(StandardCharsets.UTF_8);
        try (InputStream stream = new BufferedInputStream(new ByteArrayInputStream(output), 8192)) {
            Method read =
                    DockerSandbox.class.getDeclaredMethod(
                            "readStream", InputStream.class, int.class);
            read.setAccessible(true);

            assertEquals("x".repeat(16), read.invoke(null, stream, 16));
            assertEquals(-1, stream.read(), "remaining output must not block a command writer");
        }
    }
}
