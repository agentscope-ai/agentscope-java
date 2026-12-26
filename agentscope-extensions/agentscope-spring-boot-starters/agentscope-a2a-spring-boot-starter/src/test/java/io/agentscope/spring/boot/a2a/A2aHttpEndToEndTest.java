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
package io.agentscope.spring.boot.a2a;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.a2a.agent.A2aAgent;
import io.agentscope.core.a2a.agent.A2aAgentConfig;
import io.agentscope.core.a2a.agent.card.WellKnownAgentCardResolver;
import io.agentscope.core.a2a.server.executor.AgentScopeAgentExecutor;
import io.agentscope.core.a2a.server.executor.runner.AgentRequestOptions;
import io.agentscope.core.a2a.server.executor.runner.AgentRunner;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.ReasoningChunkEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import org.a2aproject.sdk.A2A;
import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.TaskUpdateEvent;
import org.a2aproject.sdk.client.config.ClientConfig;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransport;
import org.a2aproject.sdk.client.transport.jsonrpc.JSONRPCTransportConfig;
import org.a2aproject.sdk.compat03.A2A_v0_3;
import org.a2aproject.sdk.compat03.client.ClientEvent_v0_3;
import org.a2aproject.sdk.compat03.client.Client_v0_3;
import org.a2aproject.sdk.compat03.client.MessageEvent_v0_3;
import org.a2aproject.sdk.compat03.client.TaskUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.client.config.ClientConfig_v0_3;
import org.a2aproject.sdk.compat03.client.transport.jsonrpc.JSONRPCTransportConfig_v0_3;
import org.a2aproject.sdk.compat03.client.transport.jsonrpc.JSONRPCTransport_v0_3;
import org.a2aproject.sdk.compat03.spec.A2AErrorCodes_v0_3;
import org.a2aproject.sdk.compat03.spec.AgentCard_v0_3;
import org.a2aproject.sdk.compat03.spec.Message_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskArtifactUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskIdParams_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskQueryParams_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskState_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskStatusUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.spec.Task_v0_3;
import org.a2aproject.sdk.compat03.spec.TextPart_v0_3;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * End-to-end tests that run an {@link A2aAgent} against the starter's HTTP endpoints.
 *
 * <p>The server side uses a scripted {@link AgentRunner}, so the tests exercise card discovery,
 * JSON-RPC, SSE and the message conversion on both sides without a model.
 */
@SpringBootTest(
        classes = A2aHttpEndToEndTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
class A2aHttpEndToEndTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final String HOST = "127.0.0.1";

    // The agent card URL is built from server.port when the server bean is created, so the port
    // has to be known up front instead of using RANDOM_PORT.
    private static final int PORT = findFreePort();

    private static final String BASE_URL = "http://" + HOST + ":" + PORT;

    private static final ObjectMapper JSON = new ObjectMapper();

    @DynamicPropertySource
    static void serverProperties(DynamicPropertyRegistry registry) {
        registry.add("server.port", () -> PORT);
        registry.add("server.address", () -> HOST);
        registry.add("agentscope.a2a.server.require-inner-message", () -> true);
        // A2A JSON must not follow the application's Jackson settings.
        registry.add("spring.jackson.property-naming-strategy", () -> "SNAKE_CASE");
        // A non-ASCII card field, to check the card is always sent as UTF-8.
        registry.add("agentscope.a2a.server.card.skills[0].id", () -> "translate");
        registry.add("agentscope.a2a.server.card.skills[0].name", () -> "翻译");
        registry.add("agentscope.a2a.server.card.skills[0].description", () -> "中英互译");
        registry.add("agentscope.a2a.server.card.skills[0].tags[0]", () -> "language");
    }

    @Autowired private ScriptedAgentRunner runner;

    @BeforeEach
    void resetRunner() {
        runner.reset();
    }

    @Test
    void discoversAgentCardOverHttp() {
        AgentCard card = cardResolver().getAgentCard("remote");

        assertThat(card.name()).isEqualTo(ScriptedAgentRunner.NAME);
        assertThat(card.description()).isEqualTo(ScriptedAgentRunner.DESCRIPTION);
        AgentInterface preferred = card.supportedInterfaces().get(0);
        assertThat(preferred.protocolBinding()).isEqualTo("JSONRPC");
        assertThat(preferred.url()).contains(HOST + ":" + PORT);
        assertThat(preferred.protocolVersion()).isEqualTo("1.0");
        assertThat(card.capabilities().streaming()).isTrue();
    }

    @Test
    void agentCardIsUtf8WhateverTheRequestedCharset() throws Exception {
        HttpRequest request =
                HttpRequest.newBuilder(URI.create(BASE_URL + "/" + ".well-known/agent-card.json"))
                        .timeout(TIMEOUT)
                        .header("Accept", "application/json;charset=ISO-8859-1")
                        .GET()
                        .build();

        HttpResponse<byte[]> response =
                HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(type -> assertThat(type).doesNotContain("ISO-8859-1"));
        JsonNode card = JSON.readTree(new String(response.body(), StandardCharsets.UTF_8));
        assertThat(card.path("skills").path(0).path("name").asText()).isEqualTo("翻译");
    }

    @Test
    void streamingCallReturnsStreamedText() {
        runner.script(messages -> reply("final reply", "Hello, ", "world"));

        Msg result = newAgent(null).call(userMsg("hi")).block(TIMEOUT);

        assertThat(result).isNotNull();
        assertThat(result.getTextContent()).isEqualTo("Hello, world");
        assertThat(runner.requests()).hasSize(1);
        assertThat(texts(runner.requests().get(0))).containsExactly("hi");
    }

    @Test
    void blockingCallReturnsFinalMessage() {
        runner.script(messages -> reply("final reply", "Hello, ", "world"));
        ClientConfig blocking = new ClientConfig.Builder().setStreaming(false).build();

        Msg result = newAgent(blocking).call(userMsg("hi")).block(TIMEOUT);

        assertThat(result).isNotNull();
        assertThat(result.getTextContent()).isEqualTo("final reply");
    }

    @Test
    void blockingCallKeepsNonAsciiText() {
        runner.script(messages -> reply("你好，世界", "你好，", "世界"));
        ClientConfig blocking = new ClientConfig.Builder().setStreaming(false).build();

        Msg result = newAgent(blocking).call(userMsg("你好")).block(TIMEOUT);

        assertThat(result).isNotNull();
        assertThat(result.getTextContent()).isEqualTo("你好，世界");
        assertThat(texts(runner.requests().get(0))).containsExactly("你好");
    }

    @Test
    void legacySdkDiscoversTheCardAndSendsABlockingMessage() {
        runner.script(messages -> reply("最终答复", "streamed reply"));
        AgentCard_v0_3 card = A2A_v0_3.getAgentCard(BASE_URL);
        assertThat(card.name()).isEqualTo(ScriptedAgentRunner.NAME);
        assertThat(card.url()).contains(HOST + ":" + PORT);
        assertThat(card.preferredTransport()).isEqualTo("JSONRPC");
        assertThat(card.protocolVersion()).startsWith("0.3");
        assertThat(card.capabilities().streaming()).isTrue();
        assertThat(card.skills().get(0).name()).isEqualTo("翻译");

        Client_v0_3 client = legacyClient(card, false);
        List<ClientEvent_v0_3> events = new ArrayList<>();
        try {
            client.sendMessage(
                    A2A_v0_3.toUserMessage("你好"),
                    List.of((event, ignored) -> events.add(event)),
                    null);
        } finally {
            client.close();
        }

        assertThat(runner.requests()).hasSize(1);
        assertThat(texts(runner.requests().get(0))).containsExactly("你好");
        assertThat(events)
                .singleElement()
                .isInstanceOfSatisfying(
                        MessageEvent_v0_3.class,
                        event -> {
                            Message_v0_3 message = event.getMessage();
                            assertThat(message.role()).isEqualTo(Message_v0_3.Role.AGENT);
                            assertThat(message.parts())
                                    .singleElement()
                                    .isInstanceOfSatisfying(
                                            TextPart_v0_3.class,
                                            part -> assertThat(part.text()).isEqualTo("最终答复"));
                        });
    }

    @Test
    void legacySdkStreamsArtifactsAndCurrentSdkCanQueryTheSameTask() throws Exception {
        runner.script(messages -> reply("final reply", "Hello, ", "world"));
        List<TaskArtifactUpdateEvent_v0_3> chunks = new CopyOnWriteArrayList<>();
        Client_v0_3 legacy = legacyClient(A2A_v0_3.getAgentCard(BASE_URL), true);
        try (Client current =
                Client.builder(cardResolver().getAgentCard("remote"))
                        .withTransport(JSONRPCTransport.class, new JSONRPCTransportConfig())
                        .build()) {
            Task_v0_3 result =
                    legacyStream(legacy, chunks::add).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);

            assertThat(chunks)
                    .extracting(chunk -> ((TextPart_v0_3) chunk.artifact().parts().get(0)).text())
                    .containsExactly("Hello, ", "world");
            assertThat(result.status().state()).isEqualTo(TaskState_v0_3.COMPLETED);
            var task = current.getTask(new TaskQueryParams(result.id()));
            assertThat(task.status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(task.contextId()).isEqualTo(result.contextId());
            assertThat(runner.taskIds()).containsExactly(result.id());
        } finally {
            legacy.close();
        }
    }

    @Test
    void legacySdkQueriesAndCancelsItsStreamingTask() throws Exception {
        Sinks.Empty<Void> release = Sinks.empty();
        runner.script(
                messages ->
                        Flux.<AgentEvent>just(
                                        new TextBlockDeltaEvent("reply-1", "text-1", "started"))
                                .concatWith(
                                        Flux.<AgentEvent>never().takeUntilOther(release.asMono())));
        CompletableFuture<String> started = new CompletableFuture<>();
        Client_v0_3 client = legacyClient(A2A_v0_3.getAgentCard(BASE_URL), true);
        try {
            CompletableFuture<Task_v0_3> end =
                    legacyStream(client, chunk -> started.complete(chunk.taskId()));
            String taskId = started.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThat(runner.taskIds()).containsExactly(taskId);
            assertThat(client.getTask(new TaskQueryParams_v0_3(taskId)).status().state())
                    .isEqualTo(TaskState_v0_3.WORKING);

            Task_v0_3 cancelled = client.cancelTask(new TaskIdParams_v0_3(taskId));

            assertThat(cancelled.id()).isEqualTo(taskId);
            assertThat(cancelled.status().state()).isEqualTo(TaskState_v0_3.CANCELED);
            assertThat(end.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS).status().state())
                    .isEqualTo(TaskState_v0_3.CANCELED);
            assertThat(runner.awaitStop(TIMEOUT)).isTrue();
            assertThat(runner.stoppedTaskIds()).containsExactly(taskId);
        } finally {
            release.tryEmitEmpty();
            client.close();
        }
    }

    @Test
    void legacyMethodsAcceptOnlyMatchingVersions() throws Exception {
        String request =
                """
                {"jsonrpc":"2.0","id":"legacy-id","method":"tasks/get","params":{"id":"missing"}}
                """;
        for (String version : List.of("0.3", "0.3.0", "1.0")) {
            HttpResponse<byte[]> response = postJsonRpc(request, "application/json", version);
            assertThat(response.statusCode()).isEqualTo(200);
            JsonNode body = JSON.readTree(response.body());
            assertThat(body.path("id").asText()).isEqualTo("legacy-id");
            assertThat(body.at("/error/code").asInt())
                    .as("A2A-Version: %s", version)
                    .isEqualTo(
                            "1.0".equals(version)
                                    ? A2AErrorCodes.VERSION_NOT_SUPPORTED.code()
                                    : A2AErrorCodes_v0_3.TASK_NOT_FOUND_ERROR_CODE);
        }
        HttpResponse<byte[]> mismatched =
                postJsonRpc(request.replace("tasks/get", "GetTask"), "application/json", "0.3");
        JsonNode body = JSON.readTree(mismatched.body());
        assertThat(body.path("id").asText()).isEqualTo("legacy-id");
        assertThat(body.at("/error/code").asInt())
                .isEqualTo(A2AErrorCodes.VERSION_NOT_SUPPORTED.code());
    }

    @Test
    void requestWithoutProtocolVersionIsRejected() throws Exception {
        // A headerless legacy method is allowed, but GetTask is a 1.0 method.
        HttpRequest request =
                HttpRequest.newBuilder(URI.create(BASE_URL))
                        .timeout(TIMEOUT)
                        .header("Content-Type", "application/json")
                        .POST(
                                HttpRequest.BodyPublishers.ofString(
                                        "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"GetTask\","
                                                + "\"params\":{\"id\":\"missing-task\"}}"))
                        .build();

        HttpResponse<String> response =
                HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());

        JsonNode body = JSON.readTree(response.body());
        assertThat(body.path("id").asText()).isEqualTo("1");
        assertThat(body.path("error").path("code").asInt())
                .isEqualTo(A2AErrorCodes.VERSION_NOT_SUPPORTED.code());
    }

    @Test
    void nonStreamingResponseIsJsonForJsonOrSseAccept() throws Exception {
        String request =
                "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"GetTask\","
                        + "\"params\":{\"id\":\"missing-task\"}}";
        for (String accept :
                new String[] {
                    null,
                    "*/*",
                    "application/json",
                    "application/json, text/event-stream",
                    "text/event-stream",
                    "text/event-stream, application/json;q=0.5"
                }) {
            HttpResponse<byte[]> response = postJsonRpc(request, accept);

            assertThat(response.statusCode()).as("Accept: %s", accept).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type"))
                    .as("Accept: %s", accept)
                    .hasValueSatisfying(type -> assertThat(type).startsWith("application/json"));
            JsonNode body = JSON.readTree(response.body());
            assertThat(body.path("id").asText()).as("Accept: %s", accept).isEqualTo("1");
            assertThat(body.path("error").path("code").asInt())
                    .as("Accept: %s", accept)
                    .isEqualTo(new TaskNotFoundError().getCode());
        }
        // Other media types are not served at all.
        assertThat(postJsonRpc(request, "application/xml").statusCode()).isEqualTo(406);
    }

    @Test
    void nonStreamingResponseIsUtf8WhateverTheRequestedCharset() throws Exception {
        runner.script(messages -> reply("你好，世界", "你好，", "世界"));
        String request =
                "{\"jsonrpc\":\"2.0\",\"id\":\"2\",\"method\":\"SendMessage\","
                        + "\"params\":{\"message\":{\"messageId\":\"m-1\",\"role\":\"ROLE_USER\","
                        + "\"parts\":[{\"text\":\"你好\"}]},"
                        + "\"configuration\":{\"returnImmediately\":false}}}";

        HttpResponse<byte[]> response =
                postJsonRpc(request, "text/event-stream;charset=ISO-8859-1");

        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(
                        type ->
                                assertThat(type)
                                        .startsWith("application/json")
                                        .doesNotContain("ISO-8859-1"));
        JsonNode body = JSON.readTree(new String(response.body(), StandardCharsets.UTF_8));
        assertThat(body.path("result").path("message").path("parts").path(0).path("text").asText())
                .isEqualTo("你好，世界");
    }

    @Test
    void streamingCallKeepsThinkingBlocks() {
        runner.script(
                messages ->
                        Flux.just(
                                new ThinkingBlockDeltaEvent("reply-1", "think-1", "let me think"),
                                new TextBlockDeltaEvent("reply-1", "text-1", "done"),
                                new AgentResultEvent(assistantMsg("done"))));

        Msg result = newAgent(null).call(userMsg("hi")).block(TIMEOUT);

        assertThat(result).isNotNull();
        assertThat(result.getContentBlocks(ThinkingBlock.class))
                .extracting(ThinkingBlock::getThinking)
                .containsExactly("let me think");
        assertThat(result.getTextContent()).isEqualTo("done");
    }

    @Test
    void streamEventsDeliversDeltasAndResult() {
        runner.script(
                messages ->
                        Flux.just(
                                new ThinkingBlockDeltaEvent("reply-1", "think-1", "let me think"),
                                new TextBlockDeltaEvent("reply-1", "text-1", "Hello, "),
                                new TextBlockDeltaEvent("reply-1", "text-1", "world"),
                                new AgentResultEvent(assistantMsg("final reply"))));

        List<AgentEvent> events =
                newAgent(null).streamEvents(userMsg("hi")).collectList().block(TIMEOUT);
        Msg result = newAgent(null).call(userMsg("hi")).block(TIMEOUT);

        assertThat(events).isNotNull();
        assertThat(events.get(0)).isInstanceOf(AgentStartEvent.class);
        assertThat(events)
                .filteredOn(ThinkingBlockDeltaEvent.class::isInstance)
                .extracting(event -> ((ThinkingBlockDeltaEvent) event).getDelta())
                .containsExactly("let me think");
        assertThat(events)
                .filteredOn(TextBlockDeltaEvent.class::isInstance)
                .extracting(event -> ((TextBlockDeltaEvent) event).getDelta())
                .containsExactly("Hello, ", "world");
        assertThat(events.get(events.size() - 2))
                .isInstanceOfSatisfying(
                        AgentResultEvent.class,
                        event ->
                                assertThat(event.getResult().getTextContent())
                                        .isEqualTo(result.getTextContent()));
        assertThat(events.get(events.size() - 1)).isInstanceOf(AgentEndEvent.class);
    }

    @Test
    void streamingCallReturnsFinalResultWithoutDeltas() {
        runner.script(messages -> reply("final-only answer"));

        Msg result = newAgent(null).call(userMsg("hi")).block(TIMEOUT);

        assertThat(result).isNotNull();
        assertThat(result.getTextContent()).isEqualTo("final-only answer");
    }

    @Test
    void streamingEventsReturnFinalResultWithoutDeltas() {
        runner.script(messages -> reply("final-only answer"));

        List<AgentEvent> events =
                newAgent(null).streamEvents(userMsg("hi")).collectList().block(TIMEOUT);

        assertThat(events).isNotNull();
        assertThat(events)
                .filteredOn(AgentResultEvent.class::isInstance)
                .extracting(event -> ((AgentResultEvent) event).getResult().getTextContent())
                .containsExactly("final-only answer");
        assertThat(events)
                .filteredOn(TextBlockDeltaEvent.class::isInstance)
                .extracting(event -> ((TextBlockDeltaEvent) event).getDelta())
                .containsExactly("final-only answer");
    }

    @Test
    void streamingCallDeliversToolResults() {
        runner.script(
                messages ->
                        Flux.just(
                                new ToolResultTextDeltaEvent(
                                        "reply-1", "call-1", "get_weather", "sunny"),
                                new TextBlockDeltaEvent("reply-1", "text-1", "It is sunny"),
                                new AgentResultEvent(assistantMsg("It is sunny"))));

        Msg result = newAgent(null).call(userMsg("weather?")).block(TIMEOUT);

        assertThat(result).isNotNull();
        List<ToolResultBlock> toolResults = result.getContentBlocks(ToolResultBlock.class);
        assertThat(toolResults).hasSize(1);
        ToolResultBlock toolResult = toolResults.get(0);
        assertThat(toolResult.getId()).isEqualTo("call-1");
        assertThat(toolResult.getName()).isEqualTo("get_weather");
        assertThat(toolResult.getOutput())
                .singleElement()
                .isInstanceOfSatisfying(
                        TextBlock.class, text -> assertThat(text.getText()).isEqualTo("sunny"));
        assertThat(result.getTextContent()).contains("It is sunny");
    }

    @Test
    void remoteFailureIsReportedToCaller() {
        runner.script(messages -> Flux.error(new IllegalStateException("boom")));

        Msg result = newAgent(null).call(userMsg("hi")).block(TIMEOUT);

        assertThat(result).isNotNull();
        assertThat(result.getTextContent()).contains("TASK_STATE_FAILED").contains("boom");
    }

    @Test
    void streamingCallEndsWithoutError() throws Exception {
        runner.script(messages -> reply("final reply", "Hello, ", "world"));
        CountDownLatch finalEvent = new CountDownLatch(1);
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        Client client =
                Client.builder(cardResolver().getAgentCard("remote"))
                        .withTransport(JSONRPCTransport.class, new JSONRPCTransportConfig())
                        .clientConfig(new ClientConfig.Builder().setStreaming(true).build())
                        .build();

        client.sendMessage(
                A2A.toUserMessage("hi"),
                List.of(
                        (event, card) -> {
                            if (event instanceof TaskUpdateEvent update
                                    && update.getUpdateEvent()
                                            instanceof TaskStatusUpdateEvent status
                                    && status.isFinal()) {
                                finalEvent.countDown();
                            }
                        }),
                error -> {
                    if (error != null) {
                        errors.add(error);
                    }
                });

        assertThat(finalEvent.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        // #2927: SDK 0.3 reported the end of the stream after the final event as an error,
        // "Request cancelled". Give such an error time to arrive.
        Thread.sleep(500);
        assertThat(errors).isEmpty();
    }

    @Test
    void secondCallSendsConversationHistory() {
        runner.script(messages -> reply("first answer", "first answer"));
        A2aAgent agent = newAgent(null);
        agent.call(userMsg("first question")).block(TIMEOUT);

        runner.script(messages -> reply("second answer", "second answer"));
        Msg result = agent.call(userMsg("second question")).block(TIMEOUT);

        assertThat(result).isNotNull();
        assertThat(result.getTextContent()).isEqualTo("second answer");
        assertThat(runner.requests()).hasSize(2);
        List<Msg> history = runner.requests().get(1);
        assertThat(history)
                .extracting(Msg::getRole)
                .containsExactly(MsgRole.USER, MsgRole.ASSISTANT, MsgRole.USER);
        assertThat(texts(history))
                .containsExactly("first question", "first answer", "second question");
    }

    @Test
    void interruptCancelsRemoteTask() throws Exception {
        Sinks.Empty<Void> release = Sinks.empty();
        runner.script(
                messages ->
                        Flux.<AgentEvent>just(new TextBlockDeltaEvent("reply-1", "text-1", "..."))
                                .concatWith(
                                        Flux.<AgentEvent>never().takeUntilOther(release.asMono())));
        // Interrupt only after the client has seen the task, otherwise there is nothing to cancel.
        CountDownLatch chunkReceived = new CountDownLatch(1);
        A2aAgent agent =
                A2aAgent.builder()
                        .name("remote")
                        .agentCardResolver(cardResolver())
                        .hook(
                                new Hook() {
                                    @Override
                                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                                        if (event instanceof ReasoningChunkEvent) {
                                            chunkReceived.countDown();
                                        }
                                        return Mono.just(event);
                                    }
                                })
                        .build();
        CompletableFuture<Msg> reply = agent.call(userMsg("long task")).toFuture();
        ExecutionEndListener executionEnd = null;
        try {
            assertThat(chunkReceived.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            String taskId = runner.taskIds().get(0);
            executionEnd = ExecutionEndListener.attach(taskId);

            agent.interrupt();

            Msg result = reply.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            assertThat(result.getTextContent()).contains("CANCELED");
            assertThat(runner.awaitStop(TIMEOUT)).isTrue();
            assertThat(runner.stoppedTaskIds()).containsExactly(taskId);
            assertThat(executionEnd.await(TIMEOUT))
                    .as("server execution of task %s ended", taskId)
                    .isTrue();
        } finally {
            reply.cancel(true);
            release.tryEmitEmpty();
            if (executionEnd != null) {
                executionEnd.detach();
            }
        }
    }

    @Test
    void cancellingCallCancelsRemoteTask() throws Exception {
        Sinks.Empty<Void> release = Sinks.empty();
        runner.script(
                messages ->
                        Flux.<AgentEvent>just(new TextBlockDeltaEvent("reply-1", "text-1", "..."))
                                .concatWith(
                                        Flux.<AgentEvent>never().takeUntilOther(release.asMono())));
        // Cancel only after the client has seen the task, otherwise there is nothing to cancel.
        CountDownLatch chunkReceived = new CountDownLatch(1);
        A2aAgent agent =
                A2aAgent.builder()
                        .name("remote")
                        .agentCardResolver(cardResolver())
                        .hook(
                                new Hook() {
                                    @Override
                                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                                        if (event instanceof ReasoningChunkEvent) {
                                            chunkReceived.countDown();
                                        }
                                        return Mono.just(event);
                                    }
                                })
                        .build();
        Disposable call = agent.call(userMsg("long task")).subscribe();
        ExecutionEndListener executionEnd = null;
        try {
            assertThat(chunkReceived.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            String taskId = runner.taskIds().get(0);
            executionEnd = ExecutionEndListener.attach(taskId);

            // The caller gives up on the call, e.g. a timeout upstream.
            call.dispose();

            assertThat(runner.awaitStop(TIMEOUT)).isTrue();
            assertThat(runner.stoppedTaskIds()).containsExactly(taskId);
            assertThat(executionEnd.await(TIMEOUT))
                    .as("server execution of task %s ended", taskId)
                    .isTrue();
        } finally {
            call.dispose();
            release.tryEmitEmpty();
            if (executionEnd != null) {
                executionEnd.detach();
            }
        }
    }

    private static CompletableFuture<Task_v0_3> legacyStream(
            Client_v0_3 client, Consumer<TaskArtifactUpdateEvent_v0_3> onArtifact) {
        CompletableFuture<Task_v0_3> end = new CompletableFuture<>();
        client.sendMessage(
                A2A_v0_3.toUserMessage("hi"),
                List.of(
                        (event, ignored) -> {
                            if (event instanceof TaskUpdateEvent_v0_3 update) {
                                if (update.getUpdateEvent()
                                        instanceof TaskArtifactUpdateEvent_v0_3 artifact) {
                                    onArtifact.accept(artifact);
                                } else if (update.getUpdateEvent()
                                                instanceof TaskStatusUpdateEvent_v0_3 status
                                        && status.isFinal()) {
                                    end.complete(update.getTask());
                                }
                            }
                        }),
                error -> {
                    if (error != null) {
                        end.completeExceptionally(error);
                    } else if (!end.isDone()) {
                        end.completeExceptionally(
                                new AssertionError("Stream ended before a final task status"));
                    }
                });
        return end;
    }

    private static Client_v0_3 legacyClient(AgentCard_v0_3 card, boolean streaming) {
        return Client_v0_3.builder(card)
                .withTransport(JSONRPCTransport_v0_3.class, new JSONRPCTransportConfig_v0_3())
                .clientConfig(ClientConfig_v0_3.builder().setStreaming(streaming).build())
                .build();
    }

    private static HttpResponse<byte[]> postJsonRpc(String body, String accept) throws Exception {
        return postJsonRpc(body, accept, "1.0");
    }

    private static HttpResponse<byte[]> postJsonRpc(String body, String accept, String version)
            throws Exception {
        HttpRequest.Builder request =
                HttpRequest.newBuilder(URI.create(BASE_URL))
                        .timeout(TIMEOUT)
                        .header("Content-Type", "application/json")
                        .header("A2A-Version", version)
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (accept != null) {
            request.header("Accept", accept);
        }
        return HttpClient.newHttpClient()
                .send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static A2aAgent newAgent(ClientConfig clientConfig) {
        A2aAgent.Builder builder =
                A2aAgent.builder().name("remote").agentCardResolver(cardResolver());
        if (clientConfig != null) {
            builder.a2aAgentConfig(A2aAgentConfig.builder().clientConfig(clientConfig).build());
        }
        return builder.build();
    }

    private static WellKnownAgentCardResolver cardResolver() {
        return WellKnownAgentCardResolver.builder().baseUrl(BASE_URL).build();
    }

    /**
     * Streams {@code chunks} as text deltas, then emits {@code finalText} as the agent result.
     * Streaming replies are built from the deltas and blocking replies from the result, so tests
     * pass different texts to tell the two paths apart.
     */
    private static Flux<AgentEvent> reply(String finalText, String... chunks) {
        List<AgentEvent> events = new ArrayList<>();
        for (String chunk : chunks) {
            events.add(new TextBlockDeltaEvent("reply-1", "text-1", chunk));
        }
        events.add(new AgentResultEvent(assistantMsg(finalText)));
        return Flux.fromIterable(events);
    }

    private static Msg userMsg(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    private static Msg assistantMsg(String text) {
        return Msg.builder().role(MsgRole.ASSISTANT).textContent(text).build();
    }

    private static List<String> texts(List<Msg> messages) {
        return messages.stream().map(Msg::getTextContent).toList();
    }

    private static int findFreePort() {
        // Probe the same address Tomcat binds to (server.address).
        try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getByName(HOST))) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("No free port available", e);
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApplication {

        @Bean
        ScriptedAgentRunner scriptedAgentRunner() {
            return new ScriptedAgentRunner();
        }
    }

    /**
     * Waits until the server executor logs that the execution of a task has terminated. The log
     * line is written from the execution's {@code doFinally}, which is the only outside signal
     * that the blocking execution has actually returned.
     */
    static final class ExecutionEndListener extends AppenderBase<ILoggingEvent> {

        private static final Logger EXECUTOR_LOGGER =
                (Logger) LoggerFactory.getLogger(AgentScopeAgentExecutor.class);

        private final String taskId;

        private final CountDownLatch ended = new CountDownLatch(1);

        private ExecutionEndListener(String taskId) {
            this.taskId = taskId;
        }

        static ExecutionEndListener attach(String taskId) {
            ExecutionEndListener listener = new ExecutionEndListener(taskId);
            listener.start();
            EXECUTOR_LOGGER.addAppender(listener);
            return listener;
        }

        boolean await(Duration timeout) throws InterruptedException {
            return ended.await(timeout.toSeconds(), TimeUnit.SECONDS);
        }

        void detach() {
            EXECUTOR_LOGGER.detachAppender(this);
            stop();
        }

        @Override
        protected void append(ILoggingEvent event) {
            String message = event.getFormattedMessage();
            if (message.contains(taskId) && message.contains("process stream output terminated")) {
                ended.countDown();
            }
        }
    }

    static class ScriptedAgentRunner implements AgentRunner {

        static final String NAME = "scripted-agent";

        static final String DESCRIPTION = "Agent with scripted replies for A2A tests";

        private final List<List<Msg>> requests = new CopyOnWriteArrayList<>();

        private final List<String> taskIds = new CopyOnWriteArrayList<>();

        private final List<String> stoppedTaskIds = new CopyOnWriteArrayList<>();

        private volatile Function<List<Msg>, Flux<AgentEvent>> script = messages -> Flux.empty();

        private volatile CountDownLatch stopped = new CountDownLatch(1);

        void script(Function<List<Msg>, Flux<AgentEvent>> script) {
            this.script = script;
        }

        void reset() {
            requests.clear();
            taskIds.clear();
            stoppedTaskIds.clear();
            stopped = new CountDownLatch(1);
            script = messages -> Flux.empty();
        }

        List<List<Msg>> requests() {
            return requests;
        }

        List<String> taskIds() {
            return taskIds;
        }

        List<String> stoppedTaskIds() {
            return stoppedTaskIds;
        }

        boolean awaitStop(Duration timeout) throws InterruptedException {
            return stopped.await(timeout.toSeconds(), TimeUnit.SECONDS);
        }

        @Override
        public String getAgentName() {
            return NAME;
        }

        @Override
        public String getAgentDescription() {
            return DESCRIPTION;
        }

        @Override
        public Flux<AgentEvent> streamEvents(
                List<Msg> requestMessages, AgentRequestOptions options) {
            requests.add(List.copyOf(requestMessages));
            taskIds.add(options.getTaskId());
            return script.apply(requestMessages);
        }

        @Override
        public void stop(String taskId) {
            stoppedTaskIds.add(taskId);
            stopped.countDown();
        }
    }
}
