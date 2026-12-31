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
package io.agentscope.core.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

/**
 * #2641: MODEL_CALL_END must carry the provider's own termination reason and response metadata
 * (error codes, filter details) so middleware can distinguish failure shapes instead of
 * checking for empty content. Legacy payloads without the two fields deserialize unchanged.
 */
class ModelCallEndEventTest {

    /** Model answering with an empty body plus provider error metadata (sensitive filter). */
    private static final class FilteredModel extends ChatModelBase {

        @Override
        public String getModelName() {
            return "filtered";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            Map<String, Object> metadata = new HashMap<>();
            metadata.put("status_code", 200);
            metadata.put("error_code", "DataInspectionFailed");
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("").build()))
                            .metadata(metadata)
                            .finishReason("content_filter")
                            .build());
        }
    }

    @Test
    void modelCallEndCarriesProviderFinishReasonAndMetadata() {
        ReActAgent agent =
                ReActAgent.builder().name("asst").model(new FilteredModel()).maxIters(1).build();

        List<AgentEvent> events =
                agent.streamEvents(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("speak")
                                                .build()))
                        .collectList()
                        .block();

        assertNotNull(events);
        List<ModelCallEndEvent> ends =
                events.stream()
                        .filter(ModelCallEndEvent.class::isInstance)
                        .map(ModelCallEndEvent.class::cast)
                        .toList();
        assertTrue(ends.size() >= 1, "the model call must emit a MODEL_CALL_END event");

        ModelCallEndEvent end = ends.get(0);
        assertEquals("content_filter", end.getFinishReason());
        assertEquals(200, end.getResponseMetadata().get("status_code"));
        assertEquals("DataInspectionFailed", end.getResponseMetadata().get("error_code"));
    }

    @Test
    void aCallWithoutProviderMetadataStillEmitsAnEmptyMetadataMap() {
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ChatModelBase() {
                                    @Override
                                    public String getModelName() {
                                        return "plain";
                                    }

                                    @Override
                                    protected Flux<ChatResponse> doStream(
                                            List<Msg> messages,
                                            List<ToolSchema> tools,
                                            GenerateOptions options) {
                                        return Flux.just(
                                                ChatResponse.builder()
                                                        .content(
                                                                List.of(
                                                                        TextBlock.builder()
                                                                                .text("hi")
                                                                                .build()))
                                                        .build());
                                    }
                                })
                        .maxIters(1)
                        .build();

        List<AgentEvent> events =
                agent.streamEvents(
                                List.of(Msg.builder().role(MsgRole.USER).textContent("hi").build()))
                        .collectList()
                        .block();
        assertNotNull(events);

        ModelCallEndEvent end =
                events.stream()
                        .filter(ModelCallEndEvent.class::isInstance)
                        .map(ModelCallEndEvent.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertNull(end.getFinishReason(), "no finish reason arrived from the provider");
        assertTrue(end.getResponseMetadata().isEmpty(), "no provider metadata arrived");
    }

    @Test
    void jacksonRoundTripPreservesNewFieldsAndToleratesLegacyPayloads() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ModelCallEndEvent event =
                new ModelCallEndEvent("r1", null, "content_filter", Map.of("error_code", "E1"));

        JsonNode node = mapper.readTree(mapper.writeValueAsString(event));
        assertEquals("content_filter", node.path("finish_reason").asText());
        assertEquals("E1", node.path("response_metadata").path("error_code").asText());

        ModelCallEndEvent parsed =
                mapper.readValue(mapper.writeValueAsString(event), ModelCallEndEvent.class);
        assertEquals("content_filter", parsed.getFinishReason());
        assertEquals("E1", parsed.getResponseMetadata().get("error_code"));

        // Legacy payload (pre-#2641): no finish_reason/metadata keys at all.
        ModelCallEndEvent legacy =
                mapper.readValue(
                        "{\"type\":\"MODEL_CALL_END\",\"id\":\"e1\",\"createdAt\":\"2026-01-01T00:00:00Z\",\"replyId\":\"r1\"}",
                        ModelCallEndEvent.class);
        assertNull(legacy.getFinishReason(), "legacy payloads must deserialize unchanged");
        assertTrue(
                legacy.getResponseMetadata().isEmpty(),
                "legacy payloads must deserialize unchanged");
        assertEquals("r1", legacy.getReplyId());
    }
}
