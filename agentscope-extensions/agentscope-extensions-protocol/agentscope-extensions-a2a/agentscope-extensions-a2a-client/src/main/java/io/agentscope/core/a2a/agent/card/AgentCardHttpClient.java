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

package io.agentscope.core.a2a.agent.card;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.a2aproject.sdk.client.http.A2AHttpClient;
import org.a2aproject.sdk.client.http.A2AHttpClientConfiguration;
import org.a2aproject.sdk.client.http.A2AHttpClientFactory;
import org.a2aproject.sdk.client.http.A2AHttpHeaders;
import org.a2aproject.sdk.client.http.A2AHttpResponse;
import org.a2aproject.sdk.client.http.ServerSentEvent;
import org.a2aproject.sdk.compat03.json.JsonUtil_v0_3;
import org.a2aproject.sdk.compat03.spec.AgentCard_v0_3;
import org.a2aproject.sdk.spec.A2AClientJSONError;
import org.a2aproject.sdk.spec.AgentInterface;

/**
 * Adapts 0.3 discovery responses before SDK decoding. The SDK handles URLs, redirects, authentication
 * headers and 404 fallback, but its 1.0 decoder discards the endpoint fields of 0.3 cards.
 */
final class AgentCardHttpClient implements A2AHttpClient {

    private final A2AHttpClient delegate =
            A2AHttpClientFactory.create(A2AHttpClientConfiguration.DEFAULT);

    private record CardResponse(int status, boolean success, String body, A2AHttpHeaders headers)
            implements A2AHttpResponse {}

    private static String normalizeCard(String body) {
        try {
            var json = JsonUtil_v0_3.OBJECT_MAPPER;
            JsonObject card = json.fromJson(body, JsonObject.class);
            if (!card.has("url")
                    || card.has("supportedInterfaces")
                    || card.has("supported_interfaces")) {
                return body;
            }
            // Only a complete 0.3 card can use the legacy defaults for version and transport.
            AgentCard_v0_3 legacy = json.fromJson(card, AgentCard_v0_3.class);
            String version = legacy.protocolVersion();
            if (!version.matches("0\\.3(?:\\.[0-9]+)?") || legacy.url().isBlank()) {
                throw new IllegalArgumentException(
                        "Expected a 0.3 agent card with a non-empty URL");
            }
            var endpoints = new LinkedHashSet<AgentInterface>();
            endpoints.add(
                    new AgentInterface(legacy.preferredTransport(), legacy.url(), null, version));
            if (legacy.additionalInterfaces() != null) {
                for (var other : legacy.additionalInterfaces()) {
                    endpoints.add(
                            new AgentInterface(other.transport(), other.url(), null, version));
                }
            }
            card.add("supportedInterfaces", json.toJsonTree(endpoints));
            if (legacy.securitySchemes() != null) {
                card.getAsJsonObject("securitySchemes")
                        .asMap()
                        .replaceAll((name, scheme) -> securityScheme(scheme.getAsJsonObject()));
            }
            if (legacy.security() != null) {
                JsonArray requirements = new JsonArray();
                for (var requirement : legacy.security()) {
                    JsonObject schemes = new JsonObject();
                    requirement.forEach(
                            (name, scopes) ->
                                    schemes.add(name, json.toJsonTree(Map.of("list", scopes))));
                    requirements.add(json.toJsonTree(Map.of("schemes", schemes)));
                }
                card.add("securityRequirements", requirements);
            }
            return card.toString();
        } catch (RuntimeException e) {
            throw new A2AClientJSONError("Invalid A2A agent card", e);
        }
    }

    // 1.0 represents each scheme with a distinct field instead of a type discriminator.
    private static JsonObject securityScheme(JsonObject scheme) {
        String field =
                switch (scheme.remove("type").getAsString()) {
                    case "apiKey" -> {
                        scheme.add("location", scheme.remove("in"));
                        yield "apiKeySecurityScheme";
                    }
                    case "http" -> "httpAuthSecurityScheme";
                    case "oauth2" -> "oauth2SecurityScheme";
                    case "openIdConnect" -> "openIdConnectSecurityScheme";
                    case "mutualTLS" -> "mtlsSecurityScheme";
                    default -> throw new IllegalArgumentException("Unknown 0.3 security scheme");
                };
        JsonObject wrapper = new JsonObject();
        wrapper.add(field, scheme);
        return wrapper;
    }

    @Override
    public GetBuilder createGet() {
        return new CardGet(delegate.createGet());
    }

    @Override
    public PostBuilder createPost() {
        return delegate.createPost();
    }

    @Override
    public DeleteBuilder createDelete() {
        return delegate.createDelete();
    }

    private record CardGet(GetBuilder request) implements GetBuilder {

        @Override
        public GetBuilder url(String url) {
            request.url(url);
            return this;
        }

        @Override
        public GetBuilder addHeaders(Map<String, String> headers) {
            request.addHeaders(headers);
            return this;
        }

        @Override
        public GetBuilder addHeader(String name, String value) {
            request.addHeader(name, value);
            return this;
        }

        @Override
        public GetBuilder followRedirects(boolean follow) {
            request.followRedirects(follow);
            return this;
        }

        @Override
        public A2AHttpResponse get() throws IOException, InterruptedException {
            A2AHttpResponse response = request.get();
            if (!response.success()) {
                return response;
            }
            return new CardResponse(
                    response.status(), true, normalizeCard(response.body()), response.headers());
        }

        @Override
        public CompletableFuture<Void> getAsyncSSE(
                Consumer<ServerSentEvent> messageConsumer,
                Consumer<Throwable> errorConsumer,
                Runnable completeRunnable)
                throws IOException, InterruptedException {
            return request.getAsyncSSE(messageConsumer, errorConsumer, completeRunnable);
        }
    }
}
