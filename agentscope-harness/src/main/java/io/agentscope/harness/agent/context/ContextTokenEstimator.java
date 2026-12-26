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
package io.agentscope.harness.agent.context;

import io.agentscope.core.message.Msg;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.TokenEstimator;
import java.util.List;

/** Replace with an adapter-specific tokenizer when available. Estimates are not provider usage. */
@FunctionalInterface
public interface ContextTokenEstimator {
    Estimate estimate(ModelCallInput input);

    /**
     * Estimates the messages of {@code input} on their own: tool schemas are never serialised and
     * per-request overhead is differenced out, so the result is the marginal cost of the messages
     * and does not grow with the number of tools the request carries. Use it whenever a single
     * message or a candidate history has to be priced inside a loop; {@link #estimate} stays the
     * entry point for charging a complete request. Callers price one message at a time and reuse
     * the number per message instance, so keep the per-call overhead low.
     */
    default long estimateMessages(ModelCallInput input) {
        return Math.max(
                0,
                estimate(messagesOnly(input, input.messages())).tokens()
                        - estimate(messagesOnly(input, List.of())).tokens());
    }

    record Estimate(long tokens, String method, boolean exact) {
        public Estimate {
            if (tokens < 0 || method == null)
                throw new IllegalArgumentException("Invalid estimate");
        }
    }

    static ContextTokenEstimator approximate() {
        return new ContextTokenEstimator() {
            @Override
            public Estimate estimate(ModelCallInput input) {
                return new Estimate(
                        TokenEstimator.estimate(input.messages(), input.tools()),
                        "mixed-text-2.5chars-media-2048-v1",
                        false);
            }

            @Override
            public long estimateMessages(ModelCallInput input) {
                return TokenEstimator.estimateMessages(input.messages());
            }
        };
    }

    private static ModelCallInput messagesOnly(ModelCallInput input, List<Msg> messages) {
        return new ModelCallInput(messages, List.of(), input.options(), input.model());
    }
}
