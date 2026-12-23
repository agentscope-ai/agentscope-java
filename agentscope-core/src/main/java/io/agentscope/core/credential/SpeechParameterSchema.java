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
package io.agentscope.core.credential;

import java.util.LinkedHashMap;
import java.util.Map;

/** Applies catalog overrides only to parameters defined by the speech model family. */
final class SpeechParameterSchema {
    private SpeechParameterSchema() {}

    static Map<String, Object> tts(TTSModelCard card) {
        var fields = new LinkedHashMap<String, Map<String, Object>>();
        fields.put(
                "voice",
                card.voices().isEmpty()
                        ? Map.of("type", "string")
                        : Map.of(
                                "type",
                                "string",
                                "enum",
                                card.voices(),
                                "default",
                                card.voices().get(0)));
        String name = card.name();
        if (name.startsWith("gemini-")) fields.put("style", Map.of("type", "string"));
        else if (name.startsWith("tts-") || name.startsWith("gpt-"))
            fields.put("instructions", Map.of("type", "string"));
        else if (name.startsWith("speech-")) {
            fields.put("speed", Map.of("type", "number"));
            fields.put("volume", Map.of("type", "number"));
            for (String key : new String[] {"pitch", "sample_rate", "bitrate", "channel"})
                fields.put(key, Map.of("type", "integer"));
            fields.put("language_boost", Map.of("type", "string"));
        }
        return schema(fields, card.parameterOverrides());
    }

    static Map<String, Object> asr(ASRModelCard card) {
        var fields = new LinkedHashMap<String, Map<String, Object>>();
        if (card.name().startsWith("qwen-")) {
            fields.put(
                    "language_hints", Map.of("type", "array", "items", Map.of("type", "string")));
            fields.put("keep_dialect", Map.of("type", "boolean"));
            if (card.realtime()) {
                fields.put(
                        "vad_model",
                        Map.of(
                                "type",
                                "string",
                                "enum",
                                java.util.List.of("near_meeting_16k", "far_field_meeting_16k")));
                fields.put("vocabulary_id", Map.of("type", "string"));
                fields.put("semantic_punctuation_enabled", Map.of("type", "boolean"));
            } else {
                fields.put("speaker_diarization_enabled", Map.of("type", "boolean"));
            }
            fields.put(
                    "vocabulary",
                    Map.of("type", "object", "additionalProperties", Map.of("type", "integer")));
            fields.put("sample_rate", Map.of("type", "integer"));
        } else if (card.name().startsWith("gpt-")) {
            fields.put("language", Map.of("type", "string"));
            fields.put("prompt", Map.of("type", "string"));
        }
        return schema(fields, card.parameterOverrides());
    }

    private static Map<String, Object> schema(
            Map<String, Map<String, Object>> fields, Map<String, Object> overrides) {
        overrides.forEach(
                (name, value) -> {
                    if (!fields.containsKey(name) || !(value instanceof Map<?, ?> override)) return;
                    if (Boolean.TRUE.equals(override.get("hidden"))) {
                        fields.remove(name);
                        return;
                    }
                    var merged = new LinkedHashMap<>(fields.get(name));
                    override.forEach(
                            (key, item) -> {
                                if (key instanceof String k && !k.equals("hidden") && item != null)
                                    merged.put(k, item);
                            });
                    fields.put(name, Map.copyOf(merged));
                });
        return Map.of("type", "object", "properties", Map.copyOf(fields));
    }
}
