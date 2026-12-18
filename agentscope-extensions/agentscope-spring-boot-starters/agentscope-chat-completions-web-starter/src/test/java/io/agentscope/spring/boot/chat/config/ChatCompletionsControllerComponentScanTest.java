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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.chat.completions.builder.ChatCompletionsResponseBuilder;
import io.agentscope.core.chat.completions.converter.ChatMessageConverter;
import io.agentscope.core.chat.completions.converter.OpenAIToolConverter;
import io.agentscope.core.chat.completions.model.ModelListResponse;
import io.agentscope.core.chat.completions.streaming.ChatCompletionsStreamingAdapter;
import io.agentscope.core.model.Model;
import io.agentscope.spring.boot.chat.service.ChatCompletionsStreamingService;
import io.agentscope.spring.boot.chat.web.ChatCompletionsController;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

/** Regression tests for Spring component scanning of {@link ChatCompletionsController}. */
@DisplayName("ChatCompletionsController Component Scan Tests")
class ChatCompletionsControllerComponentScanTest {

    @Test
    @DisplayName("Should use five-argument constructor when only original dependencies are beans")
    void shouldUseFiveArgumentConstructorWhenOnlyOriginalDependenciesProvided() {
        try (AnnotationConfigApplicationContext context =
                new AnnotationConfigApplicationContext(ScannedDependenciesConfig.class)) {
            ChatCompletionsController controller = context.getBean(ChatCompletionsController.class);

            assertEquals(List.of("fallback-model"), modelIds(controller.listModels()));
        }
    }

    @Test
    @DisplayName("Should use six-argument constructor when properties bean is present")
    void shouldUseSixArgumentConstructorWhenPropertiesBeanPresent() {
        try (AnnotationConfigApplicationContext context =
                new AnnotationConfigApplicationContext()) {
            context.register(ScannedDependenciesConfig.class);
            context.registerBean(
                    ChatCompletionsProperties.class,
                    () -> {
                        ChatCompletionsProperties properties = new ChatCompletionsProperties();
                        properties.setModels(List.of("configured-a", "configured-b"));
                        return properties;
                    });
            context.refresh();

            ChatCompletionsController controller = context.getBean(ChatCompletionsController.class);

            assertEquals(
                    List.of("configured-a", "configured-b"), modelIds(controller.listModels()));
        }
    }

    private static List<String> modelIds(ModelListResponse response) {
        return response.getData().stream().map(info -> info.getId()).toList();
    }

    @Configuration
    @ComponentScan(basePackageClasses = ChatCompletionsController.class)
    static class ScannedDependenciesConfig {

        @Bean
        ChatMessageConverter chatMessageConverter() {
            return new ChatMessageConverter();
        }

        @Bean
        OpenAIToolConverter openAIToolConverter() {
            return new OpenAIToolConverter();
        }

        @Bean
        ChatCompletionsResponseBuilder chatCompletionsResponseBuilder() {
            return new ChatCompletionsResponseBuilder();
        }

        @Bean
        ChatCompletionsStreamingAdapter chatCompletionsStreamingAdapter() {
            return new ChatCompletionsStreamingAdapter();
        }

        @Bean
        ChatCompletionsStreamingService chatCompletionsStreamingService(
                ChatCompletionsStreamingAdapter adapter) {
            return new ChatCompletionsStreamingService(adapter);
        }

        @Bean
        ReActAgent reActAgent() {
            Model model = mock(Model.class);
            when(model.getModelName()).thenReturn("fallback-model");
            ReActAgent agent = mock(ReActAgent.class);
            when(agent.getModel(null)).thenReturn(model);
            return agent;
        }
    }
}
