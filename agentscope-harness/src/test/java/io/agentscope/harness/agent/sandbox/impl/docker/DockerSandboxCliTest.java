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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class DockerSandboxCliTest {
    @Test
    void interruptedInspectDestroysCliWithoutDeletingRetainedContainer() throws Exception {
        DockerSandboxState state = new DockerSandboxState();
        state.setSessionId("session");
        state.setContainerId("retained");
        state.setWorkspaceSpec(new WorkspaceSpec());
        state.setWorkspaceRootReady(true);
        state.setWorkspaceProjectionHash("projection");
        DockerSandbox sandbox = new DockerSandbox(state);
        InterruptedException interrupted = new InterruptedException("cancelled");
        CountDownLatch readers = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean daemonReaders = new AtomicBoolean(true);
        AtomicBoolean alive = new AtomicBoolean(true);
        Process inspect = mock(Process.class);
        when(inspect.getInputStream()).thenReturn(blockedStream(readers, release, daemonReaders));
        when(inspect.getErrorStream()).thenReturn(blockedStream(readers, release, daemonReaders));
        when(inspect.isAlive()).thenAnswer(invocation -> alive.get());
        when(inspect.waitFor(anyLong(), any(TimeUnit.class)))
                .thenAnswer(
                        invocation -> {
                            assertTrue(readers.await(5, TimeUnit.SECONDS));
                            throw interrupted;
                        });
        doAnswer(
                        invocation -> {
                            alive.set(false);
                            release.countDown();
                            return inspect;
                        })
                .when(inspect)
                .destroyForcibly();
        Process list = mock(Process.class);
        when(list.getInputStream())
                .thenReturn(
                        new ByteArrayInputStream("retained\n".getBytes(StandardCharsets.UTF_8)));
        when(list.getErrorStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(list.waitFor(anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(list.exitValue()).thenReturn(0);
        List<String> commands = new ArrayList<>();

        try (var cli =
                mockConstruction(
                        ProcessBuilder.class,
                        (builder, context) -> {
                            List<?> command = (List<?>) context.arguments().get(0);
                            String operation = command.get(1).toString();
                            commands.add(operation);
                            when(builder.start())
                                    .thenReturn(operation.equals("ps") ? list : inspect);
                        })) {
            assertSame(interrupted, assertThrows(InterruptedException.class, sandbox::start));

            verify(inspect).destroyForcibly();
            assertTrue(daemonReaders.get());
            assertEquals(List.of("ps", "inspect"), commands);
            assertEquals("retained", state.getContainerId());
            assertTrue(state.isWorkspaceRootReady());
            assertEquals("projection", state.getWorkspaceProjectionHash());
        } finally {
            release.countDown();
        }
    }

    private static InputStream blockedStream(
            CountDownLatch readers, CountDownLatch release, AtomicBoolean daemonReaders) {
        return new InputStream() {
            @Override
            public int read() throws IOException {
                if (!Thread.currentThread().isDaemon()) {
                    daemonReaders.set(false);
                }
                readers.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
                return -1;
            }
        };
    }
}
