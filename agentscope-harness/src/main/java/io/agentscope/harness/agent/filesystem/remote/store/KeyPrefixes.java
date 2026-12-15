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
package io.agentscope.harness.agent.filesystem.remote.store;

/** Helpers for literal key prefixes. */
public final class KeyPrefixes {

    private KeyPrefixes() {}

    /** Finds the exclusive upper bound for a UTF-8 bytewise prefix range, if one exists. */
    public static String upperBound(String prefix) {
        for (int end = prefix.length(); end > 0; ) {
            int cp = prefix.codePointBefore(end);
            end -= Character.charCount(cp);
            if (cp == Character.MAX_CODE_POINT) {
                continue;
            }
            if (cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE) {
                return null;
            }
            int successor =
                    cp == Character.MIN_SURROGATE - 1 ? Character.MAX_SURROGATE + 1 : cp + 1;
            return new StringBuilder(end + 2)
                    .append(prefix, 0, end)
                    .appendCodePoint(successor)
                    .toString();
        }
        return null;
    }
}
