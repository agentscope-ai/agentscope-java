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
package io.agentscope.spring.boot.chat.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.chat.completions.builder.ChatCompletionsResponseBuilder;
import io.agentscope.core.chat.completions.converter.ChatMessageConverter;
import io.agentscope.core.chat.completions.model.ChatMessage;
import io.agentscope.core.chat.completions.streaming.ChatCompletionsStreamingAdapter;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.URLSource;
import io.agentscope.spring.boot.chat.service.ChatCompletionsStreamingService;
import io.agentscope.spring.boot.chat.web.ChatCompletionsController;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Tests for {@link ChatCompletionsWebAutoConfiguration}.
 *
 * <p>These tests verify that the auto-configuration creates the expected beans under different
 * property setups.
 */
class ChatCompletionsWebAutoConfigurationTest {

    private final WebApplicationContextRunner contextRunner =
            new WebApplicationContextRunner()
                    .withConfiguration(
                            AutoConfigurations.of(ChatCompletionsWebAutoConfiguration.class))
                    .withBean(
                            ReActAgent.class, () -> ReActAgent.builder().name("testAgent").build())
                    .withPropertyValues(
                            "agentscope.chat-completions.enabled=true",
                            "agentscope.chat-completions.base-path=/v1/chat/completions",
                            "agentscope.dashscope.api-key=test-api-key",
                            "agentscope.agent.enabled=true");

    @Test
    void shouldCreateDefaultBeansWhenEnabled() {
        contextRunner.run(
                context -> {
                    assertTrue(context.containsBean("chatMessageConverter"));
                    assertTrue(context.containsBean("chatCompletionsResponseBuilder"));
                    assertTrue(context.containsBean("chatCompletionsStreamingAdapter"));
                    assertTrue(context.containsBean("chatCompletionsStreamingService"));
                    assertTrue(context.containsBean("chatCompletionsController"));
                    assertNotNull(context.getBean(ChatMessageConverter.class));
                    assertNotNull(context.getBean(ChatCompletionsResponseBuilder.class));
                    assertNotNull(context.getBean(ChatCompletionsStreamingAdapter.class));
                    assertNotNull(context.getBean(ChatCompletionsStreamingService.class));
                    assertNotNull(context.getBean(ChatCompletionsController.class));
                });
    }

    @Test
    void shouldBindChatCompletionsProperties() {
        contextRunner
                .withPropertyValues(
                        "agentscope.chat-completions.enabled=true",
                        "agentscope.chat-completions.base-path=/api/chat")
                .run(
                        context -> {
                            // ChatCompletionsProperties bean name may vary - check by type
                            assertNotNull(context.getBean(ChatCompletionsProperties.class));
                            ChatCompletionsProperties properties =
                                    context.getBean(ChatCompletionsProperties.class);
                            assertTrue(properties.isEnabled());
                            assertEquals("/api/chat", properties.getBasePath());
                        });
    }

    @Test
    void shouldCreateControllerWithDefaultBasePath() {
        contextRunner
                .withPropertyValues("agentscope.chat-completions.enabled=true")
                .run(
                        context -> {
                            assertTrue(context.containsBean("chatCompletionsController"));
                            ChatCompletionsProperties properties =
                                    context.getBean(ChatCompletionsProperties.class);
                            assertEquals("/v1/chat/completions", properties.getBasePath());
                        });
    }

    @Test
    void shouldBindModelsPathAndModels() {
        contextRunner
                .withPropertyValues(
                        "agentscope.chat-completions.models-path=/api/models",
                        "agentscope.chat-completions.models[0]=model-a",
                        "agentscope.chat-completions.models[1]=model-b")
                .run(
                        context -> {
                            ChatCompletionsProperties properties =
                                    context.getBean(ChatCompletionsProperties.class);
                            assertEquals("/api/models", properties.getModelsPath());
                            assertEquals(List.of("model-a", "model-b"), properties.getModels());
                        });
    }

    @Test
    void shouldNotCreateControllerWhenDisabled() {
        contextRunner
                .withPropertyValues("agentscope.chat-completions.enabled=false")
                .run(
                        context -> {
                            assertFalse(context.containsBean("chatCompletionsController"));
                            assertFalse(context.containsBean("chatCompletionsStreamingService"));
                        });
    }

    @Test
    void shouldServeModelsAtConfiguredModelsPath() {
        new WebApplicationContextRunner()
                .withConfiguration(
                        AutoConfigurations.of(
                                WebMvcAutoConfiguration.class,
                                ChatCompletionsWebAutoConfiguration.class))
                .withBean(ReActAgent.class, () -> ReActAgent.builder().name("testAgent").build())
                .withPropertyValues(
                        "agentscope.chat-completions.enabled=true",
                        "agentscope.chat-completions.models-path=/api/models",
                        "agentscope.chat-completions.models[0]=model-a")
                .run(
                        context -> {
                            MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
                            mockMvc.perform(get("/api/models"))
                                    .andExpect(status().isOk())
                                    .andExpect(jsonPath("$.object").value("list"))
                                    .andExpect(jsonPath("$.data[0].id").value("model-a"))
                                    .andExpect(jsonPath("$.data[0].owned_by").value("agentscope"));
                            mockMvc.perform(get("/v1/models")).andExpect(status().isNotFound());
                        });
    }

    @Test
    void shouldRejectRemoteImageUrlsByDefault() {
        contextRunner.run(
                context -> {
                    assertFalse(
                            context.getBean(ChatCompletionsProperties.class)
                                    .isAllowRemoteImageUrls());
                    ChatMessageConverter converter = context.getBean(ChatMessageConverter.class);
                    List<ChatMessage> messages = List.of(remoteImageMessage());
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> converter.convertMessages(messages));
                });
    }

    @Test
    void shouldAcceptRemoteImageUrlsWhenEnabled() {
        contextRunner
                .withPropertyValues("agentscope.chat-completions.allow-remote-image-urls=true")
                .run(
                        context -> {
                            List<Msg> converted =
                                    context.getBean(ChatMessageConverter.class)
                                            .convertMessages(List.of(remoteImageMessage()));
                            ImageBlock image =
                                    assertInstanceOf(
                                            ImageBlock.class, converted.get(0).getContent().get(0));
                            assertInstanceOf(URLSource.class, image.getSource());
                        });
    }

    private static ChatMessage remoteImageMessage() throws Exception {
        return new ObjectMapper()
                .readValue(
                        """
                        {"role": "user", "content": [
                          {"type": "image_url", "image_url": {
                            "url": "https://example.com/cat.png"}}
                        ]}
                        """,
                        ChatMessage.class);
    }
}
