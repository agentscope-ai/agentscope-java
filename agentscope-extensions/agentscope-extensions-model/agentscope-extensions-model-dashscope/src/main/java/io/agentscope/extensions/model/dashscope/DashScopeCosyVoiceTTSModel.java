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
package io.agentscope.extensions.model.dashscope;

import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportFactory;
import java.util.Map;

/** DashScope CosyVoice v3 and v3.5 synthesis with MP3 output. */
public final class DashScopeCosyVoiceTTSModel extends DashScopeTTSModel {
    /** Configures the CosyVoice model and voice for a regional DashScope API v1 base URL. */
    public DashScopeCosyVoiceTTSModel(
            String baseUrl, String apiKey, String model, String voice, boolean stream) {
        this(baseUrl, apiKey, model, voice, stream, HttpTransportFactory.getDefault());
    }

    /** Uses a caller-managed HTTP transport. */
    public DashScopeCosyVoiceTTSModel(
            String baseUrl,
            String apiKey,
            String model,
            String voice,
            boolean stream,
            HttpTransport transport) {
        super(
                baseUrl,
                apiKey,
                model,
                voice,
                stream,
                transport,
                "/services/audio/tts/SpeechSynthesizer",
                "audio/mpeg");
    }

    @Override
    Map<String, Object> input(String text) {
        var input = new java.util.HashMap<>(super.input(text));
        input.put("format", "mp3");
        return input;
    }
}
