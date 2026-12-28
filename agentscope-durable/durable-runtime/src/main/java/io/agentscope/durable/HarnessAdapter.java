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

import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.TurnStatus;
import java.util.List;

/** A native Harness boundary, not another inference loop. Instances must support concurrent sessions. */
public interface HarnessAdapter extends AutoCloseable {
    enum RecoveryBoundary {
        NONE,
        CHECKPOINT,
        TOOL_BOUNDARY
    }

    enum EventDelivery {
        COMPLETED,
        DELTA
    }

    /** Guarantees required at command admission and when enforcing per-Turn settings. */
    record Features(boolean supplementalInputs, boolean modelAccounting) {}

    record Capabilities(
            String stateVersion,
            RecoveryBoundary recoveryBoundary,
            EventDelivery eventDelivery,
            boolean externalTools,
            List<String> inputContentTypes,
            Features features) {
        /** An adapter must opt in before the host accepts active inputs or model limits. */
        public Capabilities(
                String stateVersion,
                RecoveryBoundary recoveryBoundary,
                EventDelivery eventDelivery,
                boolean externalTools,
                List<String> inputContentTypes) {
            this(
                    stateVersion,
                    recoveryBoundary,
                    eventDelivery,
                    externalTools,
                    inputContentTypes,
                    new Features(false, false));
        }

        public Capabilities {
            if (features == null) features = new Features(false, false);
            DurableJson.text(stateVersion, "stateVersion");
            inputContentTypes = List.copyOf(inputContentTypes);
        }
    }

    Capabilities capabilities();

    /** Implementations must enforce or convey a frozen delegation policy before executing work. */
    default boolean supportsDelegationPolicy() {
        return false;
    }

    /** Factory and native invocation turn off event loops; all authoritative writes use the context. */
    void execute(HarnessContext context) throws Exception;

    /**
     * Settle FAILED, CANCELLED, or INTERRUPTED only after external operations settle. Clear native
     * pending work without inference before committing the terminal task, so the next Turn can use
     * this Thread.
     */
    default void settle(HarnessContext context, TurnStatus status, String error) throws Exception {
        if (status != TurnStatus.CANCELLED
                && status != TurnStatus.FAILED
                && status != TurnStatus.INTERRUPTED)
            throw new IllegalArgumentException(
                    "Settlement requires FAILED, CANCELLED, or INTERRUPTED");
        var frame = context.frame();
        context.commit(
                new Commit(
                        "settled:" + frame.turn().revision(),
                        frame.turn().revision(),
                        frame.checkpoint(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        status,
                        null,
                        null,
                        error));
    }

    @Override
    default void close() {}
}
