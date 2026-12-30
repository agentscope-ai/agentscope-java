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
package io.agentscope.harness.agent.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerFilesystemSpec;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerSandbox;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerSandboxClient;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerSandboxClientOptions;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerSandboxState;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfSystemProperty(named = "docker.it", matches = "true")
class DockerPrewarmIntegrationTest {
    @Test
    void runsOnThePrewarmedContainerAndRemovesItsReplacement(@TempDir Path dir) throws Exception {
        var ready = new LinkedBlockingQueue<DockerSandboxState>();
        var client =
                new DockerSandboxClient() {
                    @Override
                    public Sandbox create(
                            WorkspaceSpec spec,
                            SandboxSnapshotSpec snapshot,
                            DockerSandboxClientOptions options) {
                        var state =
                                (DockerSandboxState)
                                        super.create(spec, snapshot, options).getState();
                        return new DockerSandbox(state) {
                            @Override
                            public void prewarm() throws Exception {
                                super.prewarm();
                                ready.add(state);
                            }
                        };
                    }
                };
        Files.writeString(dir.resolve("AGENTS.md"), "hello");
        var context =
                new DockerFilesystemSpec()
                        .image("debian:bookworm-slim")
                        .client(client)
                        .toSandboxContext(dir);
        var manager =
                new SandboxManager(
                        client,
                        new SessionSandboxStateStore(new InMemoryAgentStateStore(), "agent"),
                        "agent");
        Duration wait = Duration.ofSeconds(30);
        DockerSandboxState replacement;
        try {
            manager.startPrewarming(new SandboxPrewarmConfig(1, 1, wait), context);
            var first = ready.poll(30, TimeUnit.SECONDS);
            assertNotNull(first);
            assertTrue(first.getWorkspaceSpec().getEntries().isEmpty());
            String id = first.getContainerId();
            assertNotNull(id);
            var result = manager.acquireAsync(context, RuntimeContext.empty()).block(wait);
            Sandbox sandbox = result.getSandbox();
            try {
                sandbox.start();
                assertEquals(id, ((DockerSandboxState) sandbox.getState()).getContainerId());
                assertEquals(
                        "hello",
                        sandbox.exec(RuntimeContext.empty(), "cat /workspace/AGENTS.md", 10)
                                .stdout()
                                .trim());
                replacement = ready.poll(30, TimeUnit.SECONDS);
                assertNotNull(replacement);
                assertNotEquals(id, replacement.getContainerId());
            } finally {
                manager.release(result);
            }
        } finally {
            manager.close();
        }
        assertNull(replacement.getContainerId());
    }
}
