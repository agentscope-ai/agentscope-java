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
package io.agentscope.core.model;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * Represents token usage information for chat completion responses.
 *
 * <p>This immutable data class tracks the number of tokens used during a chat completion,
 * including input tokens (prompt), output tokens (generated response), and execution time.
 * Optional token details are subsets of these counts. A null detail is unreported, whereas
 * zero is an explicit count. Details are excluded from the legacy 1.x JSON representation.
 */
public class ChatUsage {

    // Keep omissions distinct from explicit zeroes while merging streaming snapshots.
    private final Integer inputTokens;
    private final Integer outputTokens;
    private final double time;
    private final Long reasoningTokens;
    private final Long cachedInputTokens;
    private final Long cacheWriteInputTokens;

    /**
     * Creates a new ChatUsage instance.
     *
     * @param inputTokens the number of tokens used for the input/prompt
     * @param outputTokens the number of tokens used for the output/generated response
     * @param time the execution time in seconds
     */
    public ChatUsage(int inputTokens, int outputTokens, double time) {
        this(inputTokens, outputTokens, time, null, null, null);
    }

    /**
     * Creates usage with optional provider-reported token details.
     * Negative details are treated as unreported.
     *
     * @param inputTokens total prompt tokens
     * @param outputTokens total completion tokens
     * @param time execution time in seconds
     * @param reasoningTokens output tokens used for reasoning, or null
     * @param cachedInputTokens input tokens read from the prompt cache, or null
     * @param cacheWriteInputTokens input tokens written to the prompt cache, or null
     */
    public ChatUsage(
            int inputTokens,
            int outputTokens,
            double time,
            Long reasoningTokens,
            Long cachedInputTokens,
            Long cacheWriteInputTokens) {
        this(
                Integer.valueOf(inputTokens),
                Integer.valueOf(outputTokens),
                time,
                reasoningTokens,
                cachedInputTokens,
                cacheWriteInputTokens);
    }

    private ChatUsage(
            Integer inputTokens,
            Integer outputTokens,
            double time,
            Long reasoningTokens,
            Long cachedInputTokens,
            Long cacheWriteInputTokens) {
        this.inputTokens = inputTokens;
        this.outputTokens = outputTokens;
        this.time = time;
        this.reasoningTokens = nonNegative(reasoningTokens);
        this.cachedInputTokens = nonNegative(cachedInputTokens);
        this.cacheWriteInputTokens = nonNegative(cacheWriteInputTokens);
    }

    private static Long nonNegative(Long count) {
        return count != null && count >= 0 ? count : null;
    }

    /**
     * Merge a later cumulative usage snapshot from the same model stream.
     * Omitted counts retain their previous values, including when only details are reported.
     * Explicit zeroes replace earlier counts.
     *
     * @param update the later snapshot
     * @return the combined snapshot with the latest elapsed time
     */
    public ChatUsage mergeStreamingUpdate(ChatUsage update) {
        return new ChatUsage(
                update.inputTokens != null ? update.inputTokens : inputTokens,
                update.outputTokens != null ? update.outputTokens : outputTokens,
                update.time,
                update.reasoningTokens != null ? update.reasoningTokens : reasoningTokens,
                update.cachedInputTokens != null ? update.cachedInputTokens : cachedInputTokens,
                update.cacheWriteInputTokens != null
                        ? update.cacheWriteInputTokens
                        : cacheWriteInputTokens);
    }

    /** @return output tokens used for reasoning, or null if unreported */
    @JsonIgnore
    public Long getReasoningTokens() {
        return reasoningTokens;
    }

    /** @return input tokens read from the prompt cache, or null if unreported */
    @JsonIgnore
    public Long getCachedInputTokens() {
        return cachedInputTokens;
    }

    /** @return input tokens written to the prompt cache, or null if unreported */
    @JsonIgnore
    public Long getCacheWriteInputTokens() {
        return cacheWriteInputTokens;
    }

    /**
     * Gets the number of input tokens used.
     *
     * @return the number of tokens used for the input/prompt
     */
    public int getInputTokens() {
        return inputTokens != null ? inputTokens : 0;
    }

    /**
     * Gets the number of output tokens used.
     *
     * @return the number of tokens used for the output/generated response
     */
    public int getOutputTokens() {
        return outputTokens != null ? outputTokens : 0;
    }

    /**
     * Gets the total number of tokens used.
     *
     * @return the sum of input and output tokens
     */
    public int getTotalTokens() {
        return getInputTokens() + getOutputTokens();
    }

    /**
     * Gets the execution time.
     *
     * @return the execution time in seconds
     */
    public double getTime() {
        return time;
    }

    /**
     * Creates a new builder for ChatUsage.
     *
     * @return a new Builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder for creating ChatUsage instances.
     */
    public static class Builder {
        private Integer inputTokens;
        private Integer outputTokens;
        private double time;
        private Long reasoningTokens;
        private Long cachedInputTokens;
        private Long cacheWriteInputTokens;

        /**
         * @param reasoningTokens output tokens used for reasoning, or null if unreported
         * @return this builder instance
         */
        public Builder reasoningTokens(Long reasoningTokens) {
            this.reasoningTokens = reasoningTokens;
            return this;
        }

        /**
         * @param cachedInputTokens input tokens read from the prompt cache, or null if unreported
         * @return this builder instance
         */
        public Builder cachedInputTokens(Long cachedInputTokens) {
            this.cachedInputTokens = cachedInputTokens;
            return this;
        }

        /**
         * @param cacheWriteInputTokens input tokens written to the prompt cache, or null if unreported
         * @return this builder instance
         */
        public Builder cacheWriteInputTokens(Long cacheWriteInputTokens) {
            this.cacheWriteInputTokens = cacheWriteInputTokens;
            return this;
        }

        /**
         * Sets the number of input tokens.
         *
         * @param inputTokens the number of tokens used for the input/prompt
         * @return this builder instance
         */
        public Builder inputTokens(int inputTokens) {
            this.inputTokens = inputTokens;
            return this;
        }

        /**
         * Sets the number of output tokens.
         *
         * @param outputTokens the number of tokens used for the output/generated response
         * @return this builder instance
         */
        public Builder outputTokens(int outputTokens) {
            this.outputTokens = outputTokens;
            return this;
        }

        /**
         * Sets the execution time.
         *
         * @param time the execution time in seconds
         * @return this builder instance
         */
        public Builder time(double time) {
            this.time = time;
            return this;
        }

        /**
         * Builds a new ChatUsage instance with the set values.
         *
         * @return a new ChatUsage instance
         */
        public ChatUsage build() {
            return new ChatUsage(
                    inputTokens,
                    outputTokens,
                    time,
                    reasoningTokens,
                    cachedInputTokens,
                    cacheWriteInputTokens);
        }
    }
}
