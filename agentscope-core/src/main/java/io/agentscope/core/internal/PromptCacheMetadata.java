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
package io.agentscope.core.internal;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.model.GenerateOptions;
import java.util.List;
import java.util.Map;

/** Internal prompt-caching metadata protocol shared between Harness and model extensions. */
public final class PromptCacheMetadata {

    /** Marks a request-only projection placed after durable conversation history. */
    public static final String CACHE_CONTROL_PROJECTION = "_cache_control_projection";

    private PromptCacheMetadata() {}

    public static Boolean directive(Msg msg) {
        Map<String, Object> metadata = msg == null ? null : msg.getMetadata();
        if (metadata == null) {
            return null;
        }
        Object directive = metadata.get(MessageMetadataKeys.CACHE_CONTROL);
        return directive instanceof Boolean value ? value : null;
    }

    public static boolean hasConversationCacheControl(List<Msg> messages, GenerateOptions options) {
        return (options != null && Boolean.TRUE.equals(options.getCacheControl()))
                || (messages != null
                        && messages.stream()
                                .anyMatch(
                                        msg ->
                                                msg != null
                                                        && msg.getRole() != MsgRole.SYSTEM
                                                        && Boolean.TRUE.equals(directive(msg))));
    }

    public static Boolean projectionDirective(Msg msg, boolean preserveBoundaries) {
        Map<String, Object> metadata = msg == null ? null : msg.getMetadata();
        if (!preserveBoundaries
                || metadata == null
                || !Boolean.TRUE.equals(metadata.get(CACHE_CONTROL_PROJECTION))) {
            return null;
        }
        Boolean directive = directive(msg);
        return directive == null ? Boolean.FALSE : directive;
    }

    public static boolean isThinkingOnly(List<ContentBlock> blocks) {
        return blocks != null
                && blocks.stream().anyMatch(ThinkingBlock.class::isInstance)
                && blocks.stream()
                        .allMatch(
                                block ->
                                        block instanceof ThinkingBlock
                                                || (block instanceof TextBlock text
                                                        && (text.getText() == null
                                                                || text.getText().isEmpty())));
    }
}
