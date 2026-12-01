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
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Control-plane persistence for Agent Protocol {@link TaskRecord}s.
 *
 * <p>This store is <strong>not</strong> an execution agent's workspace. Task HTTP endpoints need a
 * global {@code task_id} lookup independent of which {@link
 * io.agentscope.harness.agent.HarnessAgent} ran the task; records therefore live under a dedicated
 * protocol bucket (see {@link AgentProtocolConstants#PROTOCOL_AGENT_ID}). Each agent's own {@link
 * io.agentscope.harness.agent.workspace.WorkspaceManager} continues to own MEMORY / sessions /
 * skills for that agent only.
 */
public interface ProtocolTaskRepository {

    /**
     * Whether records written through this repository are visible to other processes.
     *
     * <p>Diagnostic only. It describes where the state lives, not how the process is deployed, and
     * nothing in the framework keys correctness off it: a single process still writes a task record
     * from several threads, and nothing here can prove how many processes read the same store. The
     * task store logs the shared/local split of its collaborators at startup so a mix is visible,
     * but it does not reject one — only the deployment knows whether more than one process serves
     * the protocol.
     */
    default boolean isDistributed() {
        return false;
    }

    /**
     * Returns the records matching {@code statuses}, in the repository's own order.
     *
     * <p>Enumeration is what lets an operator sweep outstanding tasks: the read-side repair only
     * fires when a task is read, so a deployment that wants every record to converge needs a way to
     * walk them. An implementation that cannot enumerate must throw {@link
     * UnsupportedOperationException} — the HTTP layer maps that to 501 rather than returning a
     * misleading empty list.
     *
     * @param statuses statuses to include, or an empty set for all
     * @param limit maximum number of records to return
     * @param offset number of matching records to skip
     */
    default List<TaskRecord> list(Set<TaskStatus> statuses, int limit, int offset) {
        throw new UnsupportedOperationException(
                getClass().getName() + " cannot enumerate task records");
    }

    /**
     * Upserts the given task record.
     *
     * <p>This is the compatibility write inherited from earlier releases. State transitions in the
     * Agent Protocol task store require {@link AtomicProtocolTaskRepository}; a legacy repository is
     * adapted with a process-local serialization lock when it reports {@link #isDistributed()}
     * {@code false}. A distributed legacy repository must implement the atomic interface instead of
     * relying on a read-then-write sequence.
     */
    void save(TaskRecord record);

    /** Returns the task with the given id, or empty if unknown. */
    Optional<TaskRecord> find(String taskId);

    /**
     * Deletes the record for {@code taskId}.
     *
     * <p>This is the archival entry point, not part of the state machine: a caller exports the
     * record and then removes it. Deleting a record that is still running leaves a task nobody can
     * observe or settle, so callers should filter on terminal status first.
     *
     * <p>The default throws, so an implementation opts in explicitly. A repository that cannot
     * delete should fail loudly rather than accept a call that silently keeps the record.
     */
    default void delete(String taskId) {
        throw new UnsupportedOperationException(
                getClass().getName() + " cannot delete task records");
    }
}
