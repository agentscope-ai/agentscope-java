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
package io.agentscope.extensions.model.dashscope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.model.asr.ASRResponse;
import io.agentscope.core.model.transport.WebSocketTransport;
import io.agentscope.core.model.transport.websocket.WebSocketConnection;
import io.agentscope.core.model.transport.websocket.WebSocketRequest;
import io.agentscope.core.util.JsonUtils;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

class RealtimeSpeechTest {
    final WebSocketTransport transport = mock(WebSocketTransport.class);
    final WebSocketConnection<String> socket = mock(WebSocketConnection.class);
    final Sinks.Many<String> inbound = Sinks.many().unicast().onBackpressureBuffer();
    final List<JsonNode> sent = new ArrayList<>();
    final Duration timeout = Duration.ofSeconds(4);
    final DashScopeRealtimeTTSModel tts = new DashScopeRealtimeTTSModel(transport, "key", "Cherry");
    final DashScopeRealtimeASRModel asr = new DashScopeRealtimeASRModel(transport, "key");

    @BeforeEach
    void setup() {
        when(transport.connect(any(), eq(String.class)))
                .thenAnswer(
                        call -> {
                            WebSocketRequest request = call.getArgument(0);
                            assertEquals("Bearer key", request.getHeaders().get("Authorization"));
                            return Mono.just(socket);
                        });
        when(socket.receive()).thenReturn(inbound.asFlux());
        when(socket.close()).thenReturn(Mono.empty());
        when(socket.sendBinary(any())).thenReturn(Mono.empty());
        when(socket.send(anyString()))
                .thenAnswer(
                        call ->
                                Mono.fromRunnable(
                                        () -> {
                                            JsonNode msg =
                                                    JsonUtils.getJsonCodec()
                                                            .fromJson(
                                                                    call.<String>getArgument(0),
                                                                    JsonNode.class);
                                            sent.add(msg);
                                            if (msg.has("header")) {
                                                if (msg.at("/header/action")
                                                        .asText()
                                                        .equals("run-task"))
                                                    emit(
                                                            "{\"header\":{\"event\":\"task-started\"}}");
                                                else
                                                    emit(
                                                            "{\"header\":{\"event\":\"task-finished\"}}");
                                            } else if (msg.get("type")
                                                    .asText()
                                                    .equals("session.update"))
                                                emit("{\"type\":\"session.updated\"}");
                                            else if (msg.get("type")
                                                    .asText()
                                                    .equals("session.finish"))
                                                emit("{\"type\":\"session.finished\"}");
                                        }));
    }

    void emit(String json) {
        inbound.emitNext(json, Sinks.EmitFailureHandler.FAIL_FAST);
    }

    @Test
    void incrementalAudioBeforeInputCompletion() {
        var source = Sinks.many().unicast().<String>onBackpressureBuffer();
        StepVerifier.create(tts.synthesizeStream(source.asFlux()), 0)
                .then(() -> source.tryEmitNext("hello"))
                .then(() -> emit("{\"type\":\"response.audio.delta\",\"delta\":\"YQ==\"}"))
                .thenRequest(1)
                .expectNextMatches(r -> !r.isLast() && r.audio() != null)
                .then(() -> source.tryEmitComplete())
                .thenRequest(1)
                .expectNextMatches(r -> r.isLast())
                .expectComplete()
                .verify(timeout);
        assertEquals("server_commit", sent.get(0).at("/session/mode").asText());
        assertEquals("hello", sent.get(1).get("text").asText());
        assertEquals("session.finish", sent.get(2).get("type").asText());
        verify(socket).close();
    }

    @Test
    void manualRecognitionRevisesPartialAndFinishesSameTask() {
        byte[] pcm = {1, 2};
        asr.connect().then(asr.push(pcm)).block(timeout);
        verify(socket).sendBinary(pcm);
        for (String sentence :
                List.of(
                        "{\"text\":\"h\"}",
                        "{\"text\":\"hi\",\"sentence_end\":true}",
                        "{\"text\":\"!\"}"))
            emit(
                    "{\"header\":{\"event\":\"result-generated\"},\"payload\":{\"output\":{\"sentence\":"
                            + sentence
                            + "}}}");
        StepVerifier.create(asr.transcribe(null))
                .expectNext(
                        new ASRResponse("h", null, false),
                        new ASRResponse("hi", null, false),
                        new ASRResponse("hi!", null, false),
                        new ASRResponse("hi!", null))
                .expectComplete()
                .verify(timeout);
        assertEquals("pcm", sent.get(0).at("/payload/parameters/format").asText());
        assertEquals(sent.get(0).at("/header/task_id"), sent.get(1).at("/header/task_id"));
        assertEquals("finish-task", sent.get(1).at("/header/action").asText());
        verify(socket).close();
    }

    @Test
    void cancellationReleasesOnce() {
        StepVerifier.create(asr.transcribeStream(Flux.never()))
                .then(() -> assertEquals(1, sent.size()))
                .thenCancel()
                .verify(timeout);
        asr.close().block(timeout);
        verify(socket).close();
    }

    @Test
    void providerFailureAndPrematureDisconnectAreErrors() {
        StepVerifier.create(tts.synthesizeStream(Flux.never()))
                .then(() -> emit("{\"type\":\"error\",\"error\":\"private\"}"))
                .expectErrorMessage("DashScope speech request failed")
                .verify(timeout);
        verify(socket).close();
    }

    @Test
    void disconnectDoesNotFabricateTerminalAudio() {
        StepVerifier.create(tts.synthesizeStream(Flux.never()))
                .then(() -> inbound.tryEmitComplete())
                .expectErrorMessage("Incomplete speech stream")
                .verify(timeout);
        verify(socket).close();
    }

    @Test
    void manualTtsCanFinalizeWithoutAdditionalText() {
        StepVerifier.create(tts.connect().then(tts.push("sentence")).thenMany(tts.synthesize(null)))
                .expectNextMatches(r -> r.isLast())
                .expectComplete()
                .verify(timeout);
        verify(socket).close();
    }

    @Test
    void explicitCloseCancelsOpenMicrophone() {
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        var microphone = Flux.<byte[]>never().doOnCancel(() -> cancelled.set(true));
        StepVerifier.create(asr.transcribeStream(microphone))
                .then(() -> asr.close().block(timeout))
                .expectComplete()
                .verify(timeout);
        assertEquals(true, cancelled.get());
        assertEquals(1, sent.size());
        verify(socket).close();
    }

    @Test
    void secondConsumerCannotTearDownFirstSession() {
        StepVerifier.create(tts.synthesizeStream(Flux.never()))
                .then(
                        () ->
                                StepVerifier.create(tts.synthesize(null))
                                        .expectError(IllegalStateException.class)
                                        .verify(timeout))
                .then(() -> emit("{\"type\":\"response.audio.delta\",\"delta\":\"YQ==\"}"))
                .expectNextMatches(r -> r.audio() != null)
                .thenCancel()
                .verify(timeout);
        verify(socket).close();
    }
}
