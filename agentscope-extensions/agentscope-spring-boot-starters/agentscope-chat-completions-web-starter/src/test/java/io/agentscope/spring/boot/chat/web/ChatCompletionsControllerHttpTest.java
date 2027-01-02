/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.spring.boot.chat.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.chat.completions.builder.ChatCompletionsResponseBuilder;
import io.agentscope.core.chat.completions.converter.ChatMessageConverter;
import io.agentscope.core.chat.completions.converter.OpenAIToolConverter;
import io.agentscope.core.chat.completions.streaming.ChatCompletionsStreamingAdapter;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.spring.boot.chat.service.ChatCompletionsStreamingService;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * HTTP-level tests for {@link ChatCompletionsController}.
 *
 * <p>Requests go through Spring MVC's real JSON message conversion, so these tests cover the wire
 * format that OpenAI-compatible clients send, which the method-level controller tests bypass.
 */
@DisplayName("ChatCompletionsController HTTP Tests")
class ChatCompletionsControllerHttpTest {

    private static final String ENDPOINT = "/v1/chat/completions";
    private static final String REMOTE_IMAGE_PART =
            "{\"type\": \"image_url\", \"image_url\": {\"url\": \"https://example.com/cat.png\"}}";

    private ReActAgent agent;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        agent = mock(ReActAgent.class);
        mockMvc = mockMvcWith(new ChatMessageConverter());
    }

    @SuppressWarnings("unchecked")
    private MockMvc mockMvcWith(ChatMessageConverter messageConverter) {
        ObjectProvider<ReActAgent> agentProvider = mock(ObjectProvider.class);
        when(agentProvider.getObject()).thenReturn(agent);

        ChatCompletionsController controller =
                new ChatCompletionsController(
                        agentProvider,
                        messageConverter,
                        new ChatCompletionsResponseBuilder(),
                        new ChatCompletionsStreamingService(new ChatCompletionsStreamingAdapter()),
                        new OpenAIToolConverter());
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    @DisplayName("Should accept a remote image URL when remote image URLs are enabled")
    @SuppressWarnings("unchecked")
    void shouldAcceptRemoteImageUrlWhenEnabled() throws Exception {
        mockMvc = mockMvcWith(new ChatMessageConverter(true));
        Msg reply =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("A cat.").build())
                        .build();
        when(agent.call(anyList())).thenReturn(Mono.just(reply));

        MvcResult pending =
                mockMvc.perform(
                                post(ENDPOINT)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                """
                                                {"model": "test-model", "messages": [
                                                  {"role": "user", "content": [
                                                    {"type": "text", "text": "What is in this image?"},
                                                    {"type": "image_url", "image_url": {
                                                      "url": "https://example.com/cat.png",
                                                      "detail": "low"}}
                                                  ]}
                                                ]}
                                                """))
                        .andExpect(status().isOk())
                        .andExpect(request().asyncStarted())
                        .andReturn();
        mockMvc.perform(asyncDispatch(pending))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.choices[0].message.content").value("A cat."));

        ArgumentCaptor<List<Msg>> captor = ArgumentCaptor.forClass(List.class);
        verify(agent).call(captor.capture());
        Msg userMsg = captor.getValue().get(0);
        assertEquals(MsgRole.USER, userMsg.getRole());
        assertEquals(2, userMsg.getContent().size());
        TextBlock text = assertInstanceOf(TextBlock.class, userMsg.getContent().get(0));
        assertEquals("What is in this image?", text.getText());
        ImageBlock image = assertInstanceOf(ImageBlock.class, userMsg.getContent().get(1));
        URLSource source = assertInstanceOf(URLSource.class, image.getSource());
        assertEquals("https://example.com/cat.png", source.getUrl());
    }

    @Test
    @DisplayName("Should reject a remote image URL with 400 by default")
    void shouldRejectRemoteImageUrlByDefault() throws Exception {
        assertRejected(REMOTE_IMAGE_PART, "Remote image URLs are disabled", false);
    }

    @Test
    @DisplayName("Should reject a remote image URL with 400 by default on the streaming endpoint")
    void shouldRejectRemoteImageUrlByDefaultWhenStreaming() throws Exception {
        assertRejected(REMOTE_IMAGE_PART, "Remote image URLs are disabled", true);
    }

    @Test
    @DisplayName("Should accept an inline base64 image by default")
    @SuppressWarnings("unchecked")
    void shouldAcceptInlineImageByDefault() throws Exception {
        Msg reply =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("A dot.").build())
                        .build();
        when(agent.call(anyList())).thenReturn(Mono.just(reply));

        MvcResult pending =
                mockMvc.perform(
                                post(ENDPOINT)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                """
                                                {"model": "test-model", "messages": [
                                                  {"role": "user", "content": [
                                                    {"type": "image_url", "image_url": {
                                                      "url": "data:image/png;base64,iVBORw0KGgo="}}
                                                  ]}
                                                ]}
                                                """))
                        .andExpect(status().isOk())
                        .andExpect(request().asyncStarted())
                        .andReturn();
        mockMvc.perform(asyncDispatch(pending))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.choices[0].message.content").value("A dot."));

        ArgumentCaptor<List<Msg>> captor = ArgumentCaptor.forClass(List.class);
        verify(agent).call(captor.capture());
        ImageBlock image =
                assertInstanceOf(ImageBlock.class, captor.getValue().get(0).getContent().get(0));
        Base64Source source = assertInstanceOf(Base64Source.class, image.getSource());
        assertEquals("image/png", source.getMediaType());
        assertEquals("iVBORw0KGgo=", source.getData());
    }

    @Test
    @DisplayName("Should reject an unsupported content part type with 400")
    void shouldRejectUnsupportedContentPartType() throws Exception {
        assertRejected(
                "{\"type\": \"input_audio\", \"input_audio\": {\"data\": \"AAAA\", \"format\":"
                        + " \"wav\"}}",
                "Unsupported content part type 'input_audio'",
                false);
    }

    @Test
    @DisplayName("Should reject an image URL pointing to a local file with 400")
    void shouldRejectLocalImagePath() throws Exception {
        assertRejected(
                "{\"type\": \"image_url\", \"image_url\": {\"url\": \"/etc/hosts\"}}",
                "must be an http(s) URL or a base64 data URL",
                false);
    }

    @Test
    void scopesSamplingOptionsToOverlappingJsonAndSseRequests() throws Exception {
        Map<String, GenerateOptions> observed = new ConcurrentHashMap<>();
        Sinks.One<Void> bothRequests = Sinks.one();
        Model model =
                new Model() {
                    public String getModelName() {
                        return "test-model";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        String tag =
                                messages.stream()
                                        .filter(m -> m.getRole() == MsgRole.USER)
                                        .reduce((first, last) -> last)
                                        .orElseThrow()
                                        .getTextContent();
                        observed.put(tag, options);
                        if (observed.size() == 2) bothRequests.tryEmitEmpty();
                        return bothRequests
                                .asMono()
                                .timeout(Duration.ofSeconds(15))
                                .thenReturn(
                                        new ChatResponse(
                                                "reply",
                                                List.of(TextBlock.builder().text("OK").build()),
                                                null,
                                                Map.of(),
                                                "stop"))
                                .flux();
                    }
                };
        GenerateOptions defaults =
                GenerateOptions.builder().temperature(0.6).topP(0.7).maxTokens(80).build();
        // Real agents share a recording model, just as prototype beans can share a provider client.
        @SuppressWarnings("unchecked")
        ObjectProvider<ReActAgent> provider = mock(ObjectProvider.class);
        var builder = ReActAgent.builder().name("test").model(model).generateOptions(defaults);
        try (var jsonAgent = builder.build();
                var sseAgent = builder.build();
                var nextAgent = builder.build()) {
            when(provider.getObject()).thenReturn(jsonAgent, sseAgent, nextAgent);
            mockMvc =
                    MockMvcBuilders.standaloneSetup(
                                    new ChatCompletionsController(
                                            provider,
                                            new ChatMessageConverter(),
                                            new ChatCompletionsResponseBuilder(),
                                            new ChatCompletionsStreamingService(
                                                    new ChatCompletionsStreamingAdapter()),
                                            new OpenAIToolConverter()))
                            .build();

            var json =
                    startRequest(
                            "json",
                            false,
                            """
                            "temperature":0, "max_tokens":13, "stop":"END", "seed":0,
                            "frequency_penalty":0.4, "presence_penalty":-0.2, "new_client_field":true,
                            """);
            var sse =
                    startRequest(
                            "sse",
                            true,
                            """
                            "top_p":0.3, "max_completion_tokens":21, "stop":["A","B"],
                            """);
            mockMvc.perform(asyncDispatch(json))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.choices[0].message.content").value("OK"));
            sse.getAsyncResult(20000);
            String events =
                    mockMvc.perform(asyncDispatch(sse))
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse()
                            .getContentAsString();
            assertTrue(events.contains("OK"));
            assertTrue(events.contains("[DONE]"));

            GenerateOptions j = observed.get("json");
            assertEquals(0.0, j.getTemperature());
            assertEquals(0.7, j.getTopP());
            assertEquals(13, j.getMaxTokens());
            assertEquals(0L, j.getSeed());
            assertEquals(0.4, j.getFrequencyPenalty());
            assertEquals(-0.2, j.getPresencePenalty());
            assertEquals(List.of("END"), j.getAdditionalBodyParams().get("stop"));
            GenerateOptions e = observed.get("sse");
            assertEquals(0.6, e.getTemperature());
            assertEquals(0.3, e.getTopP());
            assertNull(e.getMaxTokens());
            assertEquals(21, e.getMaxCompletionTokens());
            assertNull(e.getSeed());
            assertEquals(List.of("A", "B"), e.getAdditionalBodyParams().get("stop"));

            mockMvc.perform(asyncDispatch(startRequest("defaults", false, "")))
                    .andExpect(status().isOk());
            assertEquals(0.6, observed.get("defaults").getTemperature());
            assertEquals(0.7, observed.get("defaults").getTopP());
            assertEquals(80, observed.get("defaults").getMaxTokens());
            assertNull(observed.get("defaults").getSeed());
        }
    }

    private MvcResult startRequest(String tag, boolean stream, String fields) throws Exception {
        String body =
                """
                {"model":"test-model", "stream":%s, %s "messages":[{"role":"user","content":"%s"}]}
                """
                        .formatted(stream, fields, tag);
        return mockMvc.perform(
                        post(ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .accept(
                                        stream
                                                ? MediaType.TEXT_EVENT_STREAM
                                                : MediaType.APPLICATION_JSON)
                                .content(body))
                .andExpect(request().asyncStarted())
                .andReturn();
    }

    private void assertRejected(String contentPart, String expectedMessage, boolean stream)
            throws Exception {
        String body =
                "{\"model\": \"test-model\", \"stream\": "
                        + stream
                        + ", \"messages\": [{\"role\": \"user\", \"content\": ["
                        + contentPart
                        + "]}]}";

        MvcResult result =
                mockMvc.perform(
                                post(ENDPOINT)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .accept(
                                                stream
                                                        ? MediaType.TEXT_EVENT_STREAM
                                                        : MediaType.APPLICATION_JSON)
                                        .content(body))
                        .andExpect(request().asyncNotStarted())
                        .andExpect(status().isBadRequest())
                        .andReturn();

        Throwable rootCause = result.getResolvedException();
        while (rootCause.getCause() != null) {
            rootCause = rootCause.getCause();
        }
        assertInstanceOf(IllegalArgumentException.class, rootCause);
        assertTrue(
                rootCause.getMessage().contains(expectedMessage),
                "Unexpected message: " + rootCause.getMessage());
        verifyNoInteractions(agent);
    }
}
