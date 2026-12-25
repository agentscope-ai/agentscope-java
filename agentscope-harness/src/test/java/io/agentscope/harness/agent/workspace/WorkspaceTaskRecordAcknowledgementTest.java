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
package io.agentscope.harness.agent.workspace;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceTaskRecordAcknowledgementTest {

    private static final String TASK_PATH = "agents/agent-a/tasks/s-1.json";

    @TempDir Path workspace;

    @Test
    void rejectedUploadLeavesTaskRunningAndAllowsRetry() throws Exception {
        RuntimeContext alice = RuntimeContext.builder().userId("alice").sessionId("s-1").build();
        NamespaceFactory namespace = context -> List.of(context.getUserId());
        var backend =
                new LocalFilesystem(workspace, false, 10, namespace) {
                    int uploads;

                    @Override
                    public List<FileUploadResponse> uploadFiles(
                            RuntimeContext context, List<Map.Entry<String, byte[]>> files) {
                        assertEquals(TASK_PATH, files.get(0).getKey());
                        if (++uploads == 2) {
                            return List.of(FileUploadResponse.fail(TASK_PATH, "rejected"));
                        }
                        return super.uploadFiles(context, files);
                    }
                };

        try (var manager = WorkspaceManager.withNamespace(workspace, backend, namespace)) {
            TaskRecord task = new TaskRecord("t1", "sub", "agent-a", "s-1", null);
            task.setStatus(TaskStatus.RUNNING);
            manager.writeTaskRecord(alice, "agent-a", "s-1", task);
            Path persisted = workspace.resolve("alice").resolve(TASK_PATH);
            byte[] original = Files.readAllBytes(persisted);
            Instant heartbeat =
                    manager.readTaskRecord(alice, "agent-a", "s-1", "t1")
                            .orElseThrow()
                            .getLastUpdatedAt();

            assertFalse(
                    manager.failOrphanedTask(alice, "agent-a", "s-1", "t1", heartbeat, "first"));
            assertEquals(2, backend.uploads);
            assertArrayEquals(original, Files.readAllBytes(persisted));
            assertEquals(
                    TaskStatus.RUNNING,
                    manager.readTaskRecord(alice, "agent-a", "s-1", "t1")
                            .orElseThrow()
                            .getStatus());

            assertTrue(manager.failOrphanedTask(alice, "agent-a", "s-1", "t1", heartbeat, "retry"));
            assertEquals(
                    TaskStatus.FAILED,
                    manager.readTaskRecord(alice, "agent-a", "s-1", "t1")
                            .orElseThrow()
                            .getStatus());
            assertFalse(
                    manager.failOrphanedTask(alice, "agent-a", "s-1", "t1", Instant.MAX, "again"));
            assertEquals(3, backend.uploads);
        }
    }
}
