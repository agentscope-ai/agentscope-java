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
package io.agentscope.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("unit")
class ChatUsageTest {

    @Test
    void legacyConstructorLeavesDetailsUnreported() {
        ChatUsage usage = new ChatUsage(20, 10, 1.5);

        assertNull(usage.getReasoningTokens());
        assertNull(usage.getCachedInputTokens());
        assertNull(usage.getCacheWriteInputTokens());
        assertEquals(30, usage.getTotalTokens());
        assertEquals(1.5, usage.getTime());
    }

    @Test
    void detailsDoNotChangeTotalsOrLegacyJson() throws Exception {
        ChatUsage usage =
                ChatUsage.builder()
                        .inputTokens(20)
                        .outputTokens(10)
                        .reasoningTokens(3L)
                        .cachedInputTokens(8L)
                        .cacheWriteInputTokens(2L)
                        .time(1.5)
                        .build();

        assertEquals(30, usage.getTotalTokens());
        assertEquals(3L, usage.getReasoningTokens());
        assertEquals(8L, usage.getCachedInputTokens());
        assertEquals(2L, usage.getCacheWriteInputTokens());
        ObjectMapper mapper = new ObjectMapper();
        assertEquals(
                mapper.readTree(
                        """
                        {"inputTokens":20,"outputTokens":10,"totalTokens":30,"time":1.5}
                        """),
                mapper.valueToTree(usage));
    }

    @Test
    void streamingUpdateDistinguishesOmittedTotalsFromLegacyConstructorZeros() throws Exception {
        ChatUsage details = ChatUsage.builder().cachedInputTokens(3L).time(1.0).build();
        ObjectMapper mapper = new ObjectMapper();
        assertEquals(mapper.valueToTree(new ChatUsage(0, 0, 1.0)), mapper.valueToTree(details));

        ChatUsage first = new ChatUsage(12, 7, 0.5);
        ChatUsage merged = first.mergeStreamingUpdate(details);
        assertEquals(19, merged.getTotalTokens());
        assertEquals(3L, merged.getCachedInputTokens());
        assertEquals(1.0, merged.getTime());
        assertNull(first.getCachedInputTokens());

        ChatUsage reset = merged.mergeStreamingUpdate(new ChatUsage(0, 0, 1.5, null, 0L, null));
        assertEquals(0, reset.getTotalTokens());
        assertEquals(0L, reset.getCachedInputTokens());
    }

    @Test
    void negativeDetailsAreUnknownButZeroIsReported() {
        ChatUsage usage = new ChatUsage(20, 10, 1.5, -1L, 0L, -2L);

        assertNull(usage.getReasoningTokens());
        assertEquals(0L, usage.getCachedInputTokens());
        assertNull(usage.getCacheWriteInputTokens());
    }
}
