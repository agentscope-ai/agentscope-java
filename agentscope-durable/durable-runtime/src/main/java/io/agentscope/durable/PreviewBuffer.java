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

import io.agentscope.durable.DurableTypes.LiveEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Best-effort previews never block publishers or advance the durable cursor. */
final class PreviewBuffer {
    static final int CAPACITY = EventStreamOptions.LIVE_BUFFER_CAPACITY;
    static final int MAX_ENCODED_BYTES = 64 * 1024;
    static final int BATCH = 32;
    private final ArrayBlockingQueue<LiveEvent> queue = new ArrayBlockingQueue<>(CAPACITY);
    private final LivePreviewState order = new LivePreviewState();

    boolean offer(LiveEvent event) {
        return queue.remainingCapacity() > 0
                && DurableJson.fitsEncodedLimit(event, MAX_ENCODED_BYTES)
                && queue.offer(event);
    }

    int drain(DurableSession session, Consumer<LiveEvent> sink, BooleanSupplier closed) {
        var batch = new ArrayList<LiveEvent>(BATCH);
        queue.drainTo(batch, BATCH);
        if (batch.isEmpty() || closed.getAsBoolean()) return 0;
        List<LiveEvent> pending;
        try {
            pending = session.pendingPreviews(batch);
        } catch (RuntimeException error) {
            System.getLogger(PreviewBuffer.class.getName())
                    .log(
                            System.Logger.Level.WARNING,
                            "Preview eligibility lookup failed for Session " + session.key(),
                            error);
            return batch.size();
        }
        for (var event : pending) {
            if (closed.getAsBoolean()) break;
            if (order.accepts(event)) sink.accept(event);
        }
        return batch.size();
    }

    void clear() {
        queue.clear();
    }
}
