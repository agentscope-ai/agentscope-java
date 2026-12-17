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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.message.Base64Source;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.extensions.model.openai.credential.OpenAICredential;
import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class MiniMaxTTSModelTest {
    private final HttpTransport transport = mock(HttpTransport.class);

    private MiniMaxTTSModel model(boolean stream) {
        return new MiniMaxTTSModel(
                transport, "https://example.org/v1", "key", "speech-2.8-hd", "voice", stream);
    }

    @Test
    void aggregateDoesNotDuplicateStreamedBytes() {
        when(transport.stream(any()))
                .thenReturn(
                        Flux.just(
                                "{\"data\":{\"audio\":\"0102\",\"status\":1}}",
                                "{\"data\":{\"audio\":\"01020304\",\"status\":2}}"));
        var results = model(true).synthesize("demo").collectList().block();
        assertEquals(
                List.of("AQI=", "AwQ="),
                results.stream()
                        .map(r -> ((Base64Source) r.audio().getSource()).getData())
                        .toList());
        assertTrue(results.get(1).isLast());
    }

    @Test
    void batchAndProviderError() {
        when(transport.execute(any()))
                .thenReturn(
                        HttpResponse.builder()
                                .statusCode(200)
                                .body("{\"data\":{\"audio\":\"ff00\"}}")
                                .build());
        var result = model(false).synthesize("hello").single().block();
        assertEquals("audio/mpeg", result.mediaType());
        assertEquals("/wA=", ((Base64Source) result.audio().getSource()).getData());
        when(transport.stream(any()))
                .thenReturn(Flux.just("{\"base_resp\":{\"status_code\":1001}}"));
        assertThrows(
                IllegalStateException.class, () -> model(true).synthesize("hello").blockLast());
    }

    @Test
    void separatesMiniMaxAndOpenAI() {
        var openai = OpenAICredential.builder().apiKey("test").build();
        var minimax =
                OpenAICredential.builder()
                        .apiKey("test")
                        .baseUrl("https://api.minimax.io/v1")
                        .build();
        assertEquals(8, minimax.listTtsModels().block().size());
        assertEquals(3, openai.listTtsModels().block().size());
        assertEquals(2, openai.listAsrModels().block().size());
        assertTrue(openai.listTtsModels().block().stream().anyMatch(c -> c.voiceCloning()));
    }
}
