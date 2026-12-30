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
package io.agentscope.core.classifier;

import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.URLSource;
import java.net.URI;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Named questions about shared text, JSON or multimodal input and per-call provider options.
 *
 * <p>Maps are shallow snapshots. Callers must not mutate nested state or option values during
 * classification.
 */
public final class ClassifierRequest {

    private final Input state;
    private final Map<String, ClassifierQuestion> questions;
    private final Map<String, Object> options;

    /** Creates a request with named questions and per-call options. */
    public ClassifierRequest(
            Input state,
            Map<String, ? extends ClassifierQuestion> questions,
            Map<String, ?> options) {
        this.state = Objects.requireNonNull(state, "state");
        this.questions = snapshot(questions, "questions", "question name");
        if (this.questions.isEmpty()) {
            throw new IllegalArgumentException("questions must not be empty");
        }
        this.questions.forEach(
                (name, question) -> {
                    if (name.isBlank()) {
                        throw new IllegalArgumentException("question names must not be blank");
                    }
                    Objects.requireNonNull(question, "question");
                });
        this.options = snapshot(options, "options", "option name");
    }

    /** Creates a request without per-call options. */
    public ClassifierRequest(Input state, Map<String, ? extends ClassifierQuestion> questions) {
        this(state, questions, Map.of());
    }

    /** Returns the shared input. */
    public Input state() {
        return state;
    }

    /** Returns the unmodifiable map of questions keyed by name. */
    public Map<String, ClassifierQuestion> questions() {
        return questions;
    }

    /** Returns the unmodifiable map of per-call options. */
    public Map<String, Object> options() {
        return options;
    }

    /** {@inheritDoc} */
    @Override
    public boolean equals(Object other) {
        return other instanceof ClassifierRequest request
                && state.equals(request.state)
                && questions.equals(request.questions)
                && options.equals(request.options);
    }

    /** {@inheritDoc} */
    @Override
    public int hashCode() {
        int hash = state.hashCode();
        hash = 31 * hash + questions.hashCode();
        return 31 * hash + options.hashCode();
    }

    /** {@inheritDoc} */
    @Override
    public String toString() {
        return "ClassifierRequest[state="
                + state
                + ", questions="
                + questions
                + ", options="
                + options
                + "]";
    }

    /** Evidence shared by every question. Future versions may add input variants. */
    public sealed interface Input permits Text, Json, Content {}

    /** Ordered text and image blocks. Providers may impose further image format restrictions. */
    public record Content(List<ContentBlock> blocks) implements Input {
        /** Creates ordered text and image content. */
        public Content {
            blocks = List.copyOf(Objects.requireNonNull(blocks, "blocks"));
            if (blocks.isEmpty()) {
                throw new IllegalArgumentException("blocks must not be empty");
            }
            for (ContentBlock block : blocks) {
                if (!(block instanceof TextBlock)
                        && !(block instanceof DataBlock data && isImage(data))) {
                    throw new IllegalArgumentException(
                            "blocks must be text or image data (Base64 or HTTP(S) without"
                                    + " userinfo)");
                }
            }
        }

        private static boolean isImage(DataBlock data) {
            if (data.getSource() instanceof Base64Source inline) {
                return imageType(inline.getMediaType()) && !inline.getData().isBlank();
            }
            if (data.getSource() instanceof URLSource url) {
                try {
                    URI uri = URI.create(url.getUrl());
                    return ("https".equalsIgnoreCase(uri.getScheme())
                                    || "http".equalsIgnoreCase(uri.getScheme()))
                            && uri.getHost() != null
                            && uri.getRawUserInfo() == null
                            && (url.getMimeType() == null || imageType(url.getMimeType()));
                } catch (IllegalArgumentException e) {
                    return false;
                }
            }
            return false;
        }

        private static boolean imageType(String mime) {
            if (mime.length() <= 6
                    || !"image/".equals(mime.substring(0, 6).toLowerCase(Locale.ROOT))) {
                return false;
            }
            for (int i = 6; i < mime.length(); i++) {
                if (!isMimeTokenChar(mime.charAt(i))) {
                    return false;
                }
            }
            return true;
        }

        private static boolean isMimeTokenChar(char c) {
            return (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || "!#$%&'+-._^`|~".indexOf(c) >= 0;
        }
    }

    /** Plain text, for example the latest user message. */
    public record Text(String value) implements Input {
        /** Creates a text input. */
        public Text {
            Objects.requireNonNull(value, "value");
        }
    }

    /** A JSON object, for example a structured conversation history. */
    public record Json(Map<String, ?> value) implements Input {
        /** Creates a JSON input, preserving explicit null field values. */
        public Json {
            value = snapshot(value, "value", "field name");
        }
    }

    private static <T> Map<String, T> snapshot(
            Map<String, ? extends T> source, String parameter, String keyParameter) {
        var copy = new LinkedHashMap<String, T>(Objects.requireNonNull(source, parameter));
        copy.keySet().forEach(key -> Objects.requireNonNull(key, keyParameter));
        return Collections.unmodifiableMap(copy);
    }
}
