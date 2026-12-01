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
package io.agentscope.extensions.model.openai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

class OpenAIChatModelSchedulingTest {

    @Test
    void streamingStartsWhileRequestPoolIsOccupied(@TempDir Path tempDir) throws Exception {
        // The shared schedulers read the caps once. Use a child JVM to keep them isolated.
        Path args = tempDir.resolve("mixed-load.args");
        Path output = tempDir.resolve("mixed-load.log");
        String classpath = System.getProperty("java.class.path").replace("\\", "\\\\");
        Files.write(
                args,
                List.of(
                        "-Dagentscope.model.requestThreadCap=1",
                        "-Dagentscope.model.streamThreadCap=1",
                        "-cp",
                        "\"" + classpath.replace("\"", "\\\"") + "\"",
                        MixedLoadProbe.class.getName()));
        Process process =
                new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                                "@" + args)
                        .redirectErrorStream(true)
                        .redirectOutput(output.toFile())
                        .start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Mixed-load JVM timed out");
            assertEquals(0, process.exitValue(), Files.readString(output));
        } finally {
            process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
        }
    }

    public static final class MixedLoadProbe {
        public static void main(String[] args) throws Exception {
            verifyMixedLoad();
        }
    }

    private static void verifyMixedLoad() throws Exception {
        AtomicReference<String> executeThreadName = new AtomicReference<>();
        AtomicReference<String> streamThreadName = new AtomicReference<>();
        CountDownLatch requestStarted = new CountDownLatch(1);
        CountDownLatch releaseRequest = new CountDownLatch(1);
        HttpTransport fakeTransport =
                new HttpTransport() {
                    @Override
                    public HttpResponse execute(HttpRequest request) {
                        executeThreadName.set(Thread.currentThread().getName());
                        requestStarted.countDown();
                        try {
                            assertTrue(
                                    releaseRequest.await(15, TimeUnit.SECONDS),
                                    "Test must release the blocking request");
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(exception);
                        }
                        return HttpResponse.builder()
                                .statusCode(200)
                                .header("Content-Type", "application/json")
                                .body(
                                        """
                                        {
                                            "id": "chatcmpl-test",
                                            "object": "chat.completion",
                                            "created": 1677652280,
                                            "model": "gpt-4",
                                            "choices": [{
                                                "index": 0,
                                                "message": {
                                                    "role": "assistant",
                                                    "content": "Hello!"
                                                },
                                                "finish_reason": "stop"
                                            }],
                                            "usage": {
                                                "prompt_tokens": 10,
                                                "completion_tokens": 5,
                                                "total_tokens": 15
                                            }
                                        }
                                        """)
                                .build();
                    }

                    @Override
                    public Flux<String> stream(HttpRequest request) {
                        streamThreadName.set(Thread.currentThread().getName());
                        return Flux.just(
                                """
                                {"object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"streamed"}}]}
                                """);
                    }

                    @Override
                    public void close() {}
                };

        List<Msg> messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(List.of(TextBlock.builder().text("Hello").build()))
                                .build());

        OpenAIChatModel nonStreamingModel = model(fakeTransport, false);
        OpenAIChatModel streamingModel = model(fakeTransport, true);
        CompletableFuture<ChatResponse> pendingRequest =
                nonStreamingModel.stream(messages, null, null).last().toFuture();
        try {
            assertTrue(
                    requestStarted.await(5, TimeUnit.SECONDS), "Request worker must be occupied");
            assertTrue(executeThreadName.get().startsWith("agentscope-model-request-"));

            ChatResponse streamed =
                    streamingModel.stream(messages, null, null).blockFirst(Duration.ofSeconds(5));
            assertNotNull(streamed);
            assertEquals("streamed", ((TextBlock) streamed.getContent().get(0)).getText());
            assertTrue(streamThreadName.get().startsWith("agentscope-model-stream-"));
            assertFalse(pendingRequest.isDone(), "The streaming call must finish independently");
        } finally {
            releaseRequest.countDown();
        }

        ChatResponse response = pendingRequest.get(5, TimeUnit.SECONDS);
        assertEquals("Hello!", ((TextBlock) response.getContent().get(0)).getText());
    }

    private static OpenAIChatModel model(HttpTransport transport, boolean streaming) {
        return OpenAIChatModel.builder().apiKey("test-key").modelName("gpt-4").stream(streaming)
                .httpTransport(transport)
                .build();
    }
}
