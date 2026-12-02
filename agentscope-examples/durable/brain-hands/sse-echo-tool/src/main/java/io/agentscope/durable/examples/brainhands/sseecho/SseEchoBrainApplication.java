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
package io.agentscope.durable.examples.brainhands.sseecho;

import com.sun.net.httpserver.HttpServer;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.extensions.durable.http.SseHandsExecutor;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.net.InetSocketAddress;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

@SpringBootConfiguration
@EnableAutoConfiguration
@EnableConfigurationProperties(SseEchoProperties.class)
public class SseEchoBrainApplication {
    public static void main(String[] args) {
        var app = new SpringApplication(SseEchoBrainApplication.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        try (var ignored = app.run(args)) {
            // The runner waits for the remote result before returning.
        }
    }

    @Bean
    ApplicationRunner brain(SseEchoProperties config) {
        return args -> {
            var endpoint = config.endpoint();
            var server =
                    HttpServer.create(
                            new InetSocketAddress(endpoint.getHost(), endpoint.getPort()), 0);
            System.out.println("Brain received: " + runTurn(config, server));
        };
    }

    static String runTurn(SseEchoProperties config, HttpServer server) throws Exception {
        var threads = Executors.newCachedThreadPool();
        var remote = new SseHandsExecutor();
        try (var backend = LocalBackend.open(config.directory("brain"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness("echo", "v1", EchoAgent.adapter())
                                .executor("hands", remote)
                                .build()) {
            // A result POST must be able to run while the command stream stays open.
            server.setExecutor(threads);
            server.createContext(
                    config.endpoint().getPath(),
                    remote.handler(
                            (exchange, operation, session) -> {
                                if (!exchange.getRemoteAddress().getAddress().isLoopbackAddress()
                                        || session != null && !"demo".equals(session.namespace()))
                                    throw new SecurityException("Local demo Sessions only");
                            }));
            server.start();
            System.out.println("Brain listening at " + config.endpoint());
            runtime.start();
            var session = runtime.createSession(new SessionKey("demo", "conversation"), "echo");
            var turn = session.submit(UUID.randomUUID().toString(), "Echo hello from Brain");
            var result = turn.await(config.timeout()).toCompletableFuture().get();
            if (result.status() != TurnStatus.SUCCEEDED)
                throw new IllegalStateException("Echo turn failed: " + result);
            return result.output().required("content").required(0).required("text").asText();
        } finally {
            server.stop(0);
            threads.shutdownNow();
        }
    }
}
