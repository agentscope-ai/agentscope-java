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
package io.agentscope.extensions.durable.rocketmq;

import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.ExecutionMessages.Command;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import org.apache.rocketmq.client.apis.message.MessageView;

@Name("io.agentscope.DurableMqExecutionTransfer")
@Enabled(false)
@StackTrace(false)
final class ExecutionTransferEvent extends Event {
    private static final EventType TYPE = EventType.getEventType(ExecutionTransferEvent.class);

    String executionId;
    String turnId;
    String eventId;
    String kind;
    String stage;
    String messageId;
    String batchId;
    long bornMillis;
    long pendingSinceMillis;
    int activePublications;
    long deferredWakeups;
    String origin;
    int attempt;
    long waitNanos;
    String outcome = "error";
    long sequence;

    static ExecutionTransferEvent start(String stage) {
        if (!TYPE.isEnabled()) return null;
        var timing = new ExecutionTransferEvent();
        timing.stage = stage;
        timing.begin();
        return timing;
    }

    void request(ExecutionRequest request) {
        executionId = request.executionId();
        turnId = request.turnId();
    }

    void control(Command command) {
        request(command.request());
        eventId = command.commandId();
        kind = command.kind().name();
    }

    void delivery(MessageView message) {
        messageId = String.valueOf(message.getMessageId());
        bornMillis = message.getBornTimestamp();
        attempt = message.getDeliveryAttempt();
    }

    void update(ExecutionMessages.Event event) {
        request(event.request());
        eventId = event.eventId();
        sequence = event.sequence();
        kind =
                event.result() != null
                        ? event.result().state().name()
                        : event.output().terminal() ? "terminal-output" : "output";
    }
}
