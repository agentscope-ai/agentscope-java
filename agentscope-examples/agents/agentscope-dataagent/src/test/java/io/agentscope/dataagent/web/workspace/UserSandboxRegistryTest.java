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
package io.agentscope.dataagent.web.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerSandbox;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerSandboxClient;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerSandboxClientOptions;
import io.agentscope.harness.agent.sandbox.impl.docker.DockerSandboxState;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class UserSandboxRegistryTest {

    @TempDir Path workspace;

    private ApplicationContextRunner application() {
        return new ApplicationContextRunner()
                .withUserConfiguration(DataAgentWorkspaceConfig.class)
                .withBean(TestClient.class)
                .withPropertyValues("dataagent.workspace=" + workspace);
    }

    @Test
    void restoresAfterIdleEvictionWithANewDockerSession() {
        application()
                .withPropertyValues(
                        "dataagent.sandbox.snapshot-dir=private",
                        "dataagent.sandbox.idle-ttl-min=0")
                .run(
                        ctx -> {
                            UserSandboxRegistry registry = ctx.getBean(UserSandboxRegistry.class);
                            TestSandbox first =
                                    (TestSandbox) registry.borrow("alice", "data-agent");
                            first.archive = new byte[] {1, 2, 3};
                            await().untilAsserted(
                                            () -> {
                                                registry.evictIdle();
                                                assertThat(registry.peek("alice", "data-agent"))
                                                        .isEmpty();
                                            });
                            TestSandbox next = (TestSandbox) registry.borrow("alice", "data-agent");
                            assertThat(next.getState().getSessionId())
                                    .isNotEqualTo(first.getState().getSessionId());
                            assertThat(next.archive).isEqualTo(first.archive);
                        });
    }

    @Test
    void gracefulRestartRestoresOnlyTheSameUserAndAgent() {
        ApplicationContextRunner app =
                application().withPropertyValues("dataagent.sandbox.snapshot-dir=private");
        byte[] original = {4, 5, 6};
        app.run(
                ctx -> {
                    UserSandboxRegistry registry = ctx.getBean(UserSandboxRegistry.class);
                    ((TestSandbox) registry.borrow("../alice", "sales_east")).archive = original;
                });
        assertThat(workspace.resolve("private"))
                .isDirectoryContaining(
                        file -> file.getFileName().toString().matches("[a-f0-9]{64}[.]tar"));
        app.run(
                ctx -> {
                    UserSandboxRegistry registry = ctx.getBean(UserSandboxRegistry.class);
                    assertThat(((TestSandbox) registry.borrow("bob", "sales_east")).archive)
                            .isEmpty();
                    assertThat(((TestSandbox) registry.borrow("../alice", "east")).archive)
                            .isEmpty();
                    assertThat(((TestSandbox) registry.borrow("../alice_sales", "east")).archive)
                            .isEmpty();
                    assertThat(((TestSandbox) registry.borrow("../alice", "sales_east")).archive)
                            .isEqualTo(original);
                });
    }

    @Test
    void invalidatingAnAgentPreservesItsUsersPrivateWorkspaces() {
        application()
                .withPropertyValues("dataagent.sandbox.snapshot-dir=private")
                .run(
                        ctx -> {
                            UserSandboxRegistry registry = ctx.getBean(UserSandboxRegistry.class);
                            TestSandbox first = (TestSandbox) registry.borrow("alice", "sales");
                            first.archive = new byte[] {7};
                            registry.invalidate(null, "sales");
                            TestSandbox next = (TestSandbox) registry.borrow("alice", "sales");
                            assertThat(next).isNotSameAs(first);
                            assertThat(next.archive).isEqualTo(first.archive);
                        });
    }

    @Test
    void snapshotsAreDisabledByDefault() {
        application()
                .run(
                        ctx -> {
                            Sandbox sandbox =
                                    ctx.getBean(UserSandboxRegistry.class)
                                            .borrow("alice", "data-agent");
                            assertThat(sandbox.getState().getSnapshot().isPersistenceEnabled())
                                    .isFalse();
                        });
    }

    @Test
    void rejectsSnapshotStorageInsideSharedContent() {
        application()
                .withPropertyValues("dataagent.sandbox.snapshot-dir=shared/agents/sales/skills")
                .run(
                        ctx ->
                                assertThat(ctx.getStartupFailure())
                                        .hasRootCauseInstanceOf(IllegalArgumentException.class)
                                        .hasStackTraceContaining("outside the shared workspace"));
    }

    // Keep the real Docker session IDs, snapshot backend and start/close lifecycle.
    // Replace only the operations that would require a Docker daemon.
    private static class TestClient extends DockerSandboxClient {
        @Override
        public Sandbox create(
                WorkspaceSpec ws,
                SandboxSnapshotSpec snapshots,
                DockerSandboxClientOptions options) {
            Sandbox sandbox = super.create(ws, snapshots, options);
            return new TestSandbox((DockerSandboxState) sandbox.getState());
        }
    }

    private static class TestSandbox extends DockerSandbox {
        private byte[] archive = new byte[0];

        TestSandbox(DockerSandboxState state) {
            super(state);
        }

        @Override
        protected void doPrepareSandbox() {}

        @Override
        protected void doSetupWorkspace() {}

        @Override
        protected InputStream doPersistWorkspace() {
            return new ByteArrayInputStream(archive);
        }

        @Override
        protected void doHydrateWorkspace(InputStream input) throws IOException {
            archive = input.readAllBytes();
        }
    }
}
