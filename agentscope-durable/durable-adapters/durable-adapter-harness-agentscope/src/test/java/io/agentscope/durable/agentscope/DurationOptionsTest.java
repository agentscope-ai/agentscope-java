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
package io.agentscope.durable.agentscope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.util.JacksonJsonCodec;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Regression for #4577: execution options with java.time values must not break Durable Turns. */
class DurationOptionsTest {
    private static final ThreadKey THREAD = new ThreadKey(new SessionKey("tenant", "s"), "main");

    private static GenerateOptions options(Duration timeout) {
        return GenerateOptions.builder()
                .temperature(0.5)
                .executionConfig(ExecutionConfig.builder().timeout(timeout).build())
                .build();
    }

    @Test
    void requestHashAcceptsDurationAndReflectsIt() {
        String a =
                AgentScopeExecutionHost.requestHash(
                        "m", "p", List.of(), List.of(), options(Duration.ofSeconds(30)));
        String b =
                AgentScopeExecutionHost.requestHash(
                        "m", "p", List.of(), List.of(), options(Duration.ofSeconds(30)));
        String c =
                AgentScopeExecutionHost.requestHash(
                        "m", "p", List.of(), List.of(), options(Duration.ofSeconds(60)));
        assertEquals(a, b);
        assertNotEquals(a, c);
        AgentScopeExecutionHost.requestHash(
                "m",
                "p",
                List.of(),
                List.of(),
                GenerateOptions.builder().executionConfig(ExecutionConfig.MODEL_DEFAULTS).build());
    }

    @Test
    void queuedRequestDropsExecutionConfigAndRoundTrips() {
        var request =
                QueuedModelRequest.prepare(
                        THREAD,
                        "turn",
                        "call",
                        "m",
                        List.of(),
                        List.of(),
                        options(Duration.ofSeconds(30)));
        assertFalse(request.options().has("executionConfig"));
        var decoded = request.decodeOptions();
        assertEquals(0.5, decoded.getTemperature());
        assertEquals(null, decoded.getExecutionConfig());
    }

    /**
     * Options without a Duration already serialize, and their digest is compared against hashes
     * recorded in existing turn journals, so the representation must stay exactly the plain
     * durable mapper's.
     */
    @Test
    void ordinaryOptionsKeepThePlainDurableRepresentation() {
        var options =
                GenerateOptions.builder()
                        .temperature(0.5)
                        .topP(0.9)
                        .maxTokens(256)
                        .toolChoice(new ToolChoice.Auto())
                        .build();
        var data = new LinkedHashMap<String, Object>();
        data.put("model", "m");
        data.put("purpose", "p");
        data.put("messages", List.of());
        data.put("tools", List.of());
        data.put("options", options);
        assertEquals(
                DurableJson.hash(data),
                AgentScopeExecutionHost.requestHash("m", "p", List.of(), List.of(), options));
    }

    /**
     * ReActAgent layers a retry budget ({@code maxAttempts} only) under every call; that config
     * already serialized, so its hash must not change either.
     */
    @Test
    void retryBudgetOnlyConfigKeepsThePlainDurableRepresentation() {
        var options =
                GenerateOptions.builder()
                        .temperature(0.5)
                        .executionConfig(ExecutionConfig.builder().maxAttempts(3).build())
                        .build();
        assertEquals(DurableJson.value(options), QueuedModelRequest.nativeOptions(options));
    }

    /** Auxiliary model calls pass no options; they must keep hashing as before. */
    @Test
    void absentOptionsKeepThePlainDurableRepresentation() {
        assertEquals(DurableJson.value(null), QueuedModelRequest.nativeOptions(null));
    }

    /** A codec without a java.time module must not bring the original failure back. */
    @Test
    void durationHashDoesNotDependOnTheProcessWideCodec() {
        var previous = JsonUtils.getJsonCodec();
        JsonUtils.setJsonCodec(new JacksonJsonCodec(new ObjectMapper()));
        try {
            String standard =
                    AgentScopeExecutionHost.requestHash(
                            "m", "p", List.of(), List.of(), options(Duration.ofSeconds(30)));
            String custom =
                    AgentScopeExecutionHost.requestHash(
                            "m",
                            "p",
                            List.of(),
                            List.of(),
                            GenerateOptions.builder()
                                    .executionConfig(
                                            ExecutionConfig.builder()
                                                    .timeout(Duration.ofSeconds(30))
                                                    .retryOn(error -> false)
                                                    .build())
                                    .build());
            assertNotEquals(standard, custom);
        } finally {
            JsonUtils.setJsonCodec(previous);
        }
    }
}
