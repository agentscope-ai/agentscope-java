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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.dashscope.credential.DashScopeCredential;
import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class DashScopeTTSModelTest {
    @Test
    void catalogMatchesSynthesizedAudio() {
        var credential = DashScopeCredential.builder().apiKey("offline").build();
        int checked = 0;
        for (var card : credential.listTtsModels().block()) {
            var transport = new FakeTransport();
            var name = card.name();
            if (!name.startsWith("cosyvoice-") && !name.equals("qwen3-tts-flash")) continue;
            var model =
                    name.startsWith("cosyvoice-")
                            ? new DashScopeCosyVoiceTTSModel(
                                    URL, "test", name, "longanyang", false, transport)
                            : new DashScopeTTSModel(URL, "test", name, "Cherry", true, transport);
            assertEquals(
                    List.of(model.synthesize("hi").blockFirst().mediaType()),
                    card.outputTypes(),
                    name);
            checked++;
        }
        assertEquals(5, checked);
    }

    private static final String URL = "https://example.invalid/api/v1/";
    private static final String EVENTS =
            """
            {"output":{"audio":{"data":"AQ=="},"finish_reason":null}}
            {"output":{"audio":{"data":"Ag=="}}}
            {"output":{"audio":{"data":"","url":"https://example.invalid/file"},"finish_reason":"stop"},"usage":{"characters":2}}
            """;

    private static class FakeTransport implements HttpTransport {
        HttpRequest request;
        String events = EVENTS;

        @Override
        public HttpResponse execute(HttpRequest request) {
            throw new AssertionError();
        }

        @Override
        public Flux<String> stream(HttpRequest request) {
            this.request = request;
            return Flux.fromArray(events.split("\\R"));
        }

        @Override
        public void close() {}
    }

    @Test
    void qwenStreamsPcmAndFinishesWithUsageOnly() {
        var transport = new FakeTransport();
        var model =
                new DashScopeTTSModel(URL, "test", "qwen3-tts-flash", "Cherry", true, transport);
        StepVerifier.create(model.synthesize("你好"))
                .assertNext(
                        e -> {
                            assertEquals("audio/pcm;rate=24000", e.mediaType());
                            assertFalse(e.isLast());
                        })
                .assertNext(
                        e -> assertEquals("Ag==", ((Base64Source) e.audio().getSource()).getData()))
                .assertNext(
                        e -> {
                            assertTrue(e.isLast());
                            assertNull(e.audio());
                            assertEquals(2L, e.usage().characters());
                        })
                .verifyComplete();
        assertEquals(
                URL + "services/aigc/multimodal-generation/generation", transport.request.getUrl());
        assertEquals("enable", transport.request.getHeaders().get("X-DashScope-SSE"));
        var body = JsonUtils.getJsonCodec().fromJson(transport.request.getBody(), JsonNode.class);
        assertEquals("Cherry", body.at("/input/voice").asText());
        assertEquals("你好", body.at("/input/text").asText());
    }

    @Test
    void cosyVoiceIgnoresSentenceMetadataAndBatchesMp3() {
        var transport = new FakeTransport();
        transport.events = "{\"output\":{\"type\":\"sentence-begin\"}}\n" + EVENTS;
        var model =
                new DashScopeCosyVoiceTTSModel(
                        URL, "test", "cosyvoice-v3-flash", "longanyang", false, transport);
        StepVerifier.create(model.synthesize("hi"))
                .assertNext(
                        e -> {
                            assertTrue(e.isLast());
                            assertEquals("audio/mpeg", e.mediaType());
                            assertEquals("AQI=", ((Base64Source) e.audio().getSource()).getData());
                            assertEquals(2L, e.usage().characters());
                        })
                .verifyComplete();
        assertEquals(URL + "services/audio/tts/SpeechSynthesizer", transport.request.getUrl());
        var body = JsonUtils.getJsonCodec().fromJson(transport.request.getBody(), JsonNode.class);
        assertEquals("longanyang", body.at("/input/voice").asText());
        assertEquals("mp3", body.at("/input/format").asText());
    }

    @Test
    void providerErrorsStopSynthesis() {
        var transport = new FakeTransport();
        transport.events = "{\"code\":\"InvalidParameter\"}";
        var model =
                new DashScopeTTSModel(URL, "test", "qwen3-tts-flash", "Cherry", true, transport);
        StepVerifier.create(model.synthesize("hi"))
                .verifyErrorMessage("DashScope synthesis failed: InvalidParameter");
    }

    @Test
    void cosyVoiceAcceptsStringNullUntilStop() {
        var transport = new FakeTransport();
        transport.events =
                """
                {"output":{"type":"sentence-begin","finish_reason":"null"}}
                {"output":{"type":"sentence-synthesis","audio":{"data":"AQ=="},"finish_reason":"null"}}
                {"output":{"type":"sentence-end","finish_reason":"null"},"usage":{"characters":2}}
                {"output":{"finish_reason":"stop"}}
                """;
        var model =
                new DashScopeCosyVoiceTTSModel(
                        URL, "test", "cosyvoice-v3-flash", "longanyang", true, transport);
        StepVerifier.create(model.synthesize("hi"))
                .assertNext(
                        e -> assertEquals("AQ==", ((Base64Source) e.audio().getSource()).getData()))
                .assertNext(
                        e -> {
                            assertTrue(e.isLast());
                            assertEquals(2L, e.usage().characters());
                        })
                .verifyComplete();
    }

    @Test
    void rejectsNonStringAudioInsteadOfDecodingItsJsonRepresentation() {
        var transport = new FakeTransport();
        transport.events =
                """
                {"output":{"audio":{"data":1234},"finish_reason":"stop"}}
                """;
        var model =
                new DashScopeTTSModel(URL, "test", "qwen3-tts-flash", "Cherry", false, transport);
        StepVerifier.create(model.synthesize("hi"))
                .verifyErrorMessage("Invalid DashScope audio delta");
    }
}
