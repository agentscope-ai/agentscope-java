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

package io.agentscope.durable.agentscope;

import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

@Name("io.agentscope.DurablePreparation")
@Enabled(false)
@StackTrace(false)
final class PreparationTiming extends Event implements AutoCloseable {
    private static final EventType TYPE = EventType.getEventType(PreparationTiming.class);
    String stage;
    String turnId;

    static PreparationTiming start(String stage, String turnId) {
        if (!TYPE.isEnabled()) return null;
        var timing = new PreparationTiming();
        timing.stage = stage;
        timing.turnId = turnId;
        timing.begin();
        return timing;
    }

    @Override
    public void close() {
        commit();
    }
}
