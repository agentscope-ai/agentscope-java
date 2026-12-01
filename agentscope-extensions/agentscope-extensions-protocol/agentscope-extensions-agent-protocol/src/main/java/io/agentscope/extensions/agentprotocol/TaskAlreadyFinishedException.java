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
package io.agentscope.extensions.agentprotocol;

/**
 * The submission names a task id that has already reached a terminal state, so it can never be
 * (re)started.
 *
 * <p>Reported as HTTP 409 with {@code status: task_finished}. Distinct from a busy session because
 * retrying or waiting cannot help: the id is spent, and the caller needs a new task id — which is a
 * different instruction than "wait for the running turn".
 */
final class TaskAlreadyFinishedException extends IllegalStateException {

    private final String taskId;

    TaskAlreadyFinishedException(String taskId) {
        super("task_id already finished: " + taskId);
        this.taskId = taskId;
    }

    String taskId() {
        return taskId;
    }
}
