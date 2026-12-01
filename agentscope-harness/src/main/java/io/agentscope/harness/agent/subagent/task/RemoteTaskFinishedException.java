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
package io.agentscope.harness.agent.subagent.task;

/**
 * The remote server refused a submission because the task id it names has already finished
 * ({@code POST /tasks} answered HTTP 409 with {@code status: task_finished}).
 *
 * <p>Nothing was started, and retrying cannot change that: a task id is spent once it reaches a
 * terminal state. This is deliberately separate from {@link RemoteSessionBusyException} — waiting
 * on the session or the task does not help here, and a caller that treats the two alike keeps
 * retrying an id that can never be accepted again.
 */
public final class RemoteTaskFinishedException extends RuntimeException {

    private final String taskId;

    public RemoteTaskFinishedException(String taskId, String detail) {
        super("task " + (taskId != null ? taskId : "?") + " has already finished: " + detail);
        this.taskId = taskId;
    }

    /** Task id the submission named, or {@code null} when the server did not report it. */
    public String taskId() {
        return taskId;
    }
}
