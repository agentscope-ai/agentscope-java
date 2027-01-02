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
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.spring.boot.chat.service.ChatCompletionsStreamingService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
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
    private static final String LOOKUP_CALL =
            """
            {"role":"assistant","tool_calls":[
              {"id":"call-1","type":"function","function":{"name":"lookup","arguments":"{}"}}
            ]}
            """;
    private static final String LOOKUP_RESULT =
            """
            {"role":"tool","tool_call_id":"call-1","content":""}
            """;
    private static final String PARALLEL_CALLS =
            """
            {"role":"assistant","tool_calls":[
              {"id":"call-1","type":"function","function":{"name":"lookup","arguments":"{}"}},
              {"id":"call-2","type":"function","function":{"name":"search","arguments":"{}"}}
            ]}
            """;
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

    @ParameterizedTest
    @CsvSource({"false,false", "true,true", "true,false"})
    @SuppressWarnings("unchecked")
    void shouldDeliverLeadingInstructionsToRealAgent(boolean streaming, boolean acceptSse)
            throws Exception {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("test-model");
        when(model.stream(anyList(), anyList(), any()))
                .thenReturn(
                        Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(TextBlock.builder().text("Hello.").build()))
                                        .finishReason("stop")
                                        .build()));
        agent =
                ReActAgent.builder()
                        .name("http-test")
                        .sysPrompt("Server prompt")
                        .model(model)
                        .build();
        mockMvc = mockMvcWith(new ChatMessageConverter());

        MvcResult pending =
                mockMvc.perform(
                                post(ENDPOINT)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .accept(
                                                acceptSse
                                                        ? MediaType.TEXT_EVENT_STREAM
                                                        : MediaType.APPLICATION_JSON)
                                        .content(
                                                """
                                                {"model": "test-model", "stream": %s, "messages": [
                                                  {"role": "system", "content": "Answer briefly"},
                                                  {"role": "developer", "content": [
                                                    {"type": "text", "text": "Use plain language"},
                                                    {"type": "text", "text": "Define new terms"}
                                                  ]},
                                                  {"role": "DeVeLoPeR", "content": "Use an example"},
                                                  {"role": "user", "content": "Hello"}
                                                ]}
                                                """
                                                        .formatted(streaming)))
                        .andExpect(status().isOk())
                        .andExpect(request().asyncStarted())
                        .andReturn();
        var response = mockMvc.perform(asyncDispatch(pending)).andExpect(status().isOk());
        if (streaming) {
            String body = response.andReturn().getResponse().getContentAsString();
            assertTrue(body.contains("Hello.") && body.contains("[DONE]"), body);
        } else {
            response.andExpect(jsonPath("$.choices[0].message.role").value("assistant"))
                    .andExpect(jsonPath("$.choices[0].message.content").value("Hello."));
        }

        ArgumentCaptor<List<Msg>> captor = ArgumentCaptor.forClass(List.class);
        verify(model).stream(captor.capture(), anyList(), any());
        List<Msg> messages = captor.getValue();
        assertEquals(
                List.of(MsgRole.SYSTEM, MsgRole.USER),
                messages.stream().map(Msg::getRole).toList());
        assertEquals(
                List.of(
                        "Server prompt",
                        "Answer briefly",
                        "Use plain language",
                        "Define new terms",
                        "Use an example"),
                messages.get(0).getContent().stream()
                        .map(c -> assertInstanceOf(TextBlock.class, c).getText())
                        .toList());
        assertEquals("Hello", messages.get(1).getTextContent());
    }

    @ParameterizedTest
    @CsvSource({"false,system", "true,DeVeLoPeR"})
    void shouldRejectInstructionsAfterConversationStarts(boolean streaming, String role)
            throws Exception {
        mockMvc.perform(
                        post(ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .accept(
                                        streaming
                                                ? MediaType.TEXT_EVENT_STREAM
                                                : MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"model": "test-model", "stream": %s, "messages": [
                                          {"role": "user", "content": "Hello"},
                                          {"role": "%s", "content": "Use an example"}
                                        ]}
                                        """
                                                .formatted(streaming, role)))
                .andExpect(status().isBadRequest())
                .andExpect(
                        status().reason(
                                        "system and developer messages must precede conversation"
                                                + " messages"));
        verifyNoInteractions(agent);
    }

    @Test
    void shouldRejectNonTextInstructionContentBeforeCallingAgent() throws Exception {
        mockMvc.perform(
                        post(ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"model": "test-model", "messages": [
                                          {"role": "developer", "content": [
                                            {"type": "image_url", "image_url": {
                                              "url": "data:image/png;base64,iVBORw0KGgo="}}
                                          ]},
                                          {"role": "user", "content": "Hello"}
                                        ]}
                                        """))
                .andExpect(status().isBadRequest())
                .andExpect(
                        status().reason(
                                        "SYSTEM message may only contain text blocks, got"
                                                + " ImageBlock"));
        verifyNoInteractions(agent);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"role\":\"system\"}",
                "{\"role\":\"developer\",\"content\":null}",
                "{\"role\":\"developer\",\"content\":[]}"
            })
    void shouldRejectMissingInstructionContent(String instruction) throws Exception {
        mockMvc.perform(
                        post(ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"model":"test-model","messages":[%s,{"role":"user","content":"Hello"}]}
                                        """
                                                .formatted(instruction)))
                .andExpect(status().isBadRequest())
                .andExpect(status().reason("system and developer messages require content"));
        verifyNoInteractions(agent);
    }

    @ParameterizedTest
    @CsvSource({
        "false,false,absent",
        "true,true,absent",
        "true,false,absent",
        "false,false,[]",
        "true,true,[]",
        "true,false,[]",
        "false,false,null",
        "false,false,'\" \"'"
    })
    void shouldRejectInstructionsWithoutConversationContent(
            boolean streaming, boolean acceptSse, String content) throws Exception {
        String conversation =
                content.equals("absent") ? "" : ",{\"role\":\"user\",\"content\":" + content + "}";
        mockMvc.perform(
                        post(ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .accept(
                                        acceptSse
                                                ? MediaType.TEXT_EVENT_STREAM
                                                : MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"model":"test-model","stream":%s,"messages":[{"role":"developer","content":"Say hello"}%s]}
                                        """
                                                .formatted(streaming, conversation)))
                .andExpect(status().isBadRequest())
                .andExpect(
                        status().reason(
                                        "At least one conversation message with content is"
                                                + " required"))
                .andExpect(request().asyncNotStarted());
        verifyNoInteractions(agent);
    }

    @ParameterizedTest
    @CsvSource({
        "false,false,tool",
        "true,true,tool",
        "true,false,tool",
        "false,false,assistant",
        "true,true,assistant",
        "true,false,assistant",
        "false,false,missingFunction",
        "true,true,missingFunction",
        "true,false,missingFunction"
    })
    void shouldRejectIncompleteToolMessagesEvenAfterValidText(
            boolean streaming, boolean acceptSse, String role) throws Exception {
        String incompleteMessage =
                switch (role) {
                    case "tool" -> "{\"role\":\"tool\",\"content\":[]}";
                    case "missingFunction" -> "{\"role\":\"assistant\",\"tool_calls\":[{}]}";
                    default -> "{\"role\":\"assistant\",\"tool_calls\":[{\"function\":{}}]}";
                };
        mockMvc.perform(
                        post(ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .accept(
                                        acceptSse
                                                ? MediaType.TEXT_EVENT_STREAM
                                                : MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"model":"test-model","stream":%s,"messages":[
                                          {"role":"developer","content":"Say hello"},
                                          {"role":"user","content":"Continue"},%s
                                        ]}
                                        """
                                                .formatted(streaming, incompleteMessage)))
                .andExpect(status().isBadRequest())
                .andExpect(request().asyncNotStarted());
        verifyNoInteractions(agent);
    }

    @ParameterizedTest
    @CsvSource({
        "false,false,unknown,",
        "false,false,unknown,lookup",
        "true,true,unknown,lookup",
        "true,false,unknown,lookup",
        "false,false,call-1,other",
        "true,true,call-1,other",
        "true,false,call-1,other"
    })
    void shouldRejectUnmatchedOrConflictingToolResult(
            boolean streaming, boolean acceptSse, String id, String name) throws Exception {
        String explicitName = name == null ? "" : "\"name\":\"" + name + "\",";
        mockMvc.perform(
                        post(ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .accept(
                                        acceptSse
                                                ? MediaType.TEXT_EVENT_STREAM
                                                : MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"model":"test-model","stream":%s,"messages":[%s,
                                          {"role":"tool","tool_call_id":"%s",%s"content":""}
                                        ]}
                                        """
                                                .formatted(
                                                        streaming, LOOKUP_CALL, id, explicitName)))
                .andExpect(status().isBadRequest())
                .andExpect(request().asyncNotStarted());
        verifyNoInteractions(agent);
    }

    @ParameterizedTest
    @CsvSource({
        "false,unfinished", "true,unfinished",
        "false,interrupted", "true,interrupted",
        "false,duplicate", "true,duplicate"
    })
    void shouldRejectInvalidToolBatch(boolean streaming, String scenario) throws Exception {
        String history =
                switch (scenario) {
                    case "unfinished" -> PARALLEL_CALLS + "," + LOOKUP_RESULT;
                    case "interrupted" ->
                            LOOKUP_CALL
                                    + ", {\"role\":\"user\",\"content\":\"next\"},"
                                    + LOOKUP_RESULT;
                    case "duplicate" ->
                            PARALLEL_CALLS.replace("call-2", "call-1") + "," + LOOKUP_RESULT;
                    default -> throw new AssertionError(scenario);
                };
        mockMvc.perform(
                        post(ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .accept(
                                        streaming
                                                ? MediaType.TEXT_EVENT_STREAM
                                                : MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"model":"test-model","stream":%s,"messages":[%s]}
                                        """
                                                .formatted(streaming, history)))
                .andExpect(status().isBadRequest())
                .andExpect(request().asyncNotStarted());
        verifyNoInteractions(agent);
    }

    @Test
    void shouldForwardOutOfOrderToolResultsWithTheirCallIds() throws Exception {
        when(agent.call(anyList()))
                .thenReturn(
                        Mono.just(
                                Msg.builder().role(MsgRole.ASSISTANT).textContent("Done").build()));
        MvcResult pending =
                mockMvc.perform(
                                post(ENDPOINT)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                """
                                                {"model":"test-model","messages":[
                                                  {"role":"developer","content":"Continue"},
                                                  %s,{"role":"tool","tool_call_id":"call-2","content":"ok"},%s
                                                ]}
                                                """
                                                        .formatted(PARALLEL_CALLS, LOOKUP_RESULT)))
                        .andExpect(request().asyncStarted())
                        .andReturn();
        mockMvc.perform(asyncDispatch(pending))
                .andExpect(jsonPath("$.choices[0].message.content").value("Done"));
        ArgumentCaptor<List<Msg>> captor = ArgumentCaptor.captor();
        verify(agent).call(captor.capture());
        List<Msg> messages = captor.getValue();
        assertEquals(
                List.of(MsgRole.ASSISTANT, MsgRole.TOOL, MsgRole.TOOL),
                messages.stream().map(Msg::getRole).toList());
        ToolResultBlock firstResult = messages.get(1).getFirstContentBlock(ToolResultBlock.class);
        assertEquals("call-2", firstResult.getId());
        assertEquals("search", firstResult.getName());
        ToolResultBlock result = messages.get(2).getFirstContentBlock(ToolResultBlock.class);
        assertEquals("call-1", result.getId());
        assertEquals("lookup", result.getName());
        assertEquals("", assertInstanceOf(TextBlock.class, result.getOutput().get(0)).getText());
    }

    @ParameterizedTest
    @CsvSource({
        "false,false,[]",
        "true,true,[]",
        "true,false,[]",
        "false,false,[null]",
        "true,true,[null]",
        "true,false,[null]"
    })
    void shouldRejectEmptyMessagesBeforeResponding(
            boolean streaming, boolean acceptSse, String messages) throws Exception {
        mockMvc.perform(
                        post(ENDPOINT)
                                .contentType(MediaType.APPLICATION_JSON)
                                .accept(
                                        acceptSse
                                                ? MediaType.TEXT_EVENT_STREAM
                                                : MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"model":"test-model","stream":%s,"messages":%s}
                                        """
                                                .formatted(streaming, messages)))
                .andExpect(status().isBadRequest())
                .andExpect(request().asyncNotStarted());
        verifyNoInteractions(agent);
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
                                                  {"role": "developer", "content": "Describe the image"},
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
