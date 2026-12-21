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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.worker.SseHandsWorker;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.reactive.context.ReactiveWebServerApplicationContext;

@DisabledOnOs(OS.WINDOWS)
class SandboxTestRoundTripTest {
    @Test
    @Timeout(60)
    void brainReturnsTheRemoteToolOutput(@TempDir Path directory) throws Exception {
        try (var brain =
                (ReactiveWebServerApplicationContext)
                        new SpringApplicationBuilder(SandboxTestBrainApplication.class)
                                .web(WebApplicationType.REACTIVE)
                                .run(
                                        "--server.port=0",
                                        "--durable.sse-sandbox-tests.data-directory="
                                                + directory.resolve("brain"),
                                        "--durable.sse-sandbox-tests.timeout=45s")) {
            var config = brain.getBean(SandboxTestProperties.class);
            var runtime = brain.getBean(DurableRuntime.class);
            runtime.start();
            var endpoint = "http://127.0.0.1:" + brain.getWebServer().getPort() + "/hands/";
            try (var hands =
                    new SpringApplicationBuilder(SandboxTestHandsApplication.class)
                            .web(WebApplicationType.NONE)
                            .run(
                                    "--durable.sse-sandbox-tests.endpoint=" + endpoint,
                                    "--durable.sse-sandbox-tests.data-directory="
                                            + directory.resolve("hands"))) {
                String output = SandboxTestBrainApplication.runTurn(runtime, config);
                assertTrue(output.contains("2 tests in calculations.square"), output);
                assertTrue(output.contains("Test passed."), output);
                assertEquals(1, hands.getBean(SseHandsWorker.class).statistics(10).scanned());
            }
        }
    }
}
