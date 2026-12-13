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
package io.agentscope.durable;

import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.SessionBackend.DispatchSchedule;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Function;

/** Thread notifications and durable dispatch transport for a distributed runtime. */
public interface TurnScheduler extends Wakeups {
    /** After a committed change, schedule publication of any due dispatch for this Thread. */
    default void changed(SessionBackend backend, ThreadKey thread) {
        publish(thread);
    }

    /** A scheduling hint captured in the mutation that generated it. */
    default void changed(SessionBackend backend, ThreadKey thread, DispatchSchedule schedule) {
        changed(backend, thread);
    }

    /** Delay before repairing the publisher's first attempt. */
    default Duration initialPublicationGrace() {
        return Duration.ZERO;
    }

    /** A newly admitted ready head whose dispatch and recovery deadline are already persisted. */
    default void submitted(SessionBackend backend, ThreadKey thread, DispatchSchedule schedule) {
        changed(backend, thread, schedule);
    }

    /** Publishes the already reserved successor of a committed terminal Turn. */
    default void handedOff(SessionBackend backend, ThreadKey thread, DispatchSchedule schedule) {
        changed(backend, thread, schedule);
    }

    /** A committed control can also wake the current owner of the targeted Turn. */
    default void controlChanged(SessionBackend backend, ThreadKey thread, String turnId) {
        changed(backend, thread);
    }

    /** Dispatch a notice obtained from the transaction that changed its Turn. */
    default void controlChanged(
            SessionBackend backend, TurnSignal signal, DispatchSchedule schedule) {
        controlChanged(backend, signal.thread(), signal.turnId());
    }

    /**
     * Starts one runner. The returned stage confirms a durable outcome or committed ownership,
     * before loading execution state. A false or failed stage must remain eligible for redelivery.
     * The transport repairs missed publications and expired leases from the indexed dispatches.
     */
    AutoCloseable start(
            SessionBackend backend,
            String runnerId,
            Function<TurnDispatch, CompletionStage<Boolean>> advance,
            Consumer<TurnSignal> refresh);

    /** Wake the receiver of a child result whose payload is already in the durable outbox. */
    default void threadResultReady(SessionBackend.ThreadResultDelivery delivery) {
        publish(delivery.target());
    }

    /** Stop taking new dispatches while allowing committed work to be published. */
    default void quiesce() {}
}
