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
package io.agentscope.extensions.model.anthropic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anthropic.errors.SseException;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ModelException;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.test.StepVerifier;

@Tag("integration")
class AnthropicChatModelCancellationTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final String FIRST_STREAM_CHUNK =
            """
            event: message_start
            data: {"type":"message_start","message":{"id":"msg_cancel","type":"message","role":"assistant","model":"claude-sonnet-4.5","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":1,"output_tokens":0}}}

            event: content_block_start
            data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hello"}}

            """;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closesIncompleteStreamingResponseOnCancelOrSseError(boolean errorEvent) throws Exception {
        var disconnected = new CompletableFuture<Boolean>();
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            var model =
                    AnthropicChatModel.builder()
                            .baseUrl("http://127.0.0.1:" + server.getLocalPort())
                            .apiKey("test-api-key")
                            .modelName("claude-sonnet-4.5")
                            .stream(true)
                            .build();
            Thread peer = new Thread(() -> holdStreamingResponse(server, disconnected, errorEvent));
            peer.setDaemon(true);
            peer.start();

            var response =
                    model.stream(
                                    List.of(
                                            Msg.builder()
                                                    .role(MsgRole.USER)
                                                    .textContent("Hello")
                                                    .build()),
                                    null,
                                    null)
                            .flatMapIterable(ChatResponse::getContent)
                            .ofType(TextBlock.class)
                            .map(TextBlock::getText);

            var verification = StepVerifier.create(response).expectNext("Hello");
            if (errorEvent) {
                verification
                        .expectErrorSatisfies(
                                error -> {
                                    var failure = assertInstanceOf(ModelException.class, error);
                                    assertTrue(
                                            failure.getMessage()
                                                    .contains("[request_id=req_stream]"));
                                    assertTrue(
                                            failure.getMessage()
                                                    .contains("[error_code=stream_failure]"));
                                    assertEquals(
                                            200,
                                            assertInstanceOf(SseException.class, failure.getCause())
                                                    .statusCode());
                                })
                        .verify(TIMEOUT);
            } else {
                verification.thenCancel().verify(TIMEOUT);
            }
            assertTrue(
                    disconnected.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                    "client left the HTTP response open");
        }
    }

    private static void holdStreamingResponse(
            ServerSocket server, CompletableFuture<Boolean> disconnected, boolean errorEvent) {
        try (Socket socket = server.accept()) {
            socket.setSoTimeout(Math.toIntExact(TIMEOUT.toMillis()));
            var input = new BufferedInputStream(socket.getInputStream());
            readRequest(input);
            var output = socket.getOutputStream();
            output.write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream"
                                    + "\r\nrequest-id: req_stream\r\nContent-Length: 100000\r\n\r\n"
                                    + FIRST_STREAM_CHUNK
                                    + (errorEvent
                                            ? """
                                            event: error
                                            data: {"type":"error","error":{"type":"api_error","message":"Stream failed","details":{"error_code":"stream_failure"}}}

                                            """
                                            : ""))
                            .getBytes(StandardCharsets.UTF_8));
            output.flush();
            try {
                disconnected.complete(input.read() == -1);
            } catch (SocketException reset) {
                // An unread response can close with either TCP reset or EOF.
                disconnected.complete(true);
            }
        } catch (IOException e) {
            disconnected.completeExceptionally(e);
        }
    }

    private static void readRequest(BufferedInputStream input) throws IOException {
        var headers = new StringBuilder();
        while (!headers.toString().endsWith("\r\n\r\n")) {
            int next = input.read();
            if (next == -1 || headers.length() == 8192) {
                throw new IOException("Incomplete HTTP request headers");
            }
            headers.append((char) next);
        }
        for (String header : headers.toString().split("\r\n")) {
            if (header.regionMatches(true, 0, "Content-Length:", 0, "Content-Length:".length())) {
                int length = Integer.parseInt(header.substring("Content-Length:".length()).trim());
                if (input.readNBytes(length).length == length) {
                    return;
                }
            }
        }
        throw new IOException("Incomplete HTTP request body");
    }
}
