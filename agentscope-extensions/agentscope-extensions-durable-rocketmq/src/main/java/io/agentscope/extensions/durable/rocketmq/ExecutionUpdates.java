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
import io.agentscope.durable.ExecutionMessages.Event;
import java.util.List;

/** A transport frame for a contiguous page of unchanged execution source events. */
record ExecutionUpdates(ExecutionRequest request, List<Event> events) {
    static final int LIMIT = 16;

    ExecutionUpdates {
        events = List.copyOf(events);
        if (events.isEmpty() || events.size() > LIMIT)
            throw new IllegalArgumentException("Invalid execution update batch size");
        long sequence = events.get(0).sequence();
        for (var event : events) {
            ExecutionMessages.validate(event);
            if (!event.request().equals(request) || event.sequence() != sequence++)
                throw new IllegalArgumentException("Execution update batch is not contiguous");
        }
    }

    static ExecutionUpdates of(List<Event> events) {
        return new ExecutionUpdates(events.get(0).request(), events);
    }

    String key() {
        return events.get(0).eventId();
    }
}
