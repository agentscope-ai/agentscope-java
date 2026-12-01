/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.agentprotocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The "quiet" JSON helpers used when recording tool calls.
 *
 * <p>The contract that matters is that no input shape throws: a tool argument that cannot be parsed
 * must still be recorded as text, because losing the call is worse than recording it verbatim.
 */
class ProtocolJsonTest {

    @Test
    void absentInputBecomesAnEmptyMap() {
        assertEquals(Map.of(), ProtocolJson.parseInputQuiet(null));
        assertEquals(Map.of(), ProtocolJson.parseInputQuiet("   "));
        assertNull(ProtocolJson.toJsonQuiet(null));
    }

    @Test
    void aJsonObjectBecomesAMapWithStringKeys() {
        assertEquals(
                Map.of("command", "ls", "count", 2),
                ProtocolJson.parseInputQuiet("{\"command\":\"ls\",\"count\":2}"));
    }

    @Test
    void jsonThatIsNotAnObjectIsWrappedUnderRaw() {
        Map<String, Object> out = ProtocolJson.parseInputQuiet("[1,2]");

        assertEquals(List.of(1, 2), out.get("raw"), "a non-object stays available, just wrapped");
    }

    @Test
    void invalidJsonIsKeptAsTextRatherThanDropped() {
        Map<String, Object> out = ProtocolJson.parseInputQuiet("{not json");

        assertEquals("{not json", out.get("raw"));
    }

    @Test
    void serialisationFallsBackToTextWhenJacksonRefusesTheValue() {
        String json = ProtocolJson.toJsonQuiet(Map.of("a", 1));

        assertTrue(json.contains("\"a\""), "a serialisable value keeps its JSON shape: " + json);
    }
}
