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

import java.util.List;
import java.util.Set;

/**
 * Optional operations for records whose top-level JSON string field {@code sessionId} is
 * persisted with the payload. By default even a logical list is one named value, suitable for
 * a single object-store PUT. Stores with native per-item persistence can opt into {@link
 * WithListHeader} instead.
 */
public interface NamedSessionStore extends AgentStateStore {
    /**
     * Opts into storing named lists via the native list writer. Element zero is a header
     * containing only the string field {@code sessionId}; the remaining elements are the original
     * states. Even an empty logical list has a header. Name enumeration reads only the header or
     * a named single value, never list hashes. Per-key deletion must remove the list hash too.
     */
    interface WithListHeader extends NamedSessionStore {
        /** Skip the first element before decoding when reading a named list. */
        <T extends State> List<T> getList(
                String userId, String sessionId, String key, Class<T> itemType, boolean skipHeader);

        @Override
        default <T extends State> List<T> getList(
                String userId, String sessionId, String key, Class<T> itemType) {
            return getList(userId, sessionId, key, itemType, false);
        }
    }

    /** Return distinct logical names without returning the application payloads. */
    Set<String> listSessionNames(String userId);

    /** Remove the single and list records for one logical key as one backend operation. */
    void deleteStatePair(String userId, String sessionId, String singleKey, String listKey);

    /** Whether any named record exists (an empty filesystem directory is not a record). */
    default boolean hasNamedState(String userId, String sessionId) {
        return exists(userId, sessionId);
    }
}
