/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.spring.boot.agui.mvc;

import io.agentscope.core.agui.event.AguiEvent;
import java.util.Objects;

/** Marks an AG-UI event whose JSON is streamed into the SSE response instead of pre-serialized. */
final class RawSseJson {

    private final AguiEvent event;

    RawSseJson(AguiEvent event) {
        this.event = Objects.requireNonNull(event, "event cannot be null");
    }

    AguiEvent event() {
        return event;
    }

    /**
     * Deliberately fails if a generic bean-introspection JSON converter serializes this marker:
     * the wrapper shape is not the AG-UI wire format. A throwing getter works across Jackson
     * versions without version-specific annotations.
     */
    public AguiEvent getEvent() {
        throw new UnsupportedOperationException(
                "RawSseJson is internal to AG-UI SSE streaming and requires"
                        + " RawSseJsonHttpMessageConverter");
    }
}
