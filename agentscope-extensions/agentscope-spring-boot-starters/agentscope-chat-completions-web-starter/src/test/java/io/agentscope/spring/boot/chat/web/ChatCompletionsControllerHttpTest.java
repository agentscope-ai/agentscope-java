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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Event;
import io.agentscope.core.agent.EventType;
import io.agentscope.core.agent.StreamOptions;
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
import io.agentscope.core.model.Model;
import io.agentscope.spring.boot.chat.config.ChatCompletionsProperties;
import io.agentscope.spring.boot.chat.service.ChatCompletionsStreamingService;
import java.util.Arrays;
import java.util.List;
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
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("test-model");
        when(agent.getModel(null)).thenReturn(model);
        mockMvc = mockMvcWith(new ChatMessageConverter());
    }

    @Test
    @DisplayName("Should list the agent model on GET /v1/models by default")
    void shouldListAgentModelByDefault() throws Exception {
        mockMvc.perform(get("/v1/models"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.object").value("list"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value("test-model"))
                .andExpect(jsonPath("$.data[0].object").value("model"))
                .andExpect(jsonPath("$.data[0].owned_by").value("agentscope"))
                .andExpect(jsonPath("$.data[0].created").value(0));
        verify(agent, never()).call(anyList());
    }

    @Test
    @DisplayName("Should expose explicitly configured models in order without creating an agent")
    void shouldExposeExplicitlyConfiguredModels() throws Exception {
        ChatCompletionsProperties properties = new ChatCompletionsProperties();
        properties.setModels(Arrays.asList(" model-b ", "model-a", "", null, "model-b"));
        @SuppressWarnings("unchecked")
        ObjectProvider<ReActAgent> provider = mock(ObjectProvider.class);
        ChatCompletionsController controller =
                new ChatCompletionsController(
                        provider,
                        new ChatMessageConverter(),
                        new ChatCompletionsResponseBuilder(),
                        new ChatCompletionsStreamingService(new ChatCompletionsStreamingAdapter()),
                        new OpenAIToolConverter(),
                        properties);
        MockMvc configuredMvc = MockMvcBuilders.standaloneSetup(controller).build();

        configuredMvc
                .perform(get("/v1/models"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.object").value("list"))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].id").value("model-b"))
                .andExpect(jsonPath("$.data[1].id").value("model-a"))
                .andExpect(jsonPath("$.data[0].object").value("model"))
                .andExpect(jsonPath("$.data[0].owned_by").value("agentscope"))
                .andExpect(jsonPath("$.data[0].created").value(0));
        verifyNoInteractions(provider);
    }

    @Test
    @DisplayName("Should return an empty data array when the explicit model list is empty")
    void shouldReturnEmptyListForExplicitEmptyConfiguration() throws Exception {
        ChatCompletionsProperties properties = new ChatCompletionsProperties();
        properties.setModels(List.of());
        @SuppressWarnings("unchecked")
        ObjectProvider<ReActAgent> provider = mock(ObjectProvider.class);
        ChatCompletionsController controller =
                new ChatCompletionsController(
                        provider,
                        new ChatMessageConverter(),
                        new ChatCompletionsResponseBuilder(),
                        new ChatCompletionsStreamingService(new ChatCompletionsStreamingAdapter()),
                        new OpenAIToolConverter(),
                        properties);
        MockMvc configuredMvc = MockMvcBuilders.standaloneSetup(controller).build();

        configuredMvc
                .perform(get("/v1/models"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.object").value("list"))
                .andExpect(jsonPath("$.data.length()").value(0));
        verifyNoInteractions(provider);
    }

    @Test
    @DisplayName("Should keep SSE chat completions working alongside the models endpoint")
    void shouldKeepSseChatCompletionsWorking() throws Exception {
        Msg reply =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("Hi").build())
                        .build();
        when(agent.stream(anyList(), any(StreamOptions.class)))
                .thenReturn(Flux.just(new Event(EventType.REASONING, reply, false)));

        MvcResult pending =
                mockMvc.perform(
                                post(ENDPOINT)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .accept(MediaType.TEXT_EVENT_STREAM)
                                        .content(
                                                """
                                                {"model": "test-model", "stream": true,
                                                 "messages": [{"role": "user", "content": "Hello"}]}
                                                """))
                        .andExpect(status().isOk())
                        .andExpect(request().asyncStarted())
                        .andReturn();
        String body =
                mockMvc.perform(asyncDispatch(pending))
                        .andExpect(status().isOk())
                        .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertTrue(body.contains("\"content\":\"Hi\""));
        assertTrue(body.contains("data:[DONE]"));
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
