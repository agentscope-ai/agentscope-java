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
package io.agentscope.core.model.asr;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.model.transport.HttpTransportException;
import io.agentscope.core.util.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.regex.Pattern;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

/** Common batch input validation and asynchronous HTTP handling for ASR providers. */
public abstract class ASRModelBase implements ASRModel {
    private static final Pattern FILENAME = Pattern.compile("[^\\p{Cntrl}\"/\\\\]+\\.[a-zA-Z0-9]+");
    private final String endpoint;
    private final String apiKey;
    protected final String model;

    /** Configures the full transcription endpoint and model identity. */
    protected ASRModelBase(String endpoint, String apiKey, String model) {
        this.endpoint = Objects.requireNonNull(endpoint);
        this.apiKey = Objects.requireNonNull(apiKey);
        this.model = Objects.requireNonNull(model);
    }

    @Override
    public final Mono<ASRResponse> transcribe(byte[] audio, String filename) {
        return Mono.defer(
                () -> {
                    if (audio == null || audio.length == 0) {
                        return Mono.error(new IllegalArgumentException("Audio must not be empty"));
                    }
                    if (filename == null || !FILENAME.matcher(filename).matches()) {
                        return Mono.error(
                                new IllegalArgumentException(
                                        "Expected a filename with an audio extension"));
                    }
                    return transcribeBatch(audio, filename);
                });
    }

    /** Builds the provider request for a validated recording. */
    protected abstract Mono<ASRResponse> transcribeBatch(byte[] audio, String filename);

    /** Posts a batch request and decodes its JSON envelope. */
    protected final Mono<JsonNode> post(String contentType, byte[]... parts) {
        return HttpClient.create()
                .disableRetry(true)
                .responseTimeout(Duration.ofSeconds(120))
                .headers(
                        headers ->
                                headers.set("Authorization", "Bearer " + apiKey)
                                        .set("Content-Type", contentType))
                .post()
                .uri(endpoint)
                .send((request, out) -> out.sendByteArray(Flux.fromArray(parts)))
                .responseSingle(
                        (response, bytes) ->
                                bytes.asString(StandardCharsets.UTF_8)
                                        .defaultIfEmpty("")
                                        .map(body -> decode(response.status().code(), body)));
    }

    private static JsonNode decode(int status, String body) {
        if (status < 200 || status >= 300) {
            throw new HttpTransportException("ASR request failed", status, body);
        }
        if (body.isBlank()) {
            throw new IllegalStateException("Empty ASR response");
        }
        JsonNode json = JsonUtils.getJsonCodec().fromJson(body, JsonNode.class);
        if (json == null || !json.isObject() || json.hasNonNull("error")) {
            throw new IllegalStateException("Invalid ASR response");
        }
        return json;
    }

    /** Decodes optional token and duration metrics without fabricating zero counts. */
    protected static ASRUsage usage(JsonNode usage) {
        if (!usage.isObject()) return null;
        JsonNode output = usage.path("output_tokens");
        if (!output.isNumber()) output = usage.path("output_tokens_details").path("text_tokens");
        return new ASRUsage(
                count(usage.path("input_tokens")),
                count(output),
                count(usage.path("total_tokens")),
                usage.path("seconds").isNumber() ? usage.path("seconds").doubleValue() : null);
    }

    private static Long count(JsonNode value) {
        return value.isIntegralNumber() ? value.longValue() : null;
    }
}
