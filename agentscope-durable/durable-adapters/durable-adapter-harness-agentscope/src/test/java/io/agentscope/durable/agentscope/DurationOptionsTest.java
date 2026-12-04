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

import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import java.time.Duration;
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
}
