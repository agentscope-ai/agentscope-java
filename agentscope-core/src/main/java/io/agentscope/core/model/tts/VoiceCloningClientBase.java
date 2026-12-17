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
package io.agentscope.core.model.tts;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.util.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

/** Shared validation and non-retrying requests for speaker enrollment. */
public abstract class VoiceCloningClientBase implements VoiceCloningClient {
    private final String baseUrl;
    private final String key;

    protected VoiceCloningClientBase(String baseUrl, String key) {
        this.baseUrl = baseUrl.replaceFirst("/+$", "");
        this.key = key;
    }

    @Override
    public final Mono<String> createVoice(byte[] audio, String url, Options options) {
        return Mono.defer(
                        () -> {
                            if ((audio == null) == (url == null)
                                    || audio != null && audio.length == 0
                                    || url != null && url.isBlank())
                                throw new VoiceCloningError(
                                        "Supply exactly one non-empty audio source");
                            if (options == null
                                    || options.name() == null
                                    || options.name().isBlank())
                                throw new VoiceCloningError("Voice name or prefix required");
                            if (audio != null) mediaType(options);
                            return enroll(audio, url, options);
                        })
                .filter(id -> !id.isBlank())
                .switchIfEmpty(Mono.error(new VoiceCloningError("Missing voice ID")))
                .onErrorMap(
                        e -> !(e instanceof VoiceCloningError),
                        e -> new VoiceCloningError("Voice enrollment failed", e));
    }

    protected abstract Mono<String> enroll(byte[] audio, String url, Options options);

    protected static String mediaType(Options options) {
        return switch (options.format().toLowerCase(Locale.ROOT)) {
            case "mp3" -> "audio/mpeg";
            case "wav" -> "audio/wav";
            case "m4a" -> "audio/mp4";
            default -> throw new VoiceCloningError("Unsupported recording format");
        };
    }

    protected final Mono<JsonNode> json(String path, Object body) {
        return post(
                path,
                "application/json",
                JsonUtils.getJsonCodec().toJson(body).getBytes(StandardCharsets.UTF_8));
    }

    protected final Mono<JsonNode> upload(
            String path,
            Map<String, String> fields,
            String fileField,
            byte[] audio,
            Options options) {
        String boundary = UUID.randomUUID().toString();
        StringBuilder prefix = new StringBuilder();
        fields.forEach(
                (name, value) ->
                        prefix.append("--")
                                .append(boundary)
                                .append("\r\nContent-Disposition: form-data; name=\"")
                                .append(name)
                                .append("\"\r\n\r\n")
                                .append(value)
                                .append("\r\n"));
        prefix.append("--")
                .append(boundary)
                .append("\r\nContent-Disposition: form-data; name=\"")
                .append(fileField)
                .append("\"; filename=\"sample.")
                .append(options.format())
                .append("\"\r\nContent-Type: ")
                .append(mediaType(options))
                .append("\r\n\r\n");
        return post(
                path,
                "multipart/form-data; boundary=" + boundary,
                prefix.toString().getBytes(StandardCharsets.UTF_8),
                audio,
                ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
    }

    private Mono<JsonNode> post(String path, String type, byte[]... parts) {
        return HttpClient.create()
                .disableRetry(true)
                .responseTimeout(Duration.ofSeconds(90))
                .headers(h -> h.set("Authorization", "Bearer " + key).set("Content-Type", type))
                .post()
                .uri(baseUrl + path)
                .send((request, out) -> out.sendByteArray(Flux.fromArray(parts)))
                .responseSingle(
                        (response, content) -> {
                            int status = response.status().code();
                            if (status < 200 || status >= 300)
                                return Mono.error(
                                        new VoiceCloningError("Voice enrollment HTTP " + status));
                            return content.asString(StandardCharsets.UTF_8)
                                    .map(
                                            raw ->
                                                    JsonUtils.getJsonCodec()
                                                            .fromJson(raw, JsonNode.class));
                        })
                .switchIfEmpty(Mono.error(new VoiceCloningError("Empty enrollment response")));
    }
}
