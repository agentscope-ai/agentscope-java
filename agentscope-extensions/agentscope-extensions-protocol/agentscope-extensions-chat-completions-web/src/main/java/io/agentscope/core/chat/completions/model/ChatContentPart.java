/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * You may not use this file except in compliance with the License.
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
package io.agentscope.core.chat.completions.model;

/**
 * One part of a chat message whose {@code content} uses the array form of the OpenAI Chat
 * Completions API.
 *
 * <p>Only the part types that map onto AgentScope content blocks are accepted:
 *
 * <pre>{@code
 * {"type": "text", "text": "What is in this image?"}
 * {"type": "image_url", "image_url": {"url": "https://example.com/cat.png"}}
 * {"type": "image_url", "image_url": {"url": "data:image/png;base64,iVBORw0KGgo..."}}
 * }</pre>
 *
 * @see ChatMessage#getContentParts()
 */
public sealed interface ChatContentPart
        permits ChatContentPart.Text, ChatContentPart.RemoteImage, ChatContentPart.InlineImage {

    /**
     * A text part.
     *
     * @param text the text of the part
     */
    record Text(String text) implements ChatContentPart {}

    /**
     * An image referenced by an {@code http} or {@code https} URL.
     *
     * @param url the image URL
     */
    record RemoteImage(String url) implements ChatContentPart {}

    /**
     * An image embedded as a base64 {@code data:} URL.
     *
     * @param mediaType the media type declared by the data URL, such as {@code image/png}
     * @param data the base64-encoded image bytes
     */
    record InlineImage(String mediaType, String data) implements ChatContentPart {}
}
