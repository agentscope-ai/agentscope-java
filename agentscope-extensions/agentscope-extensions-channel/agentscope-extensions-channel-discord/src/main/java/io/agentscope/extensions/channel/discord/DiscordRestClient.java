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
package io.agentscope.extensions.channel.discord;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Minimal Discord REST v10 client for gateway discovery, DMs, and message attachments. */
final class DiscordRestClient {
    static final int MAX_ATTACHMENT_BYTES = 25 * 1024 * 1024;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_RATE_LIMIT_RETRIES = 3;
    private final DiscordChannelProperties properties;
    private final Supplier<String> token;
    private final HttpClient client;

    DiscordRestClient(DiscordChannelProperties properties, Supplier<String> token) {
        this(properties, token, HttpClient.newBuilder().connectTimeout(REQUEST_TIMEOUT).build());
    }

    DiscordRestClient(
            DiscordChannelProperties properties, Supplier<String> token, HttpClient client) {
        this.properties = properties;
        this.token = token;
        this.client = client;
    }

    HttpClient httpClient() {
        return client;
    }

    Mono<String> discoverGateway() {
        return Mono.defer(() -> exchange(apiRequest("/gateway/bot").GET().build(), 0))
                .map(
                        result -> {
                            if (result.path("shards").asInt(1) > 1) {
                                throw new IllegalStateException(
                                        "Discord multi-shard coordination is not supported");
                            }
                            return requiredId(result, "url");
                        });
    }

    Mono<String> openDirectChannel(String userId) {
        return postJson("/users/@me/channels", Map.of("recipient_id", userId))
                .map(result -> requiredId(result, "id"));
    }

    Mono<String> sendText(String channelId, String text) {
        ObjectNode payload = JSON.createObjectNode().put("content", text);
        payload.putObject("allowed_mentions").putArray("parse");
        return postJson("/channels/" + channelId + "/messages", payload)
                .map(result -> requiredId(result, "id"));
    }

    Mono<String> sendFile(String channelId, String name, String mediaType, byte[] data) {
        return Mono.defer(
                () -> {
                    if (data.length > MAX_ATTACHMENT_BYTES) {
                        return Mono.error(
                                new IllegalArgumentException("Discord attachment too large"));
                    }
                    String filename = cleanFilename(name);
                    String type = cleanMediaType(mediaType);
                    String boundary = "agentscope-" + UUID.randomUUID();
                    ObjectNode payload = JSON.createObjectNode();
                    payload.putObject("allowed_mentions").putArray("parse");
                    payload.putArray("attachments")
                            .addObject()
                            .put("id", 0)
                            .put("filename", filename);
                    String prefix =
                            "--"
                                    + boundary
                                    + "\r\n"
                                    + "Content-Disposition: form-data; name=\"payload_json\"\r\n"
                                    + "Content-Type: application/json\r\n\r\n"
                                    + payload
                                    + "\r\n--"
                                    + boundary
                                    + "\r\n"
                                    + "Content-Disposition: form-data; name=\"files[0]\";"
                                    + " filename=\""
                                    + filename
                                    + "\"\r\n"
                                    + "Content-Type: "
                                    + type
                                    + "\r\n\r\n";
                    HttpRequest.BodyPublisher body =
                            HttpRequest.BodyPublishers.concat(
                                    HttpRequest.BodyPublishers.ofString(
                                            prefix, StandardCharsets.UTF_8),
                                    HttpRequest.BodyPublishers.ofByteArray(data),
                                    HttpRequest.BodyPublishers.ofString(
                                            "\r\n--" + boundary + "--\r\n",
                                            StandardCharsets.UTF_8));
                    HttpRequest request =
                            apiRequest("/channels/" + channelId + "/messages")
                                    .header(
                                            "Content-Type",
                                            "multipart/form-data; boundary=" + boundary)
                                    .POST(body)
                                    .build();
                    return exchange(request, 0).map(result -> requiredId(result, "id"));
                });
    }

    /** Signed CDN attachment URLs are fetched without the bot's REST Authorization header. */
    Mono<byte[]> download(String url) {
        return Mono.defer(
                        () -> {
                            URI uri = URI.create(url);
                            if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                                    || uri.getHost() == null) {
                                return Mono.error(
                                        new IllegalArgumentException("Invalid attachment URL"));
                            }
                            HttpRequest request =
                                    HttpRequest.newBuilder(uri)
                                            .timeout(REQUEST_TIMEOUT)
                                            .GET()
                                            .build();
                            return Mono.fromFuture(
                                            client.sendAsync(
                                                    request,
                                                    HttpResponse.BodyHandlers.ofInputStream()))
                                    .flatMap(
                                            response ->
                                                    Mono.using(
                                                            response::body,
                                                            body ->
                                                                    Mono.fromCallable(
                                                                                    () ->
                                                                                            readAttachment(
                                                                                                    response,
                                                                                                    body))
                                                                            .subscribeOn(
                                                                                    Schedulers
                                                                                            .boundedElastic()),
                                                            DiscordRestClient::closeBody));
                        })
                .timeout(REQUEST_TIMEOUT);
    }

    private static byte[] readAttachment(HttpResponse<?> response, InputStream body)
            throws IOException {
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException(
                    "Discord attachment download failed: HTTP " + response.statusCode());
        }
        if (response.headers().firstValueAsLong("Content-Length").orElse(0)
                > MAX_ATTACHMENT_BYTES) {
            throw new IOException("Discord attachment too large");
        }
        byte[] bytes = body.readNBytes(MAX_ATTACHMENT_BYTES + 1);
        if (bytes.length > MAX_ATTACHMENT_BYTES) {
            throw new IOException("Discord attachment too large");
        }
        return bytes;
    }

    private static void closeBody(InputStream body) {
        try {
            body.close();
        } catch (IOException ignored) {
            // Best-effort release of the response stream.
        }
    }

    private Mono<JsonNode> postJson(String path, Object payload) {
        return Mono.defer(
                () ->
                        exchange(
                                apiRequest(path)
                                        .header("Content-Type", "application/json")
                                        .POST(
                                                HttpRequest.BodyPublishers.ofString(
                                                        JSON.valueToTree(payload).toString()))
                                        .build(),
                                0));
    }

    private HttpRequest.Builder apiRequest(String path) {
        return HttpRequest.newBuilder(URI.create(properties.apiBase() + path))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bot " + token.get());
    }

    private Mono<JsonNode> exchange(HttpRequest request, int retries) {
        return Mono.fromFuture(
                        () -> client.sendAsync(request, HttpResponse.BodyHandlers.ofString()))
                .flatMap(
                        response -> {
                            int status = response.statusCode();
                            if (status == 429 && retries < MAX_RATE_LIMIT_RETRIES) {
                                return Mono.fromCallable(() -> JSON.readTree(response.body()))
                                        .flatMap(
                                                body -> {
                                                    double seconds =
                                                            body.path("retry_after").asDouble(-1);
                                                    if (!Double.isFinite(seconds) || seconds < 0) {
                                                        return Mono.error(
                                                                new RestException(status));
                                                    }
                                                    long delayMs =
                                                            Math.max(
                                                                    1,
                                                                    (long)
                                                                            Math.ceil(
                                                                                    seconds
                                                                                            * 1000));
                                                    return Mono.delay(Duration.ofMillis(delayMs))
                                                            .then(
                                                                    Mono.defer(
                                                                            () ->
                                                                                    exchange(
                                                                                            request,
                                                                                            retries
                                                                                                    + 1)));
                                                });
                            }
                            if (status < 200 || status >= 300) {
                                return Mono.error(new RestException(status));
                            }
                            return Mono.fromCallable(() -> JSON.readTree(response.body()));
                        });
    }

    private static String requiredId(JsonNode json, String key) {
        String value = json.path(key).asText(null);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Discord REST response missing " + key);
        }
        return value;
    }

    private static String cleanFilename(String filename) {
        if (filename == null || filename.isBlank()) {
            return "attachment";
        }
        String clean = filename.replaceAll("[\\\\/\"\\p{Cc}]", "_");
        return clean.isBlank() ? "attachment" : clean;
    }

    private static String cleanMediaType(String mediaType) {
        if (mediaType == null
                || !mediaType.matches("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+")) {
            return "application/octet-stream";
        }
        return mediaType;
    }

    static final class RestException extends RuntimeException {
        private final int status;

        RestException(int status) {
            super("Discord REST request failed: HTTP " + status);
            this.status = status;
        }

        int status() {
            return status;
        }
    }
}
