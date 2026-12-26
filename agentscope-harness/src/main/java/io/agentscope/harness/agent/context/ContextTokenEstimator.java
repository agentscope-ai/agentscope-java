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

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.util.JsonUtils;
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
                        messages(input) + tools(input),
                        "mixed-text-wide-aware-media-2048-v2",
                        false);
            }

            @Override
            public long estimateMessages(ModelCallInput input) {
                return messages(input);
            }
        };
    }

    private static ModelCallInput messagesOnly(ModelCallInput input, List<Msg> messages) {
        return new ModelCallInput(messages, List.of(), input.options(), input.model());
    }

    private static long messages(ModelCallInput input) {
        long count = 0;
        for (var msg : input.messages()) {
            count += 12 + text(msg.getName());
            for (var block : msg.getContent()) count += block(block);
        }
        return count;
    }

    private static long tools(ModelCallInput input) {
        long count = 0;
        for (var tool : input.tools()) {
            count += 16 + text(JsonUtils.getJsonCodec().toJson(tool));
        }
        return count;
    }

    private static long text(String value) {
        if (value == null || value.isEmpty()) {
            return 0;
        }
        // #2985: CJK and other wide scripts cost close to one token per character on BPE
        // tokenizers, while Latin text averages ~2.5 characters per token. Counting every
        // script at 2.5 underestimated CJK-dominant content by ~2x, which silently prevented
        // compaction from ever firing until the provider rejected the request. Latin-heavy
        // strings keep the legacy estimate; mixed strings are charged per script.
        long wide = 0;
        long narrow = 0;
        for (int i = 0; i < value.length(); ) {
            int cp = value.codePointAt(i);
            i += Character.charCount(cp);
            if (isWideScript(cp)) {
                wide++;
            } else {
                narrow++;
            }
        }
        return (long) Math.ceil(wide + narrow / 2.5);
    }

    /** wcwidth-style wide-script classification (CJK, kana, hangul, fullwidth, emoji). */
    private static boolean isWideScript(int cp) {
        return cp >= 0x1100
                && (cp <= 0x115F
                        || (cp >= 0x2E80 && cp <= 0xA4CF)
                        || (cp >= 0xAC00 && cp <= 0xD7A3)
                        || (cp >= 0xF900 && cp <= 0xFAFF)
                        || (cp >= 0xFE30 && cp <= 0xFE4F)
                        || (cp >= 0xFF00 && cp <= 0xFF60)
                        || (cp >= 0xFFE0 && cp <= 0xFFE6)
                        || (cp >= 0x20000 && cp <= 0x3FFFD));
    }

    private static long block(ContentBlock block) {
        if (block instanceof TextBlock text) return text(text.getText());
        if (block instanceof ThinkingBlock thinking) return text(thinking.getThinking());
        if (block instanceof ToolUseBlock use) {
            return 12
                    + text(use.getId())
                    + text(use.getName())
                    + text(JsonUtils.resolveToolCallArgsJson(use));
        }
        if (block instanceof ToolResultBlock result) {
            long tokens = 12 + text(result.getId()) + text(result.getName());
            for (var output : result.getOutput()) tokens += block(output);
            return tokens;
        }
        // Explicitly approximate: media cost depends on provider, resolution and duration.
        return 2048;
    }
}
