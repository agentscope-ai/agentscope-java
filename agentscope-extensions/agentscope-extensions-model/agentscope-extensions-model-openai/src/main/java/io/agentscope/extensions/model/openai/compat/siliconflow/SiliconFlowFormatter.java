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
package io.agentscope.extensions.model.openai.compat.siliconflow;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import java.util.List;

/**
 * Compatibility formatter for SiliconFlow's OpenAI-compatible Chat Completions API.
 *
 * <p>Applies minimal, model-agnostic adaptations for heterogeneous hosted models:
 * <ul>
 *   <li>Omits tool definition {@code strict} flags to avoid HTTP 400 rejections.
 *   <li>Joins all non-empty assistant {@link ThinkingBlock}s with {@code "\n"} into {@code
 *       reasoning_content} without backfilling empty turns.
 *   <li>Maps {@code max_completion_tokens} to {@code max_tokens} when {@code max_tokens} is unset,
 *       and always omits {@code max_completion_tokens}.
 * </ul>
 */
public class SiliconFlowFormatter extends OpenAIChatFormatter {

    public SiliconFlowFormatter() {
        super();
    }

    @Override
    protected boolean supportsStrict() {
        return false;
    }

    @Override
    protected OpenAIMessage convertMessage(Msg msg, boolean hasMedia) {
        OpenAIMessage result = super.convertMessage(msg, hasMedia);
        if (result != null && msg != null && msg.getRole() == MsgRole.ASSISTANT) {
            List<String> thinking =
                    msg.getContentBlocks(ThinkingBlock.class).stream()
                            .map(ThinkingBlock::getThinking)
                            .filter(text -> text != null && !text.isEmpty())
                            .toList();
            if (!thinking.isEmpty()) {
                result.setReasoningContent(String.join("\n", thinking));
            }
        }
        return result;
    }

    @Override
    protected void applyMaxTokens(
            OpenAIRequest request, GenerateOptions options, GenerateOptions defaultOptions) {
        super.applyMaxTokens(request, options, defaultOptions);
        if (request.getMaxCompletionTokens() != null) {
            if (request.getMaxTokens() == null) {
                request.setMaxTokens(request.getMaxCompletionTokens());
            }
            request.setMaxCompletionTokens(null);
        }
    }
}
