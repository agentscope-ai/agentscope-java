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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.a2a.agent.A2aAgent;
import io.agentscope.core.a2a.agent.card.WellKnownAgentCardResolver;
import io.agentscope.core.a2a.server.AgentScopeA2aServer;
import io.agentscope.core.a2a.server.transport.DeploymentProperties;
import io.agentscope.core.message.UserMessage;
import io.agentscope.spring.boot.a2a.controller.NamedAgentController;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(
        classes = NamedAgentHttpTest.Application.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class NamedAgentHttpTest {
    private static final int PORT = A2aHttpEndToEndTest.findFreePort();
    private static final String BASE_URL = "http://127.0.0.1:" + PORT;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @DynamicPropertySource
    static void serverProperties(DynamicPropertyRegistry registry) {
        registry.add("server.port", () -> PORT);
        registry.add("server.address", () -> "127.0.0.1");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Application {
        @Bean
        AgentScopeA2aServer orders() {
            return server("orders");
        }

        @Bean
        AgentScopeA2aServer billing() {
            return server("billing");
        }

        @Bean
        NamedAgentController routes(
                @Qualifier("orders") AgentScopeA2aServer orders,
                @Qualifier("billing") AgentScopeA2aServer billing) {
            return new NamedAgentController(Map.of("orders", orders, "billing", billing));
        }

        private AgentScopeA2aServer server(String name) {
            var runner =
                    new A2aHttpEndToEndTest.ScriptedAgentRunner() {
                        @Override
                        public String getAgentName() {
                            return name;
                        }
                    };
            runner.script(messages -> A2aHttpEndToEndTest.reply(name, name + " stream"));
            return AgentScopeA2aServer.builder(runner)
                    .deploymentProperties(
                            new DeploymentProperties("127.0.0.1", PORT, "/agents/" + name))
                    .build();
        }
    }

    @Test
    void discoversAndStreamsEachAgentAtItsAdvertisedUrl() {
        for (String name : new String[] {"orders", "billing"}) {
            var resolver =
                    WellKnownAgentCardResolver.builder()
                            .baseUrl(BASE_URL)
                            .relativeCardPath("/agents/" + name + "/.well-known/agent-card.json")
                            .build();
            var card = resolver.getAgentCard(name);
            assertThat(card.name()).isEqualTo(name);
            assertThat(card.supportedInterfaces().get(0).url())
                    .isEqualTo(BASE_URL + "/agents/" + name);
            var agent = A2aAgent.builder().name(name).agentCard(card).build();
            assertThat(agent.call(new UserMessage("hi")).block(TIMEOUT).getTextContent())
                    .isEqualTo(name + " stream");
        }
    }

    @Test
    void tasksStayWithTheSelectedServer() throws Exception {
        String send =
                """
                {"jsonrpc":"2.0","id":"1","method":"SendMessage",
                  "params":{"message":{"messageId":"m1","role":"ROLE_USER","parts":[{"text":"hi"}]},
                  "configuration":{"returnImmediately":true}}}
                """;
        var json = new ObjectMapper();
        String result = post("orders", send).body();
        var task = json.readTree(result).at("/result/task");
        String id = task.path("id").asText();
        assertThat(id).as(result).isNotBlank();
        String get =
                """
                {"jsonrpc":"2.0","id":"2","method":"GetTask","params":{"id":"%s"}}
                """
                        .formatted(id);
        assertThat(json.readTree(post("orders", get).body()).at("/result/id").asText())
                .isEqualTo(id);
        assertThat(json.readTree(post("billing", get).body()).at("/error/code").asInt())
                .isEqualTo(new TaskNotFoundError().getCode());
    }

    @Test
    void unknownAgentDoesNotFallBackToAnotherServer() throws Exception {
        var request =
                HttpRequest.newBuilder(
                                URI.create(
                                        BASE_URL + "/agents/missing/.well-known/agent-card.json"))
                        .timeout(TIMEOUT)
                        .build();
        assertThat(HTTP.send(request, HttpResponse.BodyHandlers.ofString()).statusCode())
                .isEqualTo(404);
        assertThat(post("missing", "{}").statusCode()).isEqualTo(404);
    }

    private HttpResponse<String> post(String name, String body) throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create(BASE_URL + "/agents/" + name))
                        .timeout(TIMEOUT)
                        .header("Content-Type", "application/json")
                        .header("A2A-Version", "1.0")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
