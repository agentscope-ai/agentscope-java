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

import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.MessageEvent;
import org.a2aproject.sdk.client.TaskEvent;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.compat03.client.ClientEvent_v0_3;
import org.a2aproject.sdk.compat03.client.MessageEvent_v0_3;
import org.a2aproject.sdk.compat03.client.TaskEvent_v0_3;
import org.a2aproject.sdk.compat03.client.TaskUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.Artifact_v0_3;
import org.a2aproject.sdk.compat03.spec.DataPart_v0_3;
import org.a2aproject.sdk.compat03.spec.FilePart_v0_3;
import org.a2aproject.sdk.compat03.spec.FileWithBytes_v0_3;
import org.a2aproject.sdk.compat03.spec.FileWithUri_v0_3;
import org.a2aproject.sdk.compat03.spec.Message_v0_3;
import org.a2aproject.sdk.compat03.spec.Part_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskArtifactUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskStatusUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskStatus_v0_3;
import org.a2aproject.sdk.compat03.spec.Task_v0_3;
import org.a2aproject.sdk.compat03.spec.TextPart_v0_3;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.FileWithUri;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;

/** Adapts the 0.3 SDK types at the transport boundary so both versions share the event handlers. */
final class LegacyEventMapper {

    private LegacyEventMapper() {}

    static Message_v0_3 toLegacy(Message message) {
        return new Message_v0_3(
                message.role() == Message.Role.ROLE_AGENT
                        ? Message_v0_3.Role.AGENT
                        : Message_v0_3.Role.USER,
                message.parts().stream().map(LegacyEventMapper::toLegacy).toList(),
                message.messageId(),
                message.contextId(),
                message.taskId(),
                message.referenceTaskIds(),
                message.metadata(),
                message.extensions());
    }

    private static Part_v0_3<?> toLegacy(Part<?> part) {
        if (part instanceof TextPart text) {
            return new TextPart_v0_3(text.text(), text.metadata());
        }
        if (part instanceof DataPart data) {
            if (!(data.data() instanceof Map<?, ?> values)) {
                throw new IllegalArgumentException(
                        "A2A 0.3 requires a JSON object in a data part.");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> object = (Map<String, Object>) values;
            return new DataPart_v0_3(object, data.metadata());
        }
        if (!(part instanceof FilePart file)) {
            throw new IllegalArgumentException(
                    "Unsupported A2A 0.3 part: " + part.getClass().getName());
        }
        if (file.file() instanceof FileWithBytes bytes) {
            return new FilePart_v0_3(
                    new FileWithBytes_v0_3(bytes.mimeType(), bytes.name(), bytes.bytes()),
                    file.metadata());
        }
        FileWithUri uri = (FileWithUri) file.file();
        return new FilePart_v0_3(
                new FileWithUri_v0_3(uri.mimeType(), uri.name(), uri.uri()), file.metadata());
    }

    static ClientEvent toCurrent(ClientEvent_v0_3 event) {
        if (event instanceof MessageEvent_v0_3 message) {
            return new MessageEvent(toCurrent(message.getMessage()));
        }
        if (event instanceof TaskEvent_v0_3 task) {
            return new TaskEvent(toCurrent(task.getTask(), true));
        }
        TaskUpdateEvent_v0_3 update = (TaskUpdateEvent_v0_3) event;
        if (update.getUpdateEvent() instanceof TaskStatusUpdateEvent_v0_3 status) {
            // The 0.3 "final" flag ends this stream. The state tells us whether the task
            // completed or is waiting for user input or authorization.
            TaskStatusUpdateEvent current =
                    new TaskStatusUpdateEvent(
                            status.taskId(),
                            toCurrent(status.status()),
                            status.contextId(),
                            status.metadata());
            return new TaskUpdateEvent(
                    toCurrent(update.getTask(), current.isFinalOrInterrupted()), current);
        }
        TaskArtifactUpdateEvent_v0_3 chunk = (TaskArtifactUpdateEvent_v0_3) update.getUpdateEvent();
        return new TaskUpdateEvent(
                toCurrent(update.getTask(), false),
                new TaskArtifactUpdateEvent(
                        chunk.taskId(),
                        toCurrent(chunk.artifact()),
                        chunk.contextId(),
                        chunk.append(),
                        chunk.lastChunk(),
                        chunk.metadata()));
    }

    private static Task toCurrent(Task_v0_3 task, boolean snapshot) {
        // The SDK accumulates every chunk. Avoid converting the entire history on each delta.
        return new Task(
                task.id(),
                task.contextId(),
                toCurrent(task.status()),
                snapshot
                        ? task.artifacts().stream().map(LegacyEventMapper::toCurrent).toList()
                        : List.of(),
                snapshot
                        ? task.history().stream().map(LegacyEventMapper::toCurrent).toList()
                        : List.of(),
                task.metadata());
    }

    private static TaskStatus toCurrent(TaskStatus_v0_3 status) {
        TaskState state =
                switch (status.state()) {
                    case SUBMITTED -> TaskState.TASK_STATE_SUBMITTED;
                    case WORKING -> TaskState.TASK_STATE_WORKING;
                    case INPUT_REQUIRED -> TaskState.TASK_STATE_INPUT_REQUIRED;
                    case AUTH_REQUIRED -> TaskState.TASK_STATE_AUTH_REQUIRED;
                    case COMPLETED -> TaskState.TASK_STATE_COMPLETED;
                    case CANCELED -> TaskState.TASK_STATE_CANCELED;
                    case FAILED -> TaskState.TASK_STATE_FAILED;
                    case REJECTED -> TaskState.TASK_STATE_REJECTED;
                    case UNKNOWN -> TaskState.TASK_STATE_UNSPECIFIED;
                };
        return new TaskStatus(
                state,
                status.message() == null ? null : toCurrent(status.message()),
                status.timestamp());
    }

    private static Artifact toCurrent(Artifact_v0_3 artifact) {
        return new Artifact(
                artifact.artifactId(),
                artifact.name(),
                artifact.description(),
                artifact.parts().stream().map(LegacyEventMapper::toCurrent).toList(),
                artifact.metadata(),
                artifact.extensions());
    }

    private static Message toCurrent(Message_v0_3 message) {
        return Message.builder()
                .role(
                        message.role() == Message_v0_3.Role.AGENT
                                ? Message.Role.ROLE_AGENT
                                : Message.Role.ROLE_USER)
                .parts(message.parts().stream().map(LegacyEventMapper::toCurrent).toList())
                .messageId(message.messageId())
                .contextId(message.contextId())
                .taskId(message.taskId())
                .referenceTaskIds(message.referenceTaskIds())
                .metadata(message.metadata())
                .extensions(message.extensions())
                .build();
    }

    private static Part<?> toCurrent(Part_v0_3<?> part) {
        if (part instanceof TextPart_v0_3 text) {
            return new TextPart(text.text(), text.metadata());
        }
        if (part instanceof DataPart_v0_3 data) {
            return new DataPart(data.data(), data.metadata());
        }
        FilePart_v0_3 file = (FilePart_v0_3) part;
        String type = Objects.toString(file.file().mimeType(), "");
        String name = Objects.toString(file.file().name(), "");
        return new FilePart(
                file.file() instanceof FileWithBytes_v0_3 bytes
                        ? new FileWithBytes(type, name, bytes.bytes())
                        : new FileWithUri(type, name, ((FileWithUri_v0_3) file.file()).uri()),
                file.metadata());
    }
}
