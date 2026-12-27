/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.agentscope.core.a2a.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.a2aproject.sdk.client.MessageEvent;
import org.a2aproject.sdk.client.TaskEvent;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.compat03.client.MessageEvent_v0_3;
import org.a2aproject.sdk.compat03.client.TaskEvent_v0_3;
import org.a2aproject.sdk.compat03.client.TaskUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.Artifact_v0_3;
import org.a2aproject.sdk.compat03.spec.FilePart_v0_3;
import org.a2aproject.sdk.compat03.spec.FileWithBytes_v0_3;
import org.a2aproject.sdk.compat03.spec.Message_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskArtifactUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskState_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskStatusUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskStatus_v0_3;
import org.a2aproject.sdk.compat03.spec.Task_v0_3;
import org.a2aproject.sdk.compat03.spec.TextPart_v0_3;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.FileWithUri;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

class LegacyEventMapperTest {

    @Test
    void messageRoundTripPreservesIdentityMetadataAndParts() {
        Message message =
                Message.builder()
                        .role(Message.Role.ROLE_USER)
                        .messageId("m")
                        .contextId("c")
                        .taskId("t")
                        .referenceTaskIds(List.of("other"))
                        .metadata(Map.of("userId", "alice"))
                        .extensions(List.of("urn:test"))
                        .parts(
                                new TextPart("hello", Map.of("lang", "en")),
                                new DataPart(
                                        Map.of("nested", List.of("x")), Map.of("tool", "search")),
                                new FilePart(
                                        new FileWithUri(
                                                "image/png", "a.png", "https://example.org/a.png"),
                                        Map.of("k", "v")),
                                new FilePart(new FileWithBytes("text/plain", "a.txt", "YQ==")))
                        .build();

        Message_v0_3 legacy = LegacyEventMapper.toLegacy(message);
        assertEquals(Message_v0_3.Role.USER, legacy.role());
        FilePart_v0_3 attachment = assertInstanceOf(FilePart_v0_3.class, legacy.parts().get(3));
        assertEquals(new FileWithBytes_v0_3("text/plain", "a.txt", "YQ=="), attachment.file());

        Message restored =
                assertInstanceOf(
                                MessageEvent.class,
                                LegacyEventMapper.toCurrent(new MessageEvent_v0_3(legacy)))
                        .getMessage();
        assertEquals(message.role(), restored.role());
        assertEquals(message.messageId(), restored.messageId());
        assertEquals(message.contextId(), restored.contextId());
        assertEquals(message.taskId(), restored.taskId());
        assertEquals(message.metadata(), restored.metadata());
        assertEquals(message.referenceTaskIds(), restored.referenceTaskIds());
        assertEquals(message.extensions(), restored.extensions());
        assertEquals(message.parts().subList(0, 3), restored.parts().subList(0, 3));
        FilePart file = assertInstanceOf(FilePart.class, restored.parts().get(3));
        assertEquals("YQ==", assertInstanceOf(FileWithBytes.class, file.file()).bytes());
    }

    @Test
    void rejectsNonObjectDataInsteadOfChangingItsShape() {
        Message message =
                Message.builder()
                        .role(Message.Role.ROLE_USER)
                        .parts(new DataPart(List.of(1)))
                        .build();
        assertThrows(IllegalArgumentException.class, () -> LegacyEventMapper.toLegacy(message));
    }

    @Test
    void finalStreamEventCanStillRequireAuthorization() {
        Message_v0_3 prompt =
                new Message_v0_3.Builder()
                        .role(Message_v0_3.Role.AGENT)
                        .parts(new TextPart_v0_3("Log in"))
                        .build();
        TaskStatus_v0_3 status = new TaskStatus_v0_3(TaskState_v0_3.AUTH_REQUIRED, prompt, null);
        Task_v0_3 task = new Task_v0_3("t", "c", status, null, List.of(prompt), Map.of("x", 1));
        TaskStatusUpdateEvent_v0_3 event =
                new TaskStatusUpdateEvent_v0_3("t", status, "c", true, Map.of("key", "value"));
        TaskUpdateEvent update =
                assertInstanceOf(
                        TaskUpdateEvent.class,
                        LegacyEventMapper.toCurrent(new TaskUpdateEvent_v0_3(task, event)));
        TaskStatusUpdateEvent mapped =
                assertInstanceOf(TaskStatusUpdateEvent.class, update.getUpdateEvent());
        assertFalse(mapped.isFinal());
        assertTrue(mapped.isFinalOrInterrupted());
        assertEquals(TaskState.TASK_STATE_AUTH_REQUIRED, mapped.status().state());
        assertEquals(Message.Role.ROLE_AGENT, mapped.status().message().role());
        assertEquals(status.timestamp(), mapped.status().timestamp());
        assertEquals(event.metadata(), mapped.metadata());
        assertEquals(mapped.status().message(), update.getTask().history().get(0));
    }

    @Test
    void preservesArtifactChunkFlagsAndCompletedTaskSnapshot() {
        Artifact_v0_3 artifact =
                new Artifact_v0_3(
                        "a",
                        "output",
                        null,
                        List.of(new TextPart_v0_3("ok")),
                        Map.of("lang", "en"),
                        null);
        Task_v0_3 running =
                new Task_v0_3(
                        "t",
                        "c",
                        new TaskStatus_v0_3(TaskState_v0_3.WORKING),
                        List.of(artifact),
                        null,
                        null);
        TaskArtifactUpdateEvent_v0_3 chunk =
                new TaskArtifactUpdateEvent_v0_3(
                        "t", artifact, "c", true, false, Map.of("sequence", 2));
        TaskUpdateEvent event =
                assertInstanceOf(
                        TaskUpdateEvent.class,
                        LegacyEventMapper.toCurrent(new TaskUpdateEvent_v0_3(running, chunk)));
        TaskArtifactUpdateEvent update =
                assertInstanceOf(TaskArtifactUpdateEvent.class, event.getUpdateEvent());
        assertTrue(update.append());
        assertFalse(update.lastChunk());
        assertEquals(chunk.metadata(), update.metadata());
        assertEquals("a", update.artifact().artifactId());
        assertEquals(artifact.metadata(), update.artifact().metadata());
        assertEquals(
                "ok", assertInstanceOf(TextPart.class, update.artifact().parts().get(0)).text());

        Task_v0_3 completed =
                new Task_v0_3.Builder(running)
                        .status(new TaskStatus_v0_3(TaskState_v0_3.COMPLETED))
                        .build();
        Task result =
                assertInstanceOf(
                                TaskEvent.class,
                                LegacyEventMapper.toCurrent(new TaskEvent_v0_3(completed)))
                        .getTask();
        assertEquals("t", result.id());
        assertEquals(TaskState.TASK_STATE_COMPLETED, result.status().state());
        assertEquals(List.of(update.artifact()), result.artifacts());
    }
}
