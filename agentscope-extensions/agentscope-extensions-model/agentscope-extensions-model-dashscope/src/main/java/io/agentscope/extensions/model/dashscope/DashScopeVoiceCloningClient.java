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

import io.agentscope.core.model.tts.VoiceCloningClientBase;
import io.agentscope.core.model.tts.VoiceCloningError;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import reactor.core.publisher.Mono;

/** Enrolls audio bytes for Qwen, or a public recording URL for CosyVoice. */
public final class DashScopeVoiceCloningClient extends VoiceCloningClientBase {
    private final String target;

    public DashScopeVoiceCloningClient(String apiKey, String target) {
        this("https://dashscope.aliyuncs.com/api/v1", apiKey, target);
    }

    public DashScopeVoiceCloningClient(String baseUrl, String apiKey, String target) {
        super(baseUrl, apiKey);
        this.target = target;
    }

    @Override
    protected Mono<String> enroll(byte[] audio, String url, Options options) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("target_model", target);
        String model = "voice-enrollment";
        if (target.startsWith("cosyvoice-")) {
            if (url == null) throw new VoiceCloningError("CosyVoice needs a recording URL");
            input.put("url", url);
        } else if (target.startsWith("qwen")) {
            if (audio == null) throw new VoiceCloningError("Qwen needs audio bytes");
            String data =
                    "data:"
                            + mediaType(options)
                            + ";base64,"
                            + Base64.getEncoder().encodeToString(audio);
            if (target.startsWith("qwen-audio-")) input.put("audio", data);
            else {
                model = "qwen-voice-enrollment";
                input.put("audio", Map.of("data", data));
            }
        } else throw new VoiceCloningError("Unsupported DashScope target");
        boolean qwen = model.equals("qwen-voice-enrollment");
        input.put("action", qwen ? "create" : "create_voice");
        input.put(qwen ? "preferred_name" : "prefix", options.name());
        return json("/services/audio/tts/customization", Map.of("model", model, "input", input))
                .map(
                        result -> {
                            var output = result.path("output");
                            for (String field : new String[] {"voice", "voice_id", "voice_name"}) {
                                if (output.path(field).isTextual())
                                    return output.get(field).textValue();
                            }
                            throw new VoiceCloningError("Missing DashScope voice ID");
                        });
    }
}
