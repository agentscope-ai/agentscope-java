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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

class SseEchoRoundTripTest {
    @Test
    @Timeout(60)
    void brainReturnsTheRemoteToolOutput(@TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/hands/");
        var brain =
                new SseEchoProperties(endpoint, directory.resolve("brain"), Duration.ofSeconds(45));
        var hands =
                new SseEchoProperties(endpoint, directory.resolve("hands"), Duration.ofSeconds(45));
        var app = new SseEchoHandsApplication();
        try (var ledger = app.ledger(hands);
                var worker = app.worker(hands, ledger)) {
            worker.start();
            assertEquals("echo: hello from Brain", SseEchoBrainApplication.runTurn(brain, server));
        }
    }
}
