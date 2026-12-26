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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.sandbox.ExecResult;
import io.agentscope.harness.agent.sandbox.SandboxErrorCode;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxReleasePolicy;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DockerSandboxRetentionTest {

    @Test
    void supportsRetentionAndPassesPolicyThroughSpec() {
        DockerFilesystemSpec spec =
                new DockerFilesystemSpec().releasePolicy(SandboxReleasePolicy.RETAIN);

        assertEquals(SandboxReleasePolicy.RETAIN, spec.toSandboxContext().getReleasePolicy());
        assertTrue(spec.toSandboxContext().getClient().supportsRetention());
        assertTrue(new DockerSandboxClient().supportsRetention());
    }

    @Test
    void resumeReusesContainerAndExplicitDeleteClearsState() throws Exception {
        DockerSandboxState state = state("session-1");
        FakeDockerSandbox first = new FakeDockerSandbox(state);
        first.start();
        String containerId = state.getContainerId();
        first.stop();

        DockerSandboxClient client = new DockerSandboxClient();
        DockerSandboxState restored =
                (DockerSandboxState) client.deserializeState(client.serializeState(state));
        FakeDockerSandbox resumed = new FakeDockerSandbox(restored, first.docker);
        resumed.start();

        assertEquals(containerId, restored.getContainerId());
        assertEquals(1, resumed.docker.runCount);
        assertTrue(restored.isWorkspaceRootReady());

        client.delete(resumed);

        assertNull(restored.getContainerId());
        assertFalse(restored.isWorkspaceRootReady());
        assertNull(restored.getWorkspaceProjectionHash());
        assertTrue(resumed.docker.containers.isEmpty());
        assertFalse(resumed.isRunning());
    }

    @Test
    void prewarmDefersWorkspaceAndPreservesAllocationForFailedFirstStart() throws Exception {
        DockerSandboxState state = state("blank");
        FakeDockerSandbox sandbox = new FakeDockerSandbox(state);
        sandbox.setupFailure = new IllegalStateException("setup failed");
        sandbox.prewarm();
        assertTrue(sandbox.isFresh());
        assertFalse(sandbox.isRunning());
        assertFalse(state.isWorkspaceRootReady());
        assertThrows(Exception.class, sandbox::start);
        sandbox.cleanupAfterStartFailure();
        assertEquals(1, sandbox.docker.runCount);
        assertEquals(1, sandbox.docker.removeCount);
        assertTrue(sandbox.docker.containers.isEmpty());
    }

    @Test
    void failedStartDeletesOnlyNewContainer() throws Exception {
        DockerSandboxState state = state("session-2");
        FakeDockerSandbox sandbox = new FakeDockerSandbox(state);
        sandbox.setupFailure = new IllegalStateException("setup failed");

        assertThrows(Exception.class, sandbox::start);
        assertEquals(1, sandbox.docker.containers.size());

        sandbox.cleanupAfterStartFailure();

        assertTrue(sandbox.docker.containers.isEmpty());
        assertNull(state.getContainerId());
        assertFalse(state.isWorkspaceRootReady());
    }

    @Test
    void failedResumePreservesRetainedContainerAndMetadata() throws Exception {
        DockerSandboxState state = state("session-3");
        FakeDockerSandbox first = new FakeDockerSandbox(state);
        first.start();
        first.stop();
        state.setWorkspaceProjectionHash("projection-hash");

        FakeDockerSandbox resumed = new FakeDockerSandbox(state, first.docker);
        resumed.execFailure = new IllegalStateException("transport failed");

        assertThrows(Exception.class, resumed::start);
        resumed.cleanupAfterStartFailure();

        assertEquals(1, resumed.docker.containers.size());
        assertEquals("container-1", state.getContainerId());
        assertTrue(state.isWorkspaceRootReady());
        assertEquals("projection-hash", state.getWorkspaceProjectionHash());
        assertEquals(0, resumed.docker.removeCount);
    }

    @Test
    void inspectionFailureDoesNotRecreateOrDeleteContainer() throws Exception {
        DockerSandboxState state = state("session-4");
        state.setContainerId("container-1");
        state.setContainerName("agentscope-sandbox-session-4");
        state.setWorkspaceRootReady(true);
        state.setWorkspaceProjectionHash("projection-hash");
        FakeDockerSandbox sandbox = new FakeDockerSandbox(state);
        sandbox.docker.addContainer("container-1", state.getContainerName(), true);
        sandbox.docker.listFailure = true;

        assertThrows(Exception.class, sandbox::start);
        sandbox.cleanupAfterStartFailure();

        assertEquals(0, sandbox.docker.runCount);
        assertEquals(0, sandbox.docker.removeCount);
        assertEquals(1, sandbox.docker.containers.size());
        assertTrue(state.isWorkspaceRootReady());
        assertEquals("projection-hash", state.getWorkspaceProjectionHash());
    }

    @Test
    void lostCreateResponseLeavesAmbiguousContainerWithoutNameReattach() throws Exception {
        DockerSandboxState state = state("session-5");
        state.setWorkspaceRootReady(true);
        state.setWorkspaceProjectionHash("projection-hash");
        FakeDockerSandbox failed = new FakeDockerSandbox(state);
        failed.docker.blankRunId = true;

        assertThrows(Exception.class, failed::start);
        failed.cleanupAfterStartFailure();

        assertEquals(1, failed.docker.containers.size());
        assertEquals(0, failed.docker.removeCount);
        assertNull(state.getContainerId());
        assertTrue(state.isWorkspaceRootReady());
        assertEquals("projection-hash", state.getWorkspaceProjectionHash());

        FakeDockerSandbox retry = new FakeDockerSandbox(state, failed.docker);
        assertThrows(Exception.class, retry::start);
        retry.cleanupAfterStartFailure();

        assertNull(state.getContainerId());
        assertEquals(2, retry.docker.runCount);
        assertEquals(0, retry.docker.removeCount);
        assertEquals(1, retry.docker.containers.size());
        assertTrue(state.isWorkspaceRootReady());
        assertEquals("projection-hash", state.getWorkspaceProjectionHash());
    }

    @Test
    void missingRecordedIdDoesNotAttachContainerWithSameName() throws Exception {
        DockerSandboxState state = state("session-8");
        state.setContainerId("missing-container");
        state.setWorkspaceRootReady(true);
        state.setWorkspaceProjectionHash("projection-hash");
        FakeDockerSandbox sandbox = new FakeDockerSandbox(state);
        sandbox.docker.addContainer("another-container", "agentscope-sandbox-session-8", true);

        assertThrows(Exception.class, sandbox::start);
        sandbox.cleanupAfterStartFailure();

        assertEquals("missing-container", state.getContainerId());
        assertEquals(1, sandbox.docker.runCount);
        assertEquals(0, sandbox.docker.removeCount);
        assertTrue(sandbox.docker.containers.containsKey("another-container"));
        assertTrue(state.isWorkspaceRootReady());
        assertEquals("projection-hash", state.getWorkspaceProjectionHash());
    }

    @Test
    void failedDeleteRetainsIdentityForRetry() throws Exception {
        DockerSandboxState state = state("session-6");
        FakeDockerSandbox sandbox = new FakeDockerSandbox(state);
        sandbox.start();
        sandbox.docker.removeFailure = true;

        assertThrows(Exception.class, sandbox::shutdown);
        assertEquals("container-1", state.getContainerId());
        assertEquals(1, sandbox.docker.containers.size());

        sandbox.docker.removeFailure = false;
        sandbox.shutdown();

        assertNull(state.getContainerId());
        assertTrue(sandbox.docker.containers.isEmpty());
    }

    @Test
    void failedDeleteInspectionUsesStopErrorAndRetainsIdentity() throws Exception {
        DockerSandboxState state = state("session-9");
        FakeDockerSandbox sandbox = new FakeDockerSandbox(state);
        sandbox.start();
        sandbox.docker.listFailure = true;

        SandboxException.SandboxRuntimeException error =
                assertThrows(SandboxException.SandboxRuntimeException.class, sandbox::shutdown);

        assertEquals(SandboxErrorCode.WORKSPACE_STOP_ERROR, error.getErrorCode());
        assertEquals("container-1", state.getContainerId());
        assertEquals(1, sandbox.docker.containers.size());
        assertEquals(0, sandbox.docker.removeCount);
    }

    @Test
    void userManagedContainerIsNeverDeleted() throws Exception {
        DockerSandboxState state = state("session-7");
        state.setContainerOwned(false);
        state.setContainerId("container-1");
        FakeDockerSandbox sandbox = new FakeDockerSandbox(state);
        sandbox.docker.addContainer("container-1", state.getContainerName(), true);

        sandbox.shutdown();
        sandbox.cleanupAfterStartFailure();

        assertEquals("container-1", state.getContainerId());
        assertEquals(0, sandbox.docker.removeCount);
        assertEquals(1, sandbox.docker.containers.size());
    }

    private static DockerSandboxState state(String sessionId) {
        DockerSandboxState state = new DockerSandboxState();
        state.setSessionId(sessionId);
        WorkspaceSpec workspace = new WorkspaceSpec();
        workspace.setRoot("/workspace");
        state.setWorkspaceSpec(workspace);
        state.setWorkspaceRoot("/workspace");
        state.setImage("ubuntu:22.04");
        state.setContainerOwned(true);
        state.setWorkspaceRootReady(false);
        return state;
    }

    private static final class FakeDockerSandbox extends DockerSandbox {
        private final FakeDocker docker;
        private Exception setupFailure;
        private Exception execFailure;

        private FakeDockerSandbox(DockerSandboxState state) {
            this(state, new FakeDocker());
        }

        private FakeDockerSandbox(DockerSandboxState state, FakeDocker docker) {
            super(state);
            this.docker = docker;
        }

        @Override
        DockerCliResult runDockerCli(int timeoutSeconds, List<String> command) {
            return docker.execute(command);
        }

        @Override
        protected void doSetupWorkspace() throws Exception {
            if (setupFailure != null) {
                throw setupFailure;
            }
        }

        @Override
        protected ExecResult doExec(
                RuntimeContext runtimeContext, String command, int timeoutSeconds)
                throws Exception {
            if (execFailure != null) {
                throw execFailure;
            }
            return new ExecResult(0, "", "", false);
        }
    }

    private static final class FakeDocker {
        private final Map<String, FakeContainer> containers = new LinkedHashMap<>();
        private int runCount;
        private int removeCount;
        private boolean listFailure;
        private boolean removeFailure;
        private boolean blankRunId;

        private DockerSandbox.DockerCliResult execute(List<String> command) {
            String operation = command.get(1);
            return switch (operation) {
                case "ps" -> list(command);
                case "inspect" -> inspect(command.get(command.size() - 1));
                case "run" -> run(command);
                case "start" -> setRunning(command.get(command.size() - 1), true);
                case "stop" -> setRunning(command.get(command.size() - 1), false);
                case "rm" -> remove(command.get(command.size() - 1));
                case "exec" -> new DockerSandbox.DockerCliResult(0, "", "");
                default ->
                        throw new IllegalArgumentException("Unexpected Docker command: " + command);
            };
        }

        private DockerSandbox.DockerCliResult list(List<String> command) {
            if (listFailure) {
                return new DockerSandbox.DockerCliResult(1, "", "daemon unavailable");
            }
            String filter = command.get(command.indexOf("--filter") + 1);
            if (!filter.startsWith("id=")) {
                throw new AssertionError("Docker name lookup is forbidden");
            }
            for (FakeContainer container : containers.values()) {
                if (filter.equals("id=" + container.id)) {
                    return new DockerSandbox.DockerCliResult(0, container.id + "\n", "");
                }
            }
            return new DockerSandbox.DockerCliResult(0, "", "");
        }

        private DockerSandbox.DockerCliResult inspect(String id) {
            FakeContainer container = containers.get(id);
            if (container == null) {
                return new DockerSandbox.DockerCliResult(1, "", "not found");
            }
            return new DockerSandbox.DockerCliResult(0, Boolean.toString(container.running), "");
        }

        private DockerSandbox.DockerCliResult run(List<String> command) {
            runCount++;
            String name = command.get(command.indexOf("--name") + 1);
            for (FakeContainer container : containers.values()) {
                if (container.name.equals(name)) {
                    return new DockerSandbox.DockerCliResult(125, "", "name conflict");
                }
            }
            String id = "container-" + runCount;
            addContainer(id, name, true);
            return new DockerSandbox.DockerCliResult(0, blankRunId ? "" : id + "\n", "");
        }

        private DockerSandbox.DockerCliResult setRunning(String id, boolean running) {
            FakeContainer container = containers.get(id);
            if (container == null) {
                return new DockerSandbox.DockerCliResult(1, "", "not found");
            }
            container.running = running;
            return new DockerSandbox.DockerCliResult(0, "", "");
        }

        private DockerSandbox.DockerCliResult remove(String id) {
            removeCount++;
            if (removeFailure) {
                return new DockerSandbox.DockerCliResult(1, "", "delete failed");
            }
            containers.remove(id);
            return new DockerSandbox.DockerCliResult(0, "", "");
        }

        private void addContainer(String id, String name, boolean running) {
            containers.put(id, new FakeContainer(id, name, running));
        }
    }

    private static final class FakeContainer {
        private final String id;
        private final String name;
        private boolean running;

        private FakeContainer(String id, String name, boolean running) {
            this.id = id;
            this.name = name;
            this.running = running;
        }
    }
}
