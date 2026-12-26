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
package io.agentscope.core.embedding.dashscope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.exception.ErrorClassifier;
import io.agentscope.core.exception.ErrorInfo;
import io.agentscope.core.exception.ErrorType;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ExecutionConfig;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DashScopeTextEmbeddingErrorClassificationTest {

    @Test
    void classifiesDashScopeEmbeddingHttpErrorsThroughRealSdk() throws Exception {
        AtomicInteger status = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    try (exchange) {
                        exchange.getRequestBody().readAllBytes();
                        byte[] body =
                                "{\"code\":\"fixture\",\"message\":\"private-dashscope-detail\"}"
                                        .getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(status.get(), body.length);
                        exchange.getResponseBody().write(body);
                    }
                });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
            Duration timeout = Duration.ofSeconds(8);
            DashScopeTextEmbedding embedding =
                    new DashScopeTextEmbedding(
                            "fixture-key",
                            "text-embedding-v3",
                            1024,
                            ExecutionConfig.builder().maxAttempts(1).timeout(timeout).build(),
                            baseUrl);

            for (int code : new int[] {401, 403, 429, 503}) {
                status.set(code);
                ErrorType expected =
                        switch (code) {
                            case 401 -> ErrorType.AUTHENTICATION;
                            case 403 -> ErrorType.PERMISSION;
                            case 429 -> ErrorType.RATE_LIMIT;
                            case 503 -> ErrorType.UPSTREAM;
                            default -> throw new AssertionError(code);
                        };
                RuntimeException failure =
                        assertThrows(
                                RuntimeException.class,
                                () ->
                                        embedding
                                                .embed(TextBlock.builder().text("local").build())
                                                .block(timeout.plusSeconds(1)));
                ErrorInfo normal = ErrorClassifier.classify(failure);
                ErrorInfo setup = ErrorClassifier.classifySetup(failure);
                assertEquals(expected, normal.type(), "HTTP " + code);
                assertEquals(expected, setup.type(), "HTTP " + code + " setup");
                assertFalse(normal.message().contains("private-dashscope-detail"));
                assertFalse(setup.message().contains("private-dashscope-detail"));
            }
        } finally {
            server.stop(0);
        }
    }
}
