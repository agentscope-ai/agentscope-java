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

import io.agentscope.harness.agent.subagent.protocol.RemoteAgentEvent;
import reactor.core.publisher.Flux;

/**
 * Event bus abstraction used by Agent Protocol task SSE endpoints.
 *
 * <p>The framework ships only {@link AgentProtocolTaskEventBus}, which keeps the replay buffer in
 * process memory. A deployment that streams a task from another instance supplies its own
 * implementation — Redis Streams, Kafka, NATS — as the {@code AgentProtocolEventBus} bean. That is a
 * deliberate boundary: a shared bus has to name a transport, and naming one would pull a client
 * dependency into every deployment, including the many that never run more than one instance.
 *
 * <p>An implementation must satisfy three properties that the process-local one gets for free. They
 * are stated on each method and are the whole reason a naive port of {@link
 * AgentProtocolTaskEventBus} fails across instances:
 *
 * <ol>
 *   <li>{@link #publish} assigns a per-task sequence that is unique across instances, not per
 *       instance.
 *   <li>{@link #subscribe} replays from shared storage, not from a local buffer.
 *   <li>{@link #complete} is visible to subscribers on every instance, not a local teardown.
 * </ol>
 */
public interface AgentProtocolEventBus {

    /**
     * Whether published events are visible to other processes.
     *
     * <p>The default keeps the shipped process-local bus contract. A distributed deployment must
     * provide a shared implementation that returns {@code true}; a mix of shared and process-local
     * collaborators is logged as a warning by {@link AgentProtocolTaskStore}, not rejected — the
     * framework cannot count instances, so refusing the mix would break a valid single-process
     * deployment.
     */
    default boolean isDistributed() {
        return false;
    }

    /**
     * Publishes an event for a task and returns the event after protocol fields are assigned.
     *
     * <p>The assigned sequence must be the next value for that task and must be unique across every
     * instance publishing for it. A per-instance counter is not sufficient: two instances would each
     * start at 1, and a subscriber resuming with {@code fromSeq} would then skip live events or
     * replay unrelated ones. Allocate it in shared storage — {@code INCR} on a per-task key, a
     * stream entry id, or compare-and-set on a stored counter.
     */
    RemoteAgentEvent publish(String taskId, RemoteAgentEvent event);

    /**
     * Subscribes to a task's event stream, replaying only events whose sequence is greater than
     * {@code fromSeq}.
     *
     * <p>Replay is part of the contract: a subscriber that attaches after the run started must still
     * receive what it missed. A shared implementation therefore keeps the replay buffer in shared
     * storage too — a local buffer behind a shared transport loses every event published by another
     * instance, which is precisely the case a second instance creates.
     */
    Flux<RemoteAgentEvent> subscribe(String taskId, long fromSeq);

    /**
     * Completes and releases the event stream for a terminal task.
     *
     * <p>Completion must be observable by subscribers on every instance, because the run that
     * finishes and the client that waits are usually not on the same one. Marking the task terminal
     * in shared storage satisfies this; removing a process-local channel does not — a subscriber
     * attached elsewhere would wait for an end that already happened.
     */
    void complete(String taskId);
}
