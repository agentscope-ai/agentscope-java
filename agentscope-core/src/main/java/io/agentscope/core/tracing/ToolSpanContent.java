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
package io.agentscope.core.tracing;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.util.JsonUtils;
import io.opentelemetry.api.trace.Span;
import java.util.Map;

/** Projects tool output without attachments, execution details or message metadata. */
final class ToolSpanContent {
    static final int MAX_CHARS = 16_384;

    private ToolSpanContent() {}

    static Map<String, String> part(ContentBlock block) {
        if (block instanceof TextBlock text && text.getText() != null) {
            return Map.of("type", "text", "text", text.getText());
        }
        return Map.of("type", block.getClass().getSimpleName());
    }

    static void setJson(Span span, String key, Object payload) {
        try {
            String json = JsonUtils.getJsonCodec().toJson(payload);
            // Omit oversized payloads instead of exporting invalid JSON fragments.
            if (json != null && json.length() <= MAX_CHARS) {
                span.setAttribute(key, json);
            }
        } catch (RuntimeException ignored) {
            // User-supplied arguments or codecs must never break tool execution.
        }
    }
}
