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
package io.agentscope.spring.boot.agui.mvc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agui.registry.AguiAgentRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

class AguiRawSseJsonAutoConfigurationTest {

    private final WebApplicationContextRunner contextRunner =
            new WebApplicationContextRunner()
                    .withConfiguration(
                            AutoConfigurations.of(AgentscopeAguiMvcAutoConfiguration.class))
                    .withUserConfiguration(RegistryConfig.class);

    @Test
    void enablesToolCallResultStreamingWhenConverterIsInstalledAndPinsItsOrder() {
        contextRunner
                .withBean(
                        RequestMappingHandlerAdapter.class,
                        () -> adapterWith(new RawSseJsonHttpMessageConverter()))
                .run(
                        ctx -> {
                            AguiMvcController controller = ctx.getBean(AguiMvcController.class);
                            assertTrue(streamingAvailable(controller));

                            WebMvcConfigurer configurer =
                                    ctx.getBean(
                                            "aguiRawSseJsonMessageConverterConfigurer",
                                            WebMvcConfigurer.class);

                            HttpMessageConverters.ServerBuilder builder =
                                    HttpMessageConverters.forServer().registerDefaults();
                            configurer.configureMessageConverters(builder);
                            List<HttpMessageConverter<?>> built = new ArrayList<>();
                            builder.build().forEach(built::add);
                            assertInstanceOf(RawSseJsonHttpMessageConverter.class, built.get(0));

                            List<HttpMessageConverter<?>> converters = new ArrayList<>();
                            converters.add(new StringHttpMessageConverter());
                            converters.add(0, new RawSseJsonHttpMessageConverter());
                            configurer.extendMessageConverters(converters);
                            assertInstanceOf(
                                    RawSseJsonHttpMessageConverter.class, converters.get(0));
                            assertEquals(2, converters.size());
                        });
    }

    @Test
    void disablesToolCallResultStreamingWhenConverterIsNotInstalled() {
        contextRunner
                .withBean(
                        RequestMappingHandlerAdapter.class,
                        () -> adapterWith(new StringHttpMessageConverter()))
                .run(ctx -> assertFalse(streamingAvailable(ctx.getBean(AguiMvcController.class))));
    }

    private static boolean streamingAvailable(AguiMvcController controller) {
        BooleanSupplier availability =
                (BooleanSupplier)
                        ReflectionTestUtils.getField(controller, "streamToolCallResultJson");
        return availability.getAsBoolean();
    }

    private static RequestMappingHandlerAdapter adapterWith(HttpMessageConverter<?>... converters) {
        RequestMappingHandlerAdapter adapter = mock(RequestMappingHandlerAdapter.class);
        when(adapter.getMessageConverters()).thenReturn(List.of(converters));
        return adapter;
    }

    @Configuration
    static class RegistryConfig {

        @Bean
        AguiAgentRegistry aguiAgentRegistry() {
            return new AguiAgentRegistry();
        }
    }
}
