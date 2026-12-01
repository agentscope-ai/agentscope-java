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
package io.agentscope.extensions.agentprotocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.harness.agent.subagent.task.TaskRecord;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * What a client sees for one task: the snapshot branches and the blocking wait.
 *
 * <p>The view delegates the "is this run still alive" decision to the record layer, so these tests
 * pin what the view itself adds — which fields each state exposes, and that the wait does not block
 * past its deadline or block at all for a missing task.
 */
@Timeout(20)
class ProtocolTaskViewTest {

    private ProtocolTaskRecords records;
    private ProtocolTaskView view;

    @BeforeEach
    void setUp() {
        records = mock(ProtocolTaskRecords.class);
        view =
                new ProtocolTaskView(
                        records,
                        mock(ProtocolTaskRepository.class),
                        mock(ProtocolTaskRunRegistry.class));
    }

    @Test
    void snapshotOfAMissingTaskReportsAnErrorInsteadOfAnEmptyBody() {
        when(records.findRepaired("t-missing")).thenReturn(Optional.empty());

        Map<String, Object> out = view.snapshot("t-missing");

        assertEquals("error", out.get("status"));
        assertEquals("task not found", out.get("error"));
    }

    @Test
    void snapshotOfACompletedRecordCarriesItsResultAndSession() {
        TaskRecord record = record(TaskStatus.COMPLETED);
        record.setResult("done");
        when(records.findRepaired("t1")).thenReturn(Optional.of(record));

        Map<String, Object> out = view.snapshot("t1");

        assertEquals("success", out.get("status"), "the wire name for a completed task");
        assertEquals("done", out.get("result"));
        assertEquals("conv-1", out.get("session_id"), "the conversation, not the turn");
    }

    @Test
    void snapshotOfAPausedRecordCarriesThePendingConfirmsAndDeadline() {
        TaskRecord record = record(TaskStatus.RUNNING);
        record.setAwaitingConfirm(true);
        record.setPendingConfirms(List.of());
        when(records.findRepaired("t1")).thenReturn(Optional.of(record));
        Instant deadline = Instant.parse("2026-01-01T00:00:00Z");
        when(records.confirmDeadline(record)).thenReturn(deadline);

        Map<String, Object> out = view.snapshot("t1");

        assertEquals("awaiting_confirm", out.get("status"));
        assertEquals(deadline.toString(), out.get("confirm_expires_at"));
        assertFalse(
                out.containsKey("pending_confirms"),
                "an empty confirm list is normalised away rather than reported as an empty array");
    }

    @Test
    void snapshotOfALiveRunIsReportedAsRunning() {
        TaskRecord record = record(TaskStatus.RUNNING);
        when(records.findRepaired("t1")).thenReturn(Optional.of(record));
        when(records.confirmDeadline(record)).thenReturn(null);

        Map<String, Object> withoutLease = view.snapshot("t1");
        assertEquals("running", withoutLease.get("status"));

        ProtocolTaskRunRegistry registry = mock(ProtocolTaskRunRegistry.class);
        when(registry.find(anyString()))
                .thenReturn(
                        Optional.of(
                                new ProtocolTaskLease(
                                        "t1", "host:1", "lease-1", Instant.now().plusSeconds(30))));
        ProtocolTaskView withLease =
                new ProtocolTaskView(records, mock(ProtocolTaskRepository.class), registry);

        assertEquals("running", withLease.snapshot("t1").get("status"));
    }

    @Test
    void waitForReturnsAsSoonAsTheRecordIsTerminal() throws Exception {
        TaskRecord record = record(TaskStatus.COMPLETED);
        record.setResult("done");
        when(records.findRepaired("t1")).thenReturn(Optional.of(record));

        Map<String, Object> out = view.waitFor("t1", 1_000);

        assertEquals("success", out.get("status"));
        assertEquals("done", out.get("result"));
    }

    @Test
    void waitForDoesNotBlockPastItsDeadline() throws Exception {
        TaskRecord record = record(TaskStatus.RUNNING);
        when(records.findRepaired("t1")).thenReturn(Optional.of(record));

        long started = System.nanoTime();
        Map<String, Object> out = view.waitFor("t1", 40);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertEquals("error", out.get("status"));
        assertTrue(String.valueOf(out.get("error")).contains("wait timeout"));
        assertTrue(elapsedMs < 5_000, "the wait must stop at its own deadline, took " + elapsedMs);
    }

    @Test
    void waitForReportsAMissingTaskInsteadOfBlocking() throws Exception {
        when(records.findRepaired("t-missing")).thenReturn(Optional.empty());

        Map<String, Object> out = view.waitFor("t-missing", 1_000);

        assertEquals("error", out.get("status"));
        assertEquals("task not found", out.get("error"));
    }

    private static TaskRecord record(TaskStatus status) {
        TaskRecord record = new TaskRecord("t1", "worker", "parent", "parent-session", "conv-1");
        record.setStatus(status);
        return record;
    }
}
