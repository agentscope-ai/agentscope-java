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

final class ApproximateContextTokenEstimator implements ContextTokenEstimator {
    static final ContextTokenEstimator INSTANCE = new ApproximateContextTokenEstimator();

    private ApproximateContextTokenEstimator() {}

    @Override
    public Estimate estimate(ModelCallInput input) {
        long count = estimateMessages(input);
        for (var tool : input.tools()) {
            count += 16 + text(JsonUtils.getJsonCodec().toJson(tool));
        }
        return new Estimate(count, "mixed-text-2.5chars-media-2048-v1", false);
    }

    @Override
    public boolean supportsAdditiveMessageEstimates() {
        return true;
    }

    @Override
    public long estimateMessages(ModelCallInput input) {
        long count = 0;
        for (var msg : input.messages()) count += messageTokens(msg);
        return count;
    }

    static long messageTokens(Msg msg) {
        long count = 12 + text(msg.getName());
        for (var block : msg.getContent()) count += block(block);
        return count;
    }

    private static long text(String value) {
        return value == null ? 0 : (long) Math.ceil(value.length() / 2.5);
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
