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
package io.agentscope.durable.examples.brainhands.mcp;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.ExecutionMessages.Command;
import io.agentscope.durable.worker.HandsToolResolver;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.agentscope.extensions.durable.mcp.McpConnections;
import io.agentscope.extensions.durable.mcp.McpExecutor;
import io.agentscope.extensions.durable.rocketmq.RocketMqWorker;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;

/** Hands owns the connection to the MCP service and the execution ledger. */
public final class McpHandsExample implements ApplicationRunner {
    private final McpToolProperties properties;

    public McpHandsExample(McpToolProperties properties) {
        this.properties = properties;
    }

    Path dataDirectory() {
        return properties.getDataDirectory() == null
                ? Path.of("durable-mcp-tool-data", "hands")
                : properties.getDataDirectory();
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        properties.validate();
        Files.createDirectories(dataDirectory());
        var config =
                ClientConfiguration.newBuilder().setEndpoints(properties.getEndpoint()).build();
        try (var records = JdbcRecordStore.sqlite(dataDirectory().resolve("hands.db"));
                var connections = new McpConnections();
                var worker =
                        RocketMqWorker.builder()
                                .resolver("hands", resolver(connections))
                                .recordStore(records)
                                .clientConfiguration(config)
                                .authorize(this::authorize)
                                .build()) {
            var stopped = new CountDownLatch(1);
            var hook =
                    new Thread(
                            () -> {
                                try {
                                    worker.close();
                                } finally {
                                    stopped.countDown();
                                }
                            },
                            "mcp-tool-hands-shutdown");
            Runtime.getRuntime().addShutdownHook(hook);
            try {
                worker.start();
                System.out.println("mcp-tool hands ready");
                stopped.await();
            } finally {
                try {
                    Runtime.getRuntime().removeShutdownHook(hook);
                } catch (IllegalStateException shuttingDown) {
                    // JVM shutdown already owns the hook.
                }
            }
        }
    }

    void authorize(Command command) {
        ExecutionMessages.validate(command);
        var request = command.request();
        if (!properties.getNamespace().equals(request.session().namespace()))
            throw new SecurityException("Unexpected Session namespace");
        McpContract.SERVICE_STATUS.verify(request);
    }

    HandsToolResolver resolver(McpConnections connections) {
        var binding = McpContract.SERVICE_STATUS;
        var server = binding.target().required("server").required("name").asText();
        var configuration =
                DurableJson.value(Map.of("name", server, "url", properties.getServerUrl()));
        var executor =
                McpExecutor.pooled(
                        binding,
                        request ->
                                connections.borrow(
                                        request.session().namespace() + "/" + server,
                                        configuration),
                        properties.getTimeout());
        return new HandsToolResolver(Map.of(binding, request -> executor));
    }
}
