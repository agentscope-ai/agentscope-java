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

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableTypes.SessionKey;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** An aggregate read position containing one offset per contributing stream. */
final class SessionEventCursor {
    private static final String PREFIX = "session-events.";

    private SessionEventCursor() {}

    static String encode(SessionKey key, Map<String, Long> offsets) {
        var data = DurableJson.value(List.of(DurableJson.hash(key), new TreeMap<>(offsets)));
        return PREFIX
                + Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(data.toString().getBytes(StandardCharsets.UTF_8));
    }

    static JsonNode decode(SessionKey key, String cursor) {
        if (!cursor.startsWith(PREFIX)) throw new IllegalArgumentException();
        var data =
                DurableJson.parse(
                        new String(
                                Base64.getUrlDecoder().decode(cursor.substring(PREFIX.length())),
                                StandardCharsets.UTF_8));
        if (!data.isArray()
                || data.size() != 2
                || !DurableJson.hash(key).equals(data.get(0).asText())
                || !data.get(1).isObject()) throw new IllegalArgumentException();
        return data.get(1);
    }

    static String projectionSequence(DurableTypes.PublicEvent event) {
        if (event.threadId() == null || !event.cursor().startsWith(PREFIX)) return event.sequence();
        var offset = decode(event.session(), event.cursor()).path(event.threadId());
        if (!offset.isIntegralNumber() || !offset.canConvertToLong() || offset.asLong() <= 0)
            throw new DurableException(DurableException.Code.INVALID, "Invalid event offset");
        return offset.asText();
    }
}
