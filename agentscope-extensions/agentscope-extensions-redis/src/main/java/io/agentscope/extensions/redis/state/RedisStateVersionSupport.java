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
package io.agentscope.extensions.redis.state;

import java.util.List;

/**
 * Shared optimistic-concurrency helpers for Redis-backed {@link
 * io.agentscope.core.state.AgentStateStore} implementations.
 */
public final class RedisStateVersionSupport {

    /** Redis key suffix for the monotonic version counter of a single state value. */
    public static final String VERSION_SUFFIX = ":ver";

    /** Lua {@code ARGV[2]} sentinel for unconditional overwrite inside {@link #SAVE_SCRIPT}. */
    public static final String UNCONDITIONAL = "-1";

    /**
     * Atomically compare-and-set or unconditionally bump a versioned payload.
     *
     * <p>KEYS: payload key, version key, session keys set. ARGV: JSON payload, expected version
     * ({@link #UNCONDITIONAL} for bump), state-key member for the session set. Returns the new
     * version on success, or {@code -1} on conflict.
     */
    public static final String SAVE_SCRIPT =
            """
            local function current_version()
              if redis.call('EXISTS', KEYS[2]) == 1 then
                return tonumber(redis.call('GET', KEYS[2]))
              end
              if redis.call('EXISTS', KEYS[1]) == 1 then
                return 0
              end
              return 0
            end

            local expected = tonumber(ARGV[2])
            if expected == -1 then
              local newVersion = 1
              if redis.call('EXISTS', KEYS[2]) == 1 then
                newVersion = tonumber(redis.call('GET', KEYS[2])) + 1
              end
              redis.call('SET', KEYS[1], ARGV[1])
              redis.call('SET', KEYS[2], newVersion)
              redis.call('SADD', KEYS[3], ARGV[3])
              return newVersion
            end

            local current = current_version()
            if current ~= expected then
              return -1
            end

            local newVersion = expected + 1
            redis.call('SET', KEYS[1], ARGV[1])
            redis.call('SET', KEYS[2], newVersion)
            redis.call('SADD', KEYS[3], ARGV[3])
            return newVersion
            """;

    /**
     * Lua script for atomically saving a list state.
     *
     * <p>KEYS: list key, hash key, session keys set. ARGV: JSON payloads as a single
     * comma-separated string (each JSON is escaped for safe passing), expected hash, key member.
     *
     * <p>This script:
     * <ol>
     *   <li>Deletes the existing list key</li>
     *   <li>RPUSHes all items from the payload string</li>
     *   <li>Sets the hash for change detection</li>
     *   <li>Adds the key to the session's key set</li>
     * </ol>
     *
     * <p>Returns the number of items RPUSHed, or -1 on error.</p>
     */
    public static final String LIST_SAVE_SCRIPT =
            """
            local listKey = KEYS[1]
            local hashKey = KEYS[2]
            local keysKey = KEYS[3]
            local payloadsArg = ARGV[1]
            local expectedHash = ARGV[2]
            local keyMember = ARGV[3]

            -- Delete existing list
            redis.call('DEL', listKey)

            -- Parse and RPUSH all items from the comma-separated payload
            local payloads = {}
            local i = 1
            while i <= #payloadsArg do
                local comma = string.find(payloadsArg, ',', i, true)
                local item
                if comma then
                    item = string.sub(payloadsArg, i, comma - 1)
                    i = comma + 1
                else
                    item = string.sub(payloadsArg, i)
                    i = #payloadsArg + 1
                end
                table.insert(payloads, item)
            end

            -- RPUSH all items
            local count = 0
            for _, item in ipairs(payloads) do
                redis.call('RPUSH', listKey, item)
                count = count + 1
            end

            -- Set the hash
            redis.call('SET', hashKey, expectedHash)

            -- Add to session key set
            redis.call('SADD', keysKey, keyMember)

            return count
            """;

    /**
     * Build script arguments for the versioned save script.
     *
     * @param payload the JSON payload
     * @param expectedVersion the expected version (-1 for unconditional)
     * @param keyMember the key member to add to the session set
     * @return script arguments list
     */
    public static List<String> saveScriptArgs(
            String payload, long expectedVersion, String keyMember) {
        return List.of(payload, Long.toString(expectedVersion), keyMember);
    }

    /**
     * Build script arguments for the list save script.
     *
     * @param payload comma-separated JSON payloads
     * @param expectedHash the expected hash for change detection
     * @param keyMember the key member to add to the session set
     * @return script arguments list
     */
    public static List<String> listSaveScriptArgs(
            String payload, String expectedHash, String keyMember) {
        return List.of(payload, expectedHash, keyMember);
    }

    /**
     * Build unconditional save script args (expectedVersion = -1).
     *
     * @param payload the JSON payload
     * @param keyMember the key member to add to the session set
     * @return script arguments list
     */
    public static List<String> unconditionalSaveArgs(String payload, String keyMember) {
        return List.of(payload, UNCONDITIONAL, keyMember);
    }

    public static List<String> saveScriptKeys(
            String payloadKey, String versionKey, String keysKey) {
        return List.of(payloadKey, versionKey, keysKey);
    }

    public static String versionKey(String payloadKey) {
        return payloadKey + VERSION_SUFFIX;
    }

    public static long parseVersion(String payload, String versionValue) {
        if (payload == null) {
            return 0L;
        }
        if (versionValue == null || versionValue.isBlank()) {
            return 0L;
        }
        return Long.parseLong(versionValue);
    }

    private RedisStateVersionSupport() {}
}
