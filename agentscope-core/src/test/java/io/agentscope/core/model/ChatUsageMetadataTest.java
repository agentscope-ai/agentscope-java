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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.util.JsonUtils;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ChatUsageMetadataTest {
    @Test
    void metadataRoundTripsAndIsDefensivelyCopied() {
        Map<String, Object> input = new HashMap<>();
        input.put("billingTier", "priority");
        ChatUsage usage = ChatUsage.builder().inputTokens(4).metadata(input).build();
        input.put("billingTier", "changed");
        assertEquals("priority", usage.getMetadata().get("billingTier"));
        assertThrows(UnsupportedOperationException.class, () -> usage.getMetadata().put("x", 1));
        String json = JsonUtils.getJsonCodec().toJson(usage);
        ChatUsage restored = JsonUtils.getJsonCodec().fromJson(json, ChatUsage.class);
        assertEquals(usage, restored);
        assertEquals("priority", restored.getMetadata().get("billingTier"));
    }

    @Test
    void oldJsonShapeAndConstructorsRemainCompatible() {
        ChatUsage legacy = new ChatUsage(2, 3, 1.0);
        String json = JsonUtils.getJsonCodec().toJson(legacy);
        assertFalse(json.contains("\"metadata\""));
        ChatUsage restored = JsonUtils.getJsonCodec().fromJson(json, ChatUsage.class);
        assertEquals(legacy, restored);
        assertTrue(restored.getMetadata().isEmpty());
    }
}
