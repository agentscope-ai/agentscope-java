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

import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * What a client sees: the JSON shape of one task, the blocking wait, and the operator sweep.
 *
 * <p>Kept apart from the state machine because it changes for a different reason — the wire format
 * moves when a client needs a new field, while the transitions move when the coordination protocol
 * does. Both read through {@link ProtocolTaskRecords#findRepaired}, so every projection first gives
 * a dead run the chance to settle.
 *
 * <p>Mapping rules worth knowing:
 *
 * <ul>
 *   <li>{@code awaiting_confirm} is a projection, not a status: the record is still {@code running}
 *       so that heartbeats, leases and the read-side repair keep treating it as live.
 *   <li>A {@code pending} record whose lease is held reports {@code running}, because the task is
 *       already someone's to execute.
 *   <li>Summaries stay deliberately narrow: enough to decide whether to {@code GET} the task, not a
 *       second full record format to keep in sync.
 * </ul>
 */
final class ProtocolTaskView {

    private final ProtocolTaskRecords records;
    private final ProtocolTaskRepository repository;
    private final ProtocolTaskRunRegistry runRegistry;

    ProtocolTaskView(
            ProtocolTaskRecords records,
            ProtocolTaskRepository repository,
            ProtocolTaskRunRegistry runRegistry) {
        this.records = records;
        this.repository = repository;
        this.runRegistry = runRegistry;
    }

    /**
     * Protocol snapshot for {@code taskId}: status, result, error and pending confirmations.
     *
     * <p>A record whose lease is gone is settled as a failure first, so a client never waits on a
     * run that no longer exists.
     */
    Map<String, Object> snapshot(String taskId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("task_id", taskId);
        Optional<TaskRecord> rec = records.findRepaired(taskId);
        if (rec.isEmpty()) {
            m.put("status", "error");
            m.put("error", "task not found");
            return m;
        }
        TaskRecord r = rec.get();
        // The session, not this task, is the conversation: clients aggregate the turns of one
        // conversation by it, and a task id only names one turn.
        if (r.getSubSessionId() != null) {
            m.put("session_id", r.getSubSessionId());
        }
        m.put("status", mapStatus(r));
        if (r.getErrorMessage() != null) {
            m.put("error", r.getErrorMessage());
        }
        if (r.getStatus() == TaskStatus.COMPLETED && r.getResult() != null) {
            m.put("result", r.getResult());
        }
        if (r.isAwaitingConfirm() && r.getPendingConfirms() != null) {
            m.put("pending_confirms", r.getPendingConfirms());
        }
        if (r.isAwaitingConfirm()) {
            Instant deadline = records.confirmDeadline(r);
            if (deadline != null) {
                m.put("confirm_expires_at", deadline.toString());
            }
        }
        if (!r.isAwaitingConfirm()
                && (r.getStatus() == TaskStatus.RUNNING || r.getStatus() == TaskStatus.PENDING)
                && runRegistry.find(ProtocolTaskLeases.taskKey(taskId)).isPresent()) {
            m.put("status", "running");
        }
        return m;
    }

    /**
     * Blocks until the task reaches a terminal state or the timeout elapses. Does not complete while
     * awaiting confirmation — returns {@code awaiting_confirm} so the client can resume.
     *
     * <p>The stored record is the source of truth, so this works whichever instance runs the task.
     */
    Map<String, Object> waitFor(String taskId, long timeoutMs) throws InterruptedException {
        long deadline = timeoutMs > 0 ? System.currentTimeMillis() + timeoutMs : Long.MAX_VALUE;

        int attempt = 0;
        while (System.currentTimeMillis() < deadline) {
            Optional<TaskRecord> rec = records.findRepaired(taskId);
            if (rec.isEmpty()) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("status", "error");
                err.put("error", "task not found");
                return err;
            }
            TaskRecord r = rec.get();
            if (r.isAwaitingConfirm()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("status", "awaiting_confirm");
                if (r.getPendingConfirms() != null) {
                    out.put("pending_confirms", r.getPendingConfirms());
                }
                Instant confirmBy = records.confirmDeadline(r);
                if (confirmBy != null) {
                    out.put("confirm_expires_at", confirmBy.toString());
                }
                return out;
            }
            if (r.getStatus().isTerminal()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("status", mapStatus(r));
                if (r.getStatus() == TaskStatus.COMPLETED) {
                    out.put("result", r.getResult() != null ? r.getResult() : "");
                } else if (r.getStatus() == TaskStatus.FAILED) {
                    out.put("error", r.getErrorMessage());
                }
                return out;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            long sleepMs =
                    Math.min(Math.min(5_000L, remaining), 200L * (1L << Math.min(attempt++, 4)));
            Thread.sleep(sleepMs);
        }

        Map<String, Object> tout = new LinkedHashMap<>();
        tout.put("status", "error");
        tout.put("error", "wait timeout after " + timeoutMs + " ms");
        return tout;
    }

    /** Session stored on {@code record}, falling back to its task id for old records. */
    static String sessionIdOf(TaskRecord record) {
        String sessionId = record.getSubSessionId();
        return sessionId != null && !sessionId.isBlank() ? sessionId : record.getTaskId();
    }

    static String mapStatus(TaskRecord r) {
        if (r.isAwaitingConfirm()) {
            return "awaiting_confirm";
        }
        return switch (r.getStatus()) {
            case PENDING -> "pending";
            case RUNNING -> "running";
            case COMPLETED -> "success";
            case FAILED -> "error";
            case CANCELLED -> "cancelled";
        };
    }
}
