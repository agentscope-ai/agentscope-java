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

import com.fasterxml.jackson.annotation.JsonTypeName;
import io.agentscope.core.event.CustomEvent;
import java.util.Map;

/** A content-free TTS failure. Serializes on the existing CUSTOM notification channel. */
@JsonTypeName("CUSTOM")
public final class TTSSynthesisFailedEvent extends CustomEvent {
    /** Correlates a failed synthesis attempt without exposing text or provider errors. */
    public TTSSynthesisFailedEvent(String replyId, String textBlockId, String blockId) {
        super(
                "tts.failed",
                Map.of("replyId", replyId, "textBlockId", textBlockId, "blockId", blockId));
    }
}
