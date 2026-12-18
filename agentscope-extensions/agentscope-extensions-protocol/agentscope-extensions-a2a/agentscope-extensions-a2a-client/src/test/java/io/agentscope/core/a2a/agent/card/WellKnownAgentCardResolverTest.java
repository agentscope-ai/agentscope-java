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
package io.agentscope.core.a2a.agent.card;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.a2aproject.sdk.spec.A2AClientJSONError;
import org.a2aproject.sdk.spec.APIKeySecurityScheme;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.HTTPAuthSecurityScheme;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for WellKnownAgentCardResolver.
 *
 * <p>Tests cover:
 * <ul>
 *   <li>Builder pattern functionality</li>
 *   <li>Configuration settings</li>
 *   <li>Builder method chaining</li>
 *   <li>Default values</li>
 * </ul>
 */
@DisplayName("WellKnownAgentCardResolver Tests")
class WellKnownAgentCardResolverTest {

    @Test
    @DisplayName("Should create builder instance")
    void testBuilderCreation() {
        WellKnownAgentCardResolver.Builder builder = WellKnownAgentCardResolver.builder();
        assertNotNull(builder);
    }

    @Test
    @DisplayName("Should set base URL")
    void testSetBaseUrl() {
        WellKnownAgentCardResolver.Builder builder = WellKnownAgentCardResolver.builder();
        String baseUrl = "http://example.com";

        WellKnownAgentCardResolver.Builder result = builder.baseUrl(baseUrl);

        assertSame(builder, result); // Check method chaining
    }

    @Test
    @DisplayName("Should set relative card path")
    void testSetRelativeCardPath() {
        WellKnownAgentCardResolver.Builder builder = WellKnownAgentCardResolver.builder();
        String relativeCardPath = "/custom/path/agent-card.json";

        WellKnownAgentCardResolver.Builder result = builder.relativeCardPath(relativeCardPath);

        assertSame(builder, result); // Check method chaining
    }

    @Test
    @DisplayName("Should set authentication headers")
    void testSetAuthHeaders() {
        WellKnownAgentCardResolver.Builder builder = WellKnownAgentCardResolver.builder();
        Map<String, String> authHeaders = new HashMap<>();
        authHeaders.put("Authorization", "Bearer token");
        authHeaders.put("Custom-Header", "custom-value");

        WellKnownAgentCardResolver.Builder result = builder.authHeaders(authHeaders);

        assertSame(builder, result); // Check method chaining
    }

    @Test
    @DisplayName("Should build resolver with default values")
    void testBuildResolverWithDefaults() {
        WellKnownAgentCardResolver resolver =
                WellKnownAgentCardResolver.builder().baseUrl("http://example.com").build();

        assertNotNull(resolver);
    }

    @Test
    @DisplayName("Should have correct default values")
    void testDefaultValues() throws Exception {
        WellKnownAgentCardResolver resolver =
                WellKnownAgentCardResolver.builder().baseUrl("http://example.com").build();

        // Using reflection to access private fields
        String relativeCardPath = getFieldValue(resolver, "relativeCardPath", String.class);
        Map<String, String> authHeaders = getFieldValue(resolver, "authHeaders", Map.class);

        assertEquals("/.well-known/agent-card.json", relativeCardPath);
        assertNotNull(authHeaders);
        assertEquals(0, authHeaders.size());
    }

    @Test
    @DisplayName("Should support builder method chaining")
    void testBuilderMethodChaining() {
        WellKnownAgentCardResolver.Builder builder = WellKnownAgentCardResolver.builder();
        String baseUrl = "http://example.com";
        String relativeCardPath = "/custom/path/agent-card.json";
        Map<String, String> authHeaders = new HashMap<>();
        authHeaders.put("Authorization", "Bearer token");

        WellKnownAgentCardResolver.Builder result =
                builder.baseUrl(baseUrl)
                        .relativeCardPath(relativeCardPath)
                        .authHeaders(authHeaders);

        assertNotNull(result);
        assertSame(builder, result);

        WellKnownAgentCardResolver resolver = builder.build();
        assertNotNull(resolver);
    }

    @Test
    @DisplayName("Should build multiple independent resolver instances")
    void testMultipleResolverInstances() {
        String baseUrl1 = "http://example1.com";
        String baseUrl2 = "http://example2.com";

        WellKnownAgentCardResolver resolver1 =
                WellKnownAgentCardResolver.builder().baseUrl(baseUrl1).build();

        WellKnownAgentCardResolver resolver2 =
                WellKnownAgentCardResolver.builder().baseUrl(baseUrl2).build();

        assertNotNull(resolver1);
        assertNotNull(resolver2);
    }

    @Test
    @DisplayName("Should store all configuration values correctly")
    void testConfigurationValuesStoredCorrectly() throws Exception {
        String baseUrl = "http://example.com";
        String relativeCardPath = "/custom/path/agent-card.json";
        Map<String, String> authHeaders = new HashMap<>();
        authHeaders.put("Authorization", "Bearer token");
        authHeaders.put("Custom-Header", "custom-value");

        WellKnownAgentCardResolver resolver =
                WellKnownAgentCardResolver.builder()
                        .baseUrl(baseUrl)
                        .relativeCardPath(relativeCardPath)
                        .authHeaders(authHeaders)
                        .build();

        // Using reflection to access private fields
        String actualBaseUrl = getFieldValue(resolver, "baseUrl", String.class);
        String actualRelativeCardPath = getFieldValue(resolver, "relativeCardPath", String.class);
        Map<String, String> actualAuthHeaders = getFieldValue(resolver, "authHeaders", Map.class);

        assertEquals(baseUrl, actualBaseUrl);
        assertEquals(relativeCardPath, actualRelativeCardPath);
        assertEquals(authHeaders, actualAuthHeaders);
    }

    private static final String CARD =
            """
            {
              "name":"fixture","description":"Remote agent","version":"2.0",
              "defaultInputModes":["text"],"defaultOutputModes":["text"],"skills":[],
              "capabilities":{"streaming":true}, %s
            }
            """;

    @Test
    void resolvesLegacyEndpointsFromASingleAuthenticatedRequest() throws IOException {
        AgentCard card =
                resolve(
                        CARD.formatted(
                                """
                                "protocolVersion":"0.3.0","url":"https://example.com/rest",
                                "preferredTransport":"HTTP+JSON",
                                "additionalInterfaces":[{"transport":"JSONRPC","url":"https://example.com/rpc"}]
                                """));

        assertEquals("Remote agent", card.description());
        assertEquals("2.0", card.version());
        assertTrue(card.capabilities().streaming());
        assertEquals(
                List.of(
                        new AgentInterface("HTTP+JSON", "https://example.com/rest", null, "0.3.0"),
                        new AgentInterface("JSONRPC", "https://example.com/rpc", null, "0.3.0")),
                card.supportedInterfaces());
    }

    @Test
    void preservesLegacySecurityDeclarations() throws IOException {
        AgentCard card =
                resolve(
                        CARD.formatted(
                                """
                                "protocolVersion":"0.3","url":"https://example.com/rpc",
                                "securitySchemes":{
                                  "api":{"type":"apiKey","in":"header","name":"X-Key"},
                                  "auth":{"type":"http","scheme":"bearer"}
                                },
                                "security":[{"api":[],"auth":["read"]}]
                                """));
        assertEquals("0.3", card.supportedInterfaces().get(0).protocolVersion());
        assertEquals(
                new APIKeySecurityScheme(APIKeySecurityScheme.Location.HEADER, "X-Key", null),
                card.securitySchemes().get("api"));
        assertEquals(
                new HTTPAuthSecurityScheme(null, "bearer", null),
                card.securitySchemes().get("auth"));
        assertEquals(
                Map.of("api", List.of(), "auth", List.of("read")),
                card.securityRequirements().get(0).schemes());
    }

    @Test
    void appliesLegacyDefaultsOnlyToAValidLegacyCard() throws IOException {
        AgentCard card =
                resolve(
                        CARD.formatted(
                                """
                                "url":"https://example.com/rpc"
                                """));
        assertEquals(
                List.of(new AgentInterface("JSONRPC", "https://example.com/rpc", null, "0.3.0")),
                card.supportedInterfaces());
        assertThrows(
                A2AClientJSONError.class,
                () ->
                        resolve(
                                """
                                {"url":"https://example.com/rpc","capabilities":{}}
                                """));
    }

    @Test
    void rejectsUnsupportedProtocolVersionsBeforeCallingTheEndpoint() {
        assertThrows(
                A2AClientJSONError.class,
                () ->
                        resolve(
                                CARD.formatted(
                                        """
                                        "protocolVersion":"0.2.0","url":"https://example.com/rpc"
                                        """)));
    }

    @Test
    void preservesModernInterfacesWhenTheCardAlsoContainsLegacyFields() throws IOException {
        AgentCard card =
                resolve(
                        CARD.formatted(
                                """
                                "protocolVersion":"0.3.0","url":"https://example.com/legacy",
                                "supportedInterfaces":[
                                  {"protocolBinding":"JSONRPC","url":"https://example.com/v1","protocolVersion":"1.0"}
                                ]
                                """));
        assertEquals(
                List.of(new AgentInterface("JSONRPC", "https://example.com/v1", null, "1.0")),
                card.supportedInterfaces());
    }

    private AgentCard resolve(String body) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger requests = new AtomicInteger();
        server.createContext(
                "/custom/card",
                exchange -> {
                    try (exchange) {
                        requests.incrementAndGet();
                        if (!"Bearer fixture"
                                .equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                            exchange.sendResponseHeaders(401, -1);
                            return;
                        }
                        byte[] json = body.getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, json.length);
                        exchange.getResponseBody().write(json);
                    }
                });
        server.start();
        try {
            return WellKnownAgentCardResolver.builder()
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
                    .relativeCardPath("/custom/card")
                    .authHeaders(Map.of("Authorization", "Bearer fixture"))
                    .build()
                    .getAgentCard("fixture");
        } finally {
            server.stop(0);
            assertEquals(1, requests.get());
        }
    }

    private <T> T getFieldValue(Object obj, String fieldName, Class<T> fieldType) throws Exception {
        Class<?> clazz = obj.getClass();
        Field field = clazz.getDeclaredField(fieldName);
        field.setAccessible(true);
        return fieldType.cast(field.get(obj));
    }
}
