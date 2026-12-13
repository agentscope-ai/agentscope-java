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
package io.agentscope.core.middleware;

import io.agentscope.core.message.ToolResultBlock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-process results and settlement ownership for one acting batch.
 *
 * <p>ReActAgent supplies this object in Reactor Context under {@code ActingBatch.class}.
 * Middleware can read the exact result after observing its end event, even when the public
 * event stream only carries progress deltas.
 */
public final class ActingBatch {

    private final Map<String, ToolResultBlock> results = new ConcurrentHashMap<>();
    private final AtomicBoolean offloaded = new AtomicBoolean();

    /** Record the original tool result before publishing its end event. */
    public void recordResult(String toolCallId, ToolResultBlock result) {
        results.put(toolCallId, result);
    }

    /** Return the original result if it has been recorded, or {@code null}. */
    public ToolResultBlock getResult(String toolCallId) {
        return results.get(toolCallId);
    }

    /** Claim foreground settlement before writing results and completing the acting stream. */
    public boolean tryOffload() {
        return offloaded.compareAndSet(false, true);
    }

    /** Return whether middleware has taken responsibility for foreground settlement. */
    public boolean isOffloaded() {
        return offloaded.get();
    }
}
