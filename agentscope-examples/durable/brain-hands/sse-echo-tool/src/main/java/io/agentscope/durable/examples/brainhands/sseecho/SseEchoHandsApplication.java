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

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.Executor;
import io.agentscope.extensions.durable.http.SseHandsWorker;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

@SpringBootConfiguration
@EnableAutoConfiguration
@EnableConfigurationProperties(SseEchoProperties.class)
public class SseEchoHandsApplication {
    public static void main(String[] args) {
        var app = new SpringApplication(SseEchoHandsApplication.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setKeepAlive(true);
        app.run(args);
    }

    @Bean(destroyMethod = "close")
    JdbcRecordStore ledger(SseEchoProperties config) {
        return JdbcRecordStore.sqlite(config.directory("hands").resolve("hands.db"));
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    SseHandsWorker worker(SseEchoProperties config, JdbcRecordStore ledger) {
        var echo = new EchoTool();
        return SseHandsWorker.builder(config.endpoint(), "hands", ledger, request -> echo)
                .authorize(
                        command -> {
                            var request = command.request();
                            if (!"demo".equals(request.session().namespace())
                                    || !"echo".equals(request.call().name()))
                                throw new SecurityException("Only the demo echo tool is available");
                        })
                .build();
    }

    /** Echo is pure, so the same execution always yields the same result after a restart. */
    private static final class EchoTool implements Executor {
        public Capabilities capabilities() {
            return new Capabilities(true, true, true);
        }

        public ExecutionResult startExecution(ExecutionRequest request) {
            System.out.println("Hands executing echo " + request.executionId());
            return query(request, null);
        }

        public ExecutionResult query(ExecutionRequest request, String handle) {
            String message = request.call().arguments().required("message").asText();
            return new ExecutionResult(
                    ExecutionState.SUCCEEDED,
                    request.executionId(),
                    DurableJson.value("echo: " + message),
                    null);
        }

        public ExecutionResult cancel(ExecutionRequest request, String handle) {
            return new ExecutionResult(ExecutionState.CANCELLED, request.executionId(), null, null);
        }
    }
}
