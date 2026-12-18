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
package io.agentscope.extensions.model.gemini;

import com.google.genai.Client;
import com.google.genai.types.Content;
import com.google.genai.types.GenerateContentConfig;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.Part;
import com.google.genai.types.PrebuiltVoiceConfig;
import com.google.genai.types.SpeechConfig;
import com.google.genai.types.SpeechMetadata;
import com.google.genai.types.VoiceConfig;
import io.agentscope.core.model.tts.TTSModelBase;
import io.agentscope.core.model.tts.WavAudio;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.CompletableFuture;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Converts Gemini 24 kHz PCM into one playable WAV recording. */
public final class GeminiTTSModel extends TTSModelBase {
    interface Generate {
        CompletableFuture<GenerateContentResponse> call(
                String model, Content content, GenerateContentConfig config);
    }

    private final Generate generate;
    private final String model;
    private final String style;
    private final GenerateContentConfig config;

    /** Uses a caller-owned Google client. Set style to null for models without structured styles. */
    public GeminiTTSModel(Client client, String model, String voice, String style) {
        this(
                client.async.models::generateContent,
                model,
                voice,
                style,
                !client.vertexAI() && client.isDefaultApiVersion());
    }

    GeminiTTSModel(Generate generate, String model, String voice, String style) {
        this(generate, model, voice, style, true);
    }

    private GeminiTTSModel(
            Generate generate, String model, String voice, String style, boolean useBeta) {
        super(false, "audio/wav");
        this.generate = generate;
        this.model = model;
        this.style = style;
        if (style != null && !style.isBlank() && !model.startsWith("gemini-3.8-"))
            throw new IllegalArgumentException("Structured speech style requires Gemini 3.8");
        var builder = GenerateContentConfig.builder();
        // Leave Vertex and explicit client or environment versions untouched.
        if (useBeta) builder.httpOptions(HttpOptions.builder().apiVersion("v1beta"));
        config =
                builder.responseModalities("AUDIO")
                        .speechConfig(
                                SpeechConfig.builder()
                                        .voiceConfig(
                                                VoiceConfig.builder()
                                                        .prebuiltVoiceConfig(
                                                                PrebuiltVoiceConfig.builder()
                                                                        .voiceName(voice))))
                        .build();
    }

    @Override
    protected Flux<Frame> frames(String text) {
        var part = Part.builder().text(text);
        if (style != null && !style.isBlank())
            part.speechMetadata(SpeechMetadata.builder().style(style));
        Content input = Content.builder().role("user").parts(part).build();
        return Mono.fromFuture(() -> generate.call(model, input, config))
                .map(
                        response -> {
                            ByteArrayOutputStream pcm = new ByteArrayOutputStream();
                            byte[] wav = null;
                            for (Part p : response.parts()) {
                                if (p.inlineData().isEmpty()) continue;
                                var blob = p.inlineData().get();
                                byte[] bytes = blob.data().orElseThrow();
                                String[] fields =
                                        blob.mimeType()
                                                .orElse("audio/l16")
                                                .toLowerCase(java.util.Locale.ROOT)
                                                .split(";");
                                if (wav != null)
                                    throw new IllegalStateException("Multiple WAV recordings");
                                if (fields[0].equals("audio/wav") && pcm.size() == 0) {
                                    wav = bytes;
                                    continue;
                                }
                                if (!fields[0].equals("audio/l16")
                                        && !fields[0].equals("audio/pcm"))
                                    throw new IllegalStateException(
                                            "Unsupported Gemini audio format");
                                for (int i = 1; i < fields.length; i++) {
                                    String field = fields[i].trim();
                                    if (!field.equals("rate=24000")
                                            && !field.equals("codec=pcm")
                                            && !field.equals("channels=1"))
                                        throw new IllegalStateException("Expected 24 kHz mono PCM");
                                }
                                pcm.writeBytes(bytes);
                            }
                            if (wav != null) return new Frame(wav, true, null);
                            if (pcm.size() == 0)
                                throw new IllegalStateException("Gemini returned no audio");
                            return new Frame(WavAudio.mono16(pcm.toByteArray(), 24000), true, null);
                        })
                .flux();
    }
}
