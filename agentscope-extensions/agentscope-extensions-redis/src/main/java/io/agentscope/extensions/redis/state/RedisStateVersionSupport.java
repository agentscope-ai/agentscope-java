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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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
     * Atomically read a versioned payload and its version counter.
     *
     * <p>KEYS: payload key, version key. Returns a two-element array holding the payload JSON
     * (or nil when absent) and the version counter value (or nil when absent). Reading both in
     * one script prevents a concurrent save from pairing an old payload with a newer version.
     */
    public static final String GET_SCRIPT =
            """
            return {redis.call('GET', KEYS[1]), redis.call('GET', KEYS[2])}
            """;

    /**
     * Atomically check that the payload and version keys still hold the candidate values a
     * caller read earlier.
     *
     * <p>KEYS: payload key, version key. ARGV: payload exists flag ({@code 1} or {@code 0}),
     * candidate payload, version exists flag, candidate version. The exists flags keep an
     * absent key distinct from an empty string. Both values are compared, not just the
     * version, so a delete-and-recreate cycle that reuses a version number cannot slip
     * through. Returns {@code 1} when both keys still match the candidates, {@code 0}
     * otherwise.
     */
    public static final String VERIFY_PAIR_SCRIPT =
            """
            local function matches(key, exists, expected)
              if exists == '1' then
                return redis.call('EXISTS', key) == 1 and redis.call('GET', key) == expected
              end
              return redis.call('EXISTS', key) == 0
            end
            if matches(KEYS[1], ARGV[1], ARGV[2]) and matches(KEYS[2], ARGV[3], ARGV[4]) then
              return 1
            end
            return 0
            """;

    private RedisStateVersionSupport() {}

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

    public static List<String> saveScriptKeys(
            String payloadKey, String versionKey, String keysKey) {
        return List.of(payloadKey, versionKey, keysKey);
    }

    public static List<String> saveScriptArgs(
            String payload, long expectedVersion, String keyMember) {
        return List.of(payload, Long.toString(expectedVersion), keyMember);
    }

    public static List<String> unconditionalSaveArgs(String payload, String keyMember) {
        return List.of(payload, UNCONDITIONAL, keyMember);
    }

    public static List<String> getScriptKeys(String payloadKey, String versionKey) {
        return List.of(payloadKey, versionKey);
    }

    public static List<String> verifyPairArgs(String payload, String version) {
        return List.of(
                payload == null ? "0" : "1",
                payload == null ? "" : payload,
                version == null ? "0" : "1",
                version == null ? "" : version);
    }

    /**
     * Normalize a Lua multi-bulk reply into strings, accepting both String and byte[] element
     * values; nil elements stay null.
     */
    public static List<String> toStringList(Object result) {
        if (!(result instanceof List<?> values)) {
            throw new IllegalStateException("Unexpected Lua script result: " + result);
        }
        List<String> strings = new ArrayList<>(values.size());
        for (Object value : values) {
            if (value == null) {
                strings.add(null);
            } else if (value instanceof byte[] bytes) {
                strings.add(new String(bytes, StandardCharsets.UTF_8));
            } else {
                strings.add(value.toString());
            }
        }
        return strings;
    }
}
