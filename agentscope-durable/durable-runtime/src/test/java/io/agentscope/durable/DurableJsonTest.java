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

package io.agentscope.durable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DurableJsonTest {

    @Test
    void valueSerializesDurationAsLosslessIsoString() {
        var node = DurableJson.value(Duration.ofSeconds(30));

        assertTrue(node.isTextual());
        assertEquals("PT30S", node.asText());
    }

    @Test
    void valuePreservesNanosecondPrecision() {
        var node = DurableJson.value(Duration.ofNanos(123456789));

        assertEquals("PT0.123456789S", node.asText());
    }

    @Test
    void hashAcceptsObjectContainingDuration() {
        var hash = DurableJson.hash(Map.of("timeout", Duration.ofSeconds(30)));

        assertFalse(hash.isBlank());
        assertTrue(hash.matches("[a-f0-9]{64}"));
    }
}
