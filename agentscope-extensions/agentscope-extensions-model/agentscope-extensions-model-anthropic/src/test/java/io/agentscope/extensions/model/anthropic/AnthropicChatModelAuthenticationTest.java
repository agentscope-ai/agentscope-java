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
package io.agentscope.extensions.model.anthropic;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.models.messages.ToolUnion;
import com.anthropic.models.messages.WebSearchTool20250305;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.FileIdSource;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelException;
import io.agentscope.extensions.model.anthropic.tool.AnthropicServerTool;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.Exceptions;
import reactor.test.StepVerifier;

/** Verifies authentication headers through the real SDK against a local HTTP server. */
@Tag("integration")
class AnthropicChatModelAuthenticationTest {

    private static final String MESSAGE_RESPONSE =
            """
            {
              "id": "msg_gateway", "type": "message", "role": "assistant",
              "model": "claude-sonnet-4.5",
              "content": [{"type": "text", "text": "Hello"}],
              "stop_reason": "end_turn", "stop_sequence": null,
              "usage": {"input_tokens": 1, "output_tokens": 1}
            }
            """;

    private static final String STREAM_RESPONSE =
            """
            event: message_start
            data: {"type":"message_start","message":{"id":"msg_gateway","type":"message","role":"assistant","model":"claude-sonnet-4.5","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":1,"output_tokens":0}}}

            event: content_block_start
            data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hello"}}

            event: content_block_stop
            data: {"type":"content_block_stop","index":0}

            event: message_delta
            data: {"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":1}}

            event: message_stop
            data: {"type":"message_stop"}

            """;

    private MockWebServer server;
    private static final List<Msg> HELLO =
            List.of(Msg.builder().role(MsgRole.USER).textContent("Hello").build());

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void tearDown() throws IOException {
        server.close();
    }

    @ParameterizedTest
    @CsvSource({
        "false, , test-gateway-token",
        "true, , test-gateway-token",
        "false, test-api-key, ",
        "true, test-api-key, "
    })
    void shouldSendConfiguredAuthenticationHeaders(
            boolean streaming, String apiKey, String authToken) throws Exception {
        AnthropicChatModel model =
                AnthropicChatModel.builder()
                        .baseUrl(server.url("/anthropic/").toString())
                        .apiKey(apiKey)
                        .authToken(authToken)
                        .modelName("claude-sonnet-4.5")
                        .stream(streaming)
                        .build();

        RecordedRequest request = assertExchange(model, streaming, apiKey, authToken);
        assertEquals(List.of("2026-10-21"), request.getHeaders().values("anthropic-version"));
        JsonNode body = new ObjectMapper().readTree(request.getBody().readUtf8());
        assertFalse(body.has("temperature"));
        assertFalse(body.has("top_p"));
        assertFalse(body.has("top_k"));
    }

    @ParameterizedTest
    @CsvSource({
        "false, test-api-key, ",
        "true, test-api-key, ",
        "false, , test-gateway-token",
        "true, , test-gateway-token"
    })
    void requestVersionOverridesModelDefaultAndRetainsSampling(
            boolean streaming, String apiKey, String authToken) throws Exception {
        var model =
                gatewayModel(streaming)
                        .apiKey(apiKey)
                        .authToken(authToken)
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .additionalHeader("Anthropic-Version", "2026-10-21")
                                        .additionalBodyParam("temperature", 0.9)
                                        .topK(48)
                                        .build())
                        .build();
        var options =
                GenerateOptions.builder()
                        .additionalHeader("anthropic-version", " 2023-06-01 ")
                        .additionalHeader("Anthropic-Version", "2023-06-01")
                        .temperature(0.2)
                        .topP(0.8)
                        .additionalBodyParam("top_p", 0.7)
                        .build();

        RecordedRequest request = assertExchange(model, streaming, apiKey, authToken, options);
        assertEquals(List.of("2023-06-01"), request.getHeaders().values("anthropic-version"));
        var mapper = new ObjectMapper();
        try (var parser = mapper.createParser(request.getBody().readUtf8())) {
            parser.enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            JsonNode body = mapper.readTree(parser);
            assertEquals(0.2, body.path("temperature").doubleValue());
            assertEquals(0.7, body.path("top_p").doubleValue());
            assertEquals(48, body.path("top_k").intValue());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void legacyVersionCanBeConfiguredInModelDefaults(boolean streaming) throws Exception {
        var model =
                gatewayModel(streaming)
                        .apiKey("test-api-key")
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .additionalHeader("anthropic-version", "2023-06-01")
                                        .temperature(0.2)
                                        .build())
                        .build();
        var request = assertExchange(model, streaming, "test-api-key", null);
        assertEquals(List.of("2023-06-01"), request.getHeaders().values("anthropic-version"));
        assertEquals(
                0.2,
                new ObjectMapper()
                        .readTree(request.getBody().readUtf8())
                        .path("temperature")
                        .doubleValue());
    }

    @Test
    void versionSurvivesAnUpstreamMergeOfGenerationOptions() throws Exception {
        var options =
                GenerateOptions.mergeOptions(
                        GenerateOptions.builder()
                                .additionalHeader("anthropic-version", "2023-06-01")
                                .temperature(0.2)
                                .build(),
                        GenerateOptions.builder()
                                .additionalHeader("Anthropic-Version", "2026-10-21")
                                .build());
        var model = gatewayModel(false).apiKey("test-api-key").build();

        var request = assertExchange(model, false, "test-api-key", null, options);

        assertEquals(List.of("2023-06-01"), request.getHeaders().values("anthropic-version"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t "})
    void rejectsBlankVersionBeforeSending(String version) {
        var model = gatewayModel(false).apiKey("test-api-key").build();
        var options =
                GenerateOptions.builder()
                        .additionalHeader("anthropic-version", version)
                        .temperature(0.2)
                        .build();

        var error =
                assertThrows(
                        ModelException.class,
                        () -> model.stream(HELLO, null, options).blockLast(Duration.ofSeconds(5)));

        assertEquals(
                "anthropic-version must not be blank",
                assertInstanceOf(IllegalArgumentException.class, error.getCause()).getMessage());
        assertEquals(0, server.getRequestCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsSamplingBeforeSendingWithNewProtocol(boolean streaming) {
        var model =
                gatewayModel(streaming)
                        .apiKey("test-api-key")
                        .defaultOptions(
                                GenerateOptions.builder()
                                        .additionalHeader("anthropic-version", "2023-06-01")
                                        .temperature(0.5)
                                        .build())
                        .build();
        var options =
                GenerateOptions.builder()
                        .additionalHeader("ANTHROPIC-VERSION", "2026-10-21")
                        .topP(0.8)
                        .additionalBodyParam("top_k", 50)
                        .build();
        var error =
                assertThrows(
                        ModelException.class,
                        () -> model.stream(HELLO, null, options).blockLast(Duration.ofSeconds(5)));
        assertInstanceOf(IllegalArgumentException.class, error.getCause());
        for (String field :
                List.of("temperature", "top_p", "top_k", "anthropic-version", "2023-06-01")) {
            assertTrue(error.getMessage().contains(field), error::getMessage);
        }
        assertEquals(0, server.getRequestCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void assistantDocumentRequiresExplicitLegacyVersion(boolean streaming) throws Exception {
        var model = gatewayModel(streaming).apiKey("test-api-key").build();
        var document =
                DocumentBlock.builder()
                        .source(
                                FileIdSource.builder()
                                        .provider("anthropic")
                                        .fileId("file-test")
                                        .build())
                        .build();
        var assistant = Msg.builder().role(MsgRole.ASSISTANT).content(List.of(document)).build();
        var messages = List.of(HELLO.get(0), assistant);

        var error =
                assertThrows(
                        ModelException.class,
                        () -> model.stream(messages, null, null).blockLast(Duration.ofSeconds(5)));
        assertInstanceOf(IllegalArgumentException.class, error.getCause());
        assertTrue(error.getMessage().contains("document directly in assistant message 1"));
        assertEquals(0, server.getRequestCount());

        server.enqueue(
                new MockResponse()
                        .setHeader(
                                "Content-Type",
                                streaming ? "text/event-stream" : "application/json")
                        .setBody(streaming ? STREAM_RESPONSE : MESSAGE_RESPONSE));
        var legacyOptions =
                GenerateOptions.builder()
                        .additionalHeader("anthropic-version", "2023-06-01")
                        .build();
        assertNotNull(model.stream(messages, null, legacyOptions).blockLast(Duration.ofSeconds(5)));
        var request = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(request);
        var body = new ObjectMapper().readTree(request.getBody().readUtf8());
        assertEquals("assistant", body.at("/messages/1/role").asText());
        assertEquals("document", body.at("/messages/1/content/0/type").asText());
    }

    @ParameterizedTest
    @CsvSource({
        "false, req_local, tool_name_conflict",
        "true, req_local, tool_name_conflict",
        "false, req_local,",
        "true, req_local,",
        "false,, tool_name_conflict",
        "true,, tool_name_conflict"
    })
    void reportsAvailableProviderDiagnostics(
            boolean streaming, String requestId, String errorCode) {
        server.enqueue(providerError(requestId, errorCode));
        var model = gatewayModel(streaming).apiKey("test-api-key").build();

        var error =
                assertThrows(
                        ModelException.class,
                        () -> model.stream(HELLO, null, null).blockLast(Duration.ofSeconds(5)));
        var cause = assertInstanceOf(AnthropicServiceException.class, error.getCause());
        assertEquals(400, cause.statusCode());
        assertEquals(
                errorCode != null, error.getMessage().contains("[error_code=tool_name_conflict]"));
        assertEquals(requestId != null, error.getMessage().contains("[request_id=req_local]"));
        assertEquals(1, server.getRequestCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesRetryExhaustionAndReportsTheLastFailure(boolean streaming) {
        server.enqueue(providerError("req_first", "tool_name_conflict"));
        server.enqueue(providerError("req_last", "tool_name_conflict"));
        var model = gatewayModel(streaming).apiKey("test-api-key").build();
        var options =
                GenerateOptions.builder()
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .maxAttempts(2)
                                        .initialBackoff(Duration.ofMillis(1))
                                        .retryOn(error -> true)
                                        .build())
                        .build();

        var error =
                assertThrows(
                        RuntimeException.class,
                        () -> model.stream(HELLO, null, options).blockLast(Duration.ofSeconds(5)));

        assertTrue(Exceptions.isRetryExhausted(error), error::toString);
        assertTrue(error.getMessage().contains("[request_id=req_last]"));
        assertTrue(error.getMessage().contains("[error_code=tool_name_conflict]"));
        var failure = error.getCause();
        var original =
                assertInstanceOf(
                        AnthropicServiceException.class,
                        streaming
                                ? assertInstanceOf(ModelException.class, failure).getCause()
                                : failure);
        assertEquals("req_last", original.requestId().orElseThrow());
        assertEquals(2, server.getRequestCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retryableProviderErrorsKeepProviderDiagnostics(boolean streaming) {
        server.enqueue(retryableProviderError("req_first", "rate_limit_error"));
        server.enqueue(retryableProviderError("req_last", "rate_limit_error"));
        var model = gatewayModel(streaming).apiKey("test-api-key").build();
        var options =
                GenerateOptions.builder()
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .maxAttempts(2)
                                        .initialBackoff(Duration.ofMillis(1))
                                        .build())
                        .build();

        var error =
                assertThrows(
                        RuntimeException.class,
                        () -> model.stream(HELLO, null, options).blockLast(Duration.ofSeconds(5)));

        assertTrue(Exceptions.isRetryExhausted(error), error::toString);
        assertTrue(error.getMessage().contains("[request_id=req_last]"), error::toString);
        assertTrue(error.getMessage().contains("[error_code=rate_limit_error]"), error::toString);
        assertEquals(2, server.getRequestCount());
    }

    private static MockResponse retryableProviderError(String requestId, String errorCode) {
        var body = new ObjectMapper().createObjectNode().put("type", "error");
        var error =
                body.putObject("error")
                        .put("type", "rate_limit_error")
                        .put("message", "Rate limit exceeded");
        if (errorCode != null) {
            error.putObject("details").put("error_code", errorCode);
        }
        var response =
                new MockResponse()
                        .setResponseCode(429)
                        .setHeader("Content-Type", "application/json")
                        .setBody(body.toString());
        if (requestId != null) {
            response.setHeader("request-id", requestId);
        }
        return response;
    }

    private static MockResponse providerError(String requestId, String errorCode) {
        var body = new ObjectMapper().createObjectNode().put("type", "error");
        var error =
                body.putObject("error")
                        .put("type", "invalid_request_error")
                        .put("message", "Cannot use this tool");
        if (errorCode != null) {
            error.putObject("details").put("error_code", errorCode);
        }
        var response =
                new MockResponse()
                        .setResponseCode(400)
                        .setHeader("Content-Type", "application/json")
                        .setBody(body.toString());
        if (requestId != null) {
            response.setHeader("request-id", requestId);
        }
        return response;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesGatewayErrorWithoutDiagnosticFields(boolean streaming) {
        server.enqueue(
                new MockResponse().setResponseCode(401).setBody("Gateway authorization failed"));
        var model = gatewayModel(streaming).apiKey("test-api-key").build();

        var error =
                assertThrows(
                        RuntimeException.class,
                        () -> model.stream(HELLO, null, null).blockLast(Duration.ofSeconds(5)));
        var cause =
                assertInstanceOf(
                        AnthropicServiceException.class,
                        streaming
                                ? assertInstanceOf(ModelException.class, error).getCause()
                                : error);
        assertEquals(401, cause.statusCode());
        assertTrue(error.getMessage().contains("Gateway authorization failed"), error::getMessage);
        assertFalse(error.getMessage().contains("[request_id="));
        assertFalse(error.getMessage().contains("[error_code="));
        assertEquals(1, server.getRequestCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void configuredRetryCanInspectTheOriginalHttpFailure(boolean streaming) {
        server.enqueue(
                new MockResponse().setResponseCode(400).setBody("Temporary gateway failure"));
        server.enqueue(
                new MockResponse()
                        .setHeader(
                                "Content-Type",
                                streaming ? "text/event-stream" : "application/json")
                        .setBody(streaming ? STREAM_RESPONSE : MESSAGE_RESPONSE));
        var options =
                GenerateOptions.builder()
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .maxAttempts(2)
                                        .initialBackoff(Duration.ofMillis(1))
                                        .retryOn(
                                                error ->
                                                        (streaming ? error.getCause() : error)
                                                                        instanceof
                                                                        AnthropicServiceException
                                                                                service
                                                                && service.statusCode() == 400)
                                        .build())
                        .build();
        var model = gatewayModel(streaming).apiKey("test-api-key").build();

        var text =
                model.stream(HELLO, null, options)
                        .flatMapIterable(ChatResponse::getContent)
                        .ofType(TextBlock.class)
                        .map(TextBlock::getText)
                        .collectList()
                        .block(Duration.ofSeconds(5));

        assertEquals(List.of("Hello"), text);
        assertEquals(2, server.getRequestCount());
    }

    @Test
    void nonStreamingSubscriptionCanBeCancelledWhileAwaitingResponse() {
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
        var cancelled = new AtomicBoolean();
        var model = gatewayModel(false).apiKey("test-api-key").build();

        StepVerifier.create(model.stream(HELLO, null, null).doOnCancel(() -> cancelled.set(true)))
                .then(
                        () ->
                                assertNotNull(
                                        assertDoesNotThrow(
                                                () -> server.takeRequest(5, TimeUnit.SECONDS))))
                .thenCancel()
                .verify(Duration.ofSeconds(6));

        assertTrue(cancelled.get());
    }

    private AnthropicChatModel.Builder gatewayModel(boolean streaming) {
        return AnthropicChatModel.builder()
                .baseUrl(server.url("/anthropic/").toString())
                .modelName("claude-sonnet-4.5")
                .stream(streaming);
    }

    @ParameterizedTest
    @CsvSource({
        "false, , test-gateway-token",
        "true, , test-gateway-token",
        "false, test-api-key, ",
        "true, test-api-key, "
    })
    void shouldSendServerToolsAndCacheTtlWithEitherAuthentication(
            boolean streaming, String apiKey, String authToken) throws Exception {
        AnthropicChatModel model =
                AnthropicChatModel.builder()
                        .baseUrl(server.url("/anthropic/").toString())
                        .apiKey(apiKey)
                        .authToken(authToken)
                        .modelName("claude-sonnet-4.5")
                        .stream(streaming)
                        .addServerTool(
                                AnthropicServerTool.of(
                                        ToolUnion.ofWebSearchTool20250305(
                                                WebSearchTool20250305.builder()
                                                        .maxUses(3)
                                                        .build())))
                        .cacheTtl("1h")
                        .defaultOptions(GenerateOptions.builder().cacheControl(true).build())
                        .build();

        RecordedRequest request = assertExchange(model, streaming, apiKey, authToken);
        assertServerToolAndCacheTtl(request);
    }

    @Test
    void shouldApplyParallelToolUseOptionsToServerOnlyTools() throws Exception {
        AnthropicChatModel model =
                AnthropicChatModel.builder()
                        .baseUrl(server.url("/anthropic/").toString())
                        .apiKey("test-api-key")
                        .modelName("claude-sonnet-4.5")
                        .stream(false)
                        .addServerTool(
                                AnthropicServerTool.of(
                                        ToolUnion.ofWebSearchTool20250305(
                                                WebSearchTool20250305.builder().build())))
                        .defaultOptions(GenerateOptions.builder().parallelToolCalls(false).build())
                        .build();

        RecordedRequest request = assertExchange(model, false, "test-api-key", null);
        JsonNode body = new ObjectMapper().readTree(request.getBody().readUtf8());
        assertEquals(1, body.path("tools").size());
        assertEquals("auto", body.at("/tool_choice/type").asText());
        assertTrue(body.at("/tool_choice/disable_parallel_tool_use").asBoolean());
    }

    @Test
    void shouldPreserveServerToolsWithExistingConstructor() throws Exception {
        AnthropicChatModel model =
                new AnthropicChatModel(
                        server.url("/anthropic/").toString(),
                        "test-api-key",
                        "claude-sonnet-4.5",
                        false,
                        GenerateOptions.builder().cacheControl(true).build(),
                        null,
                        null,
                        List.of(
                                AnthropicServerTool.of(
                                        ToolUnion.ofWebSearchTool20250305(
                                                WebSearchTool20250305.builder()
                                                        .maxUses(3)
                                                        .build()))),
                        "1h");

        assertServerToolAndCacheTtl(assertExchange(model, false, "test-api-key", null));
    }

    private void assertServerToolAndCacheTtl(RecordedRequest request) throws IOException {
        JsonNode body = new ObjectMapper().readTree(request.getBody().readUtf8());
        assertEquals(1, body.path("tools").size());
        assertEquals("web_search_20250305", body.at("/tools/0/type").asText());
        assertEquals("web_search", body.at("/tools/0/name").asText());
        assertEquals(3, body.at("/tools/0/max_uses").asInt());
        assertEquals("1h", body.at("/messages/0/content/0/cache_control/ttl").asText());
    }

    @Test
    void shouldPreserveApiKeyAuthenticationWithExistingConstructor() throws Exception {
        AnthropicChatModel model =
                new AnthropicChatModel(
                        server.url("/anthropic/").toString(),
                        "test-api-key",
                        "claude-sonnet-4.5",
                        false,
                        null,
                        null,
                        null,
                        null);

        assertExchange(model, false, "test-api-key", null);
    }

    @Test
    void shouldRejectBothCredentialsWithoutExposingTheirValues() {
        IllegalArgumentException builderError =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                AnthropicChatModel.builder()
                                        .apiKey("secret-api-key")
                                        .authToken("secret-bearer-token")
                                        .build());
        IllegalArgumentException constructorError =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                new AnthropicChatModel(
                                        null,
                                        "secret-api-key",
                                        "secret-bearer-token",
                                        "claude-sonnet-4.5",
                                        false,
                                        null,
                                        null,
                                        null,
                                        null));

        for (IllegalArgumentException error : List.of(builderError, constructorError)) {
            assertEquals(
                    "apiKey and authToken are mutually exclusive; configure only one credential",
                    error.getMessage());
            assertFalse(error.toString().contains("secret-api-key"));
            assertFalse(error.toString().contains("secret-bearer-token"));
        }
        assertEquals(0, server.getRequestCount());
    }

    @Test
    void shouldNotExposeBearerTokenInModelOrBuilderToString() {
        AnthropicChatModel.Builder builder =
                AnthropicChatModel.builder().authToken("secret-bearer-token");
        assertFalse(builder.toString().contains("secret-bearer-token"));
        assertFalse(builder.build().toString().contains("secret-bearer-token"));
    }

    private RecordedRequest assertExchange(
            AnthropicChatModel model, boolean streaming, String apiKey, String authToken)
            throws Exception {
        return assertExchange(model, streaming, apiKey, authToken, null);
    }

    private RecordedRequest assertExchange(
            AnthropicChatModel model,
            boolean streaming,
            String apiKey,
            String authToken,
            GenerateOptions options)
            throws Exception {
        server.enqueue(
                new MockResponse()
                        .setHeader(
                                "Content-Type",
                                streaming ? "text/event-stream" : "application/json")
                        .setBody(streaming ? STREAM_RESPONSE : MESSAGE_RESPONSE));

        List<String> text =
                model.stream(HELLO, null, options)
                        .flatMapIterable(ChatResponse::getContent)
                        .ofType(TextBlock.class)
                        .map(TextBlock::getText)
                        .collectList()
                        .block(Duration.ofSeconds(30));

        assertEquals(List.of("Hello"), text);
        RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals("POST", request.getMethod());
        assertEquals("/anthropic/v1/messages", request.getPath());
        assertEquals(
                apiKey == null ? List.of() : List.of(apiKey),
                request.getHeaders().values("X-Api-Key"));
        assertEquals(
                authToken == null ? List.of() : List.of("Bearer " + authToken),
                request.getHeaders().values("Authorization"));
        assertEquals(1, server.getRequestCount());
        return request;
    }
}
