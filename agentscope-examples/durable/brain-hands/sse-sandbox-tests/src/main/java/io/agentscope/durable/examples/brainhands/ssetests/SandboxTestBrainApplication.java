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
package io.agentscope.durable.examples.brainhands.ssetests;

import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.http.DurableWebFlux;
import io.agentscope.durable.http.SseHandsExecutor;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.boot.web.server.reactive.ConfigurableReactiveWebServerFactory;
import org.springframework.boot.web.server.reactive.context.ReactiveWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

@SpringBootConfiguration
@EnableAutoConfiguration
@EnableConfigurationProperties(SandboxTestProperties.class)
public class SandboxTestBrainApplication {
    public static void main(String[] args) throws Exception {
        var app = new SpringApplication(SandboxTestBrainApplication.class);
        app.setWebApplicationType(WebApplicationType.REACTIVE);
        // The demo ends after one Turn, with Hands still listening for more commands.
        app.setDefaultProperties(Map.of("server.shutdown", "immediate"));
        try (var context = app.run(args)) {
            var config = context.getBean(SandboxTestProperties.class);
            var runtime = context.getBean(DurableRuntime.class);
            var endpoint = config.endpoint();
            var server = ((ReactiveWebServerApplicationContext) context).getWebServer();
            runtime.start();
            System.out.printf(
                    "Brain listening at http://%s:%d%s%n",
                    endpoint.getHost(), server.getPort(), endpoint.getPath());
            var result = runTurn(runtime, config);
            System.out.println("Brain completed the sandbox tests.\n" + result);
        }
    }

    @Bean
    WebServerFactoryCustomizer<ConfigurableReactiveWebServerFactory> handsServer(
            SandboxTestProperties config, ServerProperties server) throws UnknownHostException {
        var address = InetAddress.getByName(config.endpoint().getHost());
        return factory -> {
            factory.setAddress(address);
            if (server.getPort() == null) factory.setPort(config.endpoint().getPort());
        };
    }

    @Bean
    SessionBackend brainBackend(SandboxTestProperties config) throws IOException {
        return LocalBackend.open(config.directory("brain"));
    }

    @Bean
    SseHandsExecutor remoteHands() {
        return new SseHandsExecutor();
    }

    @Bean
    DurableRuntime brainRuntime(SessionBackend backend, SseHandsExecutor remote) {
        return DurableRuntime.builder()
                .backend(backend)
                .harness("workspace-tests", "v1", TestAgent.adapter())
                .executor("hands", remote)
                .build();
    }

    @Bean
    RouterFunction<ServerResponse> handsRoutes(
            SandboxTestProperties config, SseHandsExecutor remote) {
        return new DurableWebFlux()
                .hands(
                        config.endpoint().getPath(),
                        remote,
                        (request, operation, session) -> {
                            var address =
                                    request.remoteAddress()
                                            .orElseThrow(SecurityException::new)
                                            .getAddress();
                            if (address == null
                                    || !address.isLoopbackAddress()
                                    || session != null && !"demo".equals(session.namespace()))
                                throw new SecurityException("Local demo Sessions only");
                        });
    }

    static String runTurn(DurableRuntime runtime, SandboxTestProperties config) throws Exception {
        var session =
                runtime.createSession(new SessionKey("demo", "conversation"), "workspace-tests");
        var turn = session.submit(UUID.randomUUID().toString(), "Run the workspace test suite");
        var result = turn.await(config.timeout()).toCompletableFuture().get();
        if (result.status() != TurnStatus.SUCCEEDED)
            throw new IllegalStateException("Sandbox test turn failed: " + result);
        return result.output().required("content").required(0).required("text").asText();
    }
}
