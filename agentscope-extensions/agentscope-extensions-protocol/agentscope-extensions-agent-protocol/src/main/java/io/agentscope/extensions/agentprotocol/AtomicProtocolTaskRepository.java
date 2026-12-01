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

import io.agentscope.harness.agent.subagent.task.TaskRecord;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Optional atomic persistence contract for the Agent Protocol task state machine.
 *
 * <p>Existing {@link ProtocolTaskRepository} implementations remain source-compatible. The task
 * store adapts a process-local legacy repository with a JVM-local striped lock. A repository that
 * reports {@link #isDistributed()} must implement this interface because a local lock cannot protect
 * another process.
 */
public interface AtomicProtocolTaskRepository extends ProtocolTaskRepository {

    /** Inserts {@code record} only when its id has no record yet. */
    boolean create(TaskRecord record);

    /**
     * Atomically replaces the stored record for {@code taskId} with what {@code step} returns.
     *
     * <p>{@code step} may run more than once when another writer wins the race, so it must be
     * deterministic and free of external side effects.
     */
    Optional<TaskRecord> update(String taskId, Function<TaskRecord, Optional<TaskRecord>> step);

    /**
     * Uses {@code repository} directly when it is atomic, otherwise adds a process-local
     * serialization layer for a single-instance legacy implementation.
     */
    static AtomicProtocolTaskRepository adapt(ProtocolTaskRepository repository) {
        Objects.requireNonNull(repository, "repository");
        if (repository instanceof AtomicProtocolTaskRepository atomic) {
            return atomic;
        }
        if (repository.isDistributed()) {
            throw new IllegalArgumentException(
                    repository.getClass().getName()
                            + " reports distributed storage but does not implement "
                            + AtomicProtocolTaskRepository.class.getSimpleName()
                            + "; a process-local lock cannot make its find/save transitions safe "
                            + "across instances");
        }
        return new SerializedProtocolTaskRepository(repository);
    }
}
