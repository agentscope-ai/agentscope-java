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

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.worker.HandsToolResolver;
import io.agentscope.durable.worker.SseHandsWorker;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.agentscope.extensions.durable.sandbox.LocalSandboxClient;
import io.agentscope.extensions.durable.sandbox.SandboxBindings;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.layout.FileEntry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.Resource;

@SpringBootConfiguration
@EnableAutoConfiguration
@EnableConfigurationProperties(SandboxTestProperties.class)
public class SandboxTestHandsApplication {
    public static void main(String[] args) {
        var app = new SpringApplication(SandboxTestHandsApplication.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setKeepAlive(true);
        app.run(args);
    }

    @Bean(destroyMethod = "close")
    JdbcRecordStore ledger(SandboxTestProperties config) {
        return JdbcRecordStore.sqlite(config.directory("hands").resolve("hands.db"));
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    SandboxBindings sandboxes(
            SandboxTestProperties config,
            JdbcRecordStore ledger,
            @Value("classpath:workspace/calculations.py") Resource suite)
            throws IOException {
        var workspace = new WorkspaceSpec();
        workspace
                .getEntries()
                .put(
                        "calculations.py",
                        new FileEntry(suite.getContentAsString(StandardCharsets.UTF_8)));
        var client = new LocalSandboxClient(config.directory("hands").resolve("sandboxes"));
        return SandboxBindings.builder()
                .stateStore(ledger)
                .resolver(binding -> client.target(workspace))
                .build();
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    SseHandsWorker worker(
            SandboxTestProperties config, JdbcRecordStore ledger, SandboxBindings sandboxes) {
        var tool = SandboxTests.RUN_TESTS;
        var resolver =
                new HandsToolResolver(
                        Map.of(
                                tool,
                                request -> {
                                    var session = request.session();
                                    var resource =
                                            new SandboxBindings.Binding(
                                                    session.namespace(),
                                                    session.sessionId(),
                                                    "v1",
                                                    DurableJson.value(Map.of()));
                                    return sandboxes.executor(resource, tool);
                                }));
        return SseHandsWorker.builder(config.endpoint(), "hands", ledger, resolver)
                .authorize(
                        command -> {
                            var request = command.request();
                            if (!"demo".equals(request.session().namespace()))
                                throw new SecurityException("Only demo Sessions are accepted");
                            tool.verify(request);
                            if (!DurableJson.value(Map.of("command", SandboxTests.COMMAND))
                                    .equals(request.call().arguments()))
                                throw new SecurityException(
                                        "Only the workspace test command is allowed");
                        })
                .build();
    }
}
