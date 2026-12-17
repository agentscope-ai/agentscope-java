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

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agui.adapter.AguiAdapterConfig;
import io.agentscope.core.agui.adapter.AguiAgentAdapterFactory;
import io.agentscope.core.agui.adapter.strategy.AgentEventConverter;
import io.agentscope.core.agui.adapter.strategy.AguiEventEnricher;
import io.agentscope.core.agui.registry.AguiAgentRegistry;
import io.agentscope.core.agui.runtime.AguiRequestBodyParser;
import io.agentscope.core.agui.runtime.AguiRuntimeContextResolver;
import io.agentscope.spring.boot.agui.common.AguiProperties;
import io.agentscope.spring.boot.agui.common.ThreadSessionManager;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Spring Boot auto-configuration for AG-UI MVC integration.
 *
 * <p>This auto-configuration provides:
 * <ul>
 *   <li>AguiAgentRegistry bean for managing agents</li>
 *   <li>AguiMvcController bean for handling requests</li>
 *   <li>AguiRestController bean for exposing endpoints</li>
 * </ul>
 *
 * <p>To use this auto-configuration, simply add the dependency to your project
 * and register your agents with the AguiAgentRegistry.
 */
@AutoConfiguration
@ConditionalOnClass({SseEmitter.class, Agent.class})
@ConditionalOnBean(AguiAgentRegistry.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableConfigurationProperties(AguiProperties.class)
public class AgentscopeAguiMvcAutoConfiguration {

    /**
     * Creates the thread session manager bean.
     *
     * @param props The configuration properties
     * @return A new ThreadSessionManager
     */
    @Bean
    @ConditionalOnMissingBean
    public ThreadSessionManager threadSessionManager(AguiProperties props) {
        return new ThreadSessionManager(
                props.getMaxThreadSessions(), props.getSessionTimeoutMinutes());
    }

    /**
     * Creates the default AG-UI request body parser bean.
     *
     * <p>The parser decodes request bodies with AgentScope's Jackson 2 codec so that Spring Boot
     * 4's Jackson 3 converters do not touch AG-UI's Jackson 2-annotated models. Applications can
     * override this bean to customize request body parsing.
     *
     * @return A new AguiRequestBodyParser
     */
    @Bean
    @ConditionalOnMissingBean
    public AguiRequestBodyParser aguiRequestBodyParser() {
        return new AguiRequestBodyParser();
    }

    /**
     * Registers the raw SSE JSON converter with Spring MVC ahead of the general JSON converters.
     *
     * <p>Uses the MVC configurer hooks instead of relying only on Boot's converter-bean
     * collection, so the converter is also installed under {@code @EnableWebMvc} or a custom
     * converter list. The legacy list hook covers configurers that replace the default list
     * outright.
     *
     * @return the MVC configurer that installs the raw SSE JSON converter
     */
    @Bean
    @ConditionalOnMissingBean(name = "aguiRawSseJsonMessageConverterConfigurer")
    public WebMvcConfigurer aguiRawSseJsonMessageConverterConfigurer() {
        RawSseJsonHttpMessageConverter converter = new RawSseJsonHttpMessageConverter();
        return new WebMvcConfigurer() {
            @Override
            public void configureMessageConverters(HttpMessageConverters.ServerBuilder builder) {
                builder.addCustomConverter(converter);
            }

            @Override
            @SuppressWarnings({"deprecation", "removal"})
            public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
                converters.removeIf(RawSseJsonHttpMessageConverter.class::isInstance);
                converters.add(0, converter);
            }
        };
    }

    /**
     * Creates the AG-UI MVC controller bean.
     *
     * @param registry The agent registry
     * @param sessionManager The thread session manager
     * @param props The configuration properties
     * @return A new AguiMvcController
     */
    @Bean
    @ConditionalOnMissingBean
    public AguiMvcController aguiMvcController(
            AguiAgentRegistry registry,
            ThreadSessionManager sessionManager,
            AguiProperties props,
            ObjectProvider<AgentEventConverter> eventConvertersProvider,
            ObjectProvider<AguiEventEnricher> eventEnrichersProvider,
            ObjectProvider<AguiRuntimeContextResolver> runtimeContextResolverProvider,
            ObjectProvider<AguiAgentAdapterFactory> adapterFactoryProvider,
            ObjectProvider<RequestMappingHandlerAdapter> handlerAdapterProvider) {
        AguiAdapterConfig config =
                AguiAdapterConfig.builder()
                        .toolMergeMode(props.getDefaultToolMergeMode())
                        .runTimeout(props.getRunTimeout())
                        .emitStateEvents(props.isEmitStateEvents())
                        .emitToolCallArgs(props.isEmitToolCallArgs())
                        .emitTokenUsage(props.isEmitTokenUsage())
                        .enableReasoning(props.isEnableReasoning())
                        .emitRunFinishedAfterError(props.isEmitRunFinishedAfterError())
                        .defaultAgentId(props.getDefaultAgentId())
                        .eventConverters(eventConvertersProvider.orderedStream().toList())
                        .eventEnrichers(eventEnrichersProvider.orderedStream().toList())
                        .build();

        return AguiMvcController.builder()
                .agentRegistry(registry)
                .sessionManager(sessionManager)
                .serverSideMemory(props.isServerSideMemory())
                .agentIdHeader(props.getAgentIdHeader())
                .sseTimeout(props.getSseTimeout())
                .interruptOnDisconnect(props.isInterruptOnDisconnect())
                .streamToolCallResultJson(rawSseJsonStreamingAvailable(handlerAdapterProvider))
                .runtimeContextResolver(runtimeContextResolverProvider.getIfAvailable())
                .adapterFactory(adapterFactoryProvider.getIfAvailable())
                .config(config)
                .build();
    }

    private static BooleanSupplier rawSseJsonStreamingAvailable(
            ObjectProvider<RequestMappingHandlerAdapter> handlerAdapterProvider) {
        return () -> {
            RequestMappingHandlerAdapter adapter = handlerAdapterProvider.getIfUnique();
            return adapter != null
                    && adapter.getMessageConverters().stream()
                            .anyMatch(RawSseJsonHttpMessageConverter.class::isInstance);
        };
    }

    /**
     * Creates the REST controller for AG-UI endpoints.
     *
     * @param aguiMvcController The AG-UI MVC controller
     * @param props The configuration properties
     * @return A new AguiRestController
     */
    @Bean
    @ConditionalOnMissingBean
    public AguiRestController aguiRestController(
            AguiMvcController aguiMvcController,
            AguiProperties props,
            AguiRequestBodyParser requestBodyParser) {
        return new AguiRestController(
                aguiMvcController,
                props.getPathPrefix(),
                props.isEnablePathRouting(),
                requestBodyParser);
    }
}
