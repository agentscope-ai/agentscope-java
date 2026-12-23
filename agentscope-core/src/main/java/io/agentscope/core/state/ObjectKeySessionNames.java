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
package io.agentscope.core.state;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;

/** Named-record support for stores using {@code user/session/stateKey.suffix} object keys. */
public final class ObjectKeySessionNames {
    private static final JsonFactory JSON = new JsonFactory();
    // Routing must be stable across all keys in a session. Leave room for a conventional
    // 255-byte state key and the longest native suffix; this is not a state-key validation limit.
    private static final int STATE_TAIL_BYTES = 255 + ".list.json".length();

    private ObjectKeySessionNames() {}

    public static boolean requiresBoundedId(String sessionId, String sessionPrefix, int maxBytes) {
        return sessionId.indexOf('/') >= 0
                || sessionPrefix.getBytes(StandardCharsets.UTF_8).length
                        > maxBytes - STATE_TAIL_BYTES;
    }

    /** Read at most one live record per slot. A null result means it disappeared after listing. */
    public static Set<String> listNames(
            String userPrefix, Iterable<String> keys, Function<String, String> readName) {
        Set<String> names = new HashSet<>();
        Set<String> resolved = new HashSet<>();
        for (String key : keys) {
            int end = key.indexOf('/', userPrefix.length());
            if (end <= userPrefix.length()) {
                continue;
            }
            String slot = key.substring(userPrefix.length(), end);
            if (!resolved.contains(slot)) {
                String name = readName.apply(key);
                if (name != null) {
                    names.add(name);
                    resolved.add(slot);
                }
            }
        }
        return names;
    }

    /** Project the SPI's top-level name without materializing the state payload. */
    public static String readName(InputStream content) throws IOException {
        try (var parser = JSON.createParser(content)) {
            if (parser.nextToken() == JsonToken.START_OBJECT) {
                while (parser.nextToken() == JsonToken.FIELD_NAME) {
                    String field = parser.currentName();
                    JsonToken token = parser.nextToken();
                    if ("sessionId".equals(field) && token == JsonToken.VALUE_STRING) {
                        return parser.getText();
                    }
                    parser.skipChildren();
                }
            }
            throw new IOException("Named session record has no string sessionId");
        }
    }
}
