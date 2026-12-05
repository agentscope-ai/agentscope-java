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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.util.JsonUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link PromptCacheConfig}, {@link PromptCacheTtl}, and GenerateOptions merge. */
class PromptCacheConfigTest {

    @Test
    @DisplayName("PromptCacheTtl parses wire strings and enum names")
    void ttlParsingAndValues() {
        assertEquals("5m", PromptCacheTtl.FIVE_MINUTES.getValue());
        assertEquals("1h", PromptCacheTtl.ONE_HOUR.getValue());
        assertEquals(PromptCacheTtl.FIVE_MINUTES, PromptCacheTtl.fromValue("5m"));
        assertEquals(PromptCacheTtl.FIVE_MINUTES, PromptCacheTtl.fromValue(" 5M "));
        assertEquals(PromptCacheTtl.FIVE_MINUTES, PromptCacheTtl.fromValue("FIVE_MINUTES"));
        assertEquals(PromptCacheTtl.ONE_HOUR, PromptCacheTtl.fromValue("1h"));
        assertEquals(PromptCacheTtl.ONE_HOUR, PromptCacheTtl.fromValue("ONE_HOUR"));
        assertThrows(IllegalArgumentException.class, () -> PromptCacheTtl.fromValue(null));
        assertThrows(IllegalArgumentException.class, () -> PromptCacheTtl.fromValue(" "));
        assertThrows(IllegalArgumentException.class, () -> PromptCacheTtl.fromValue("30m"));
    }

    @Test
    @DisplayName("Factories set expected autoCache and ttl values")
    void factoriesAndEmptyCheck() {
        PromptCacheConfig autoDefault = PromptCacheConfig.autoCache();
        assertEquals(Boolean.TRUE, autoDefault.getAutoCache());
        assertNull(autoDefault.getTtl());
        assertFalse(autoDefault.isEmpty());

        PromptCacheConfig auto1h = PromptCacheConfig.autoCache(PromptCacheTtl.ONE_HOUR);
        assertEquals(Boolean.TRUE, auto1h.getAutoCache());
        assertEquals(PromptCacheTtl.ONE_HOUR, auto1h.getTtl());

        PromptCacheConfig manualDefault = PromptCacheConfig.manualOnly();
        assertEquals(Boolean.FALSE, manualDefault.getAutoCache());
        assertNull(manualDefault.getTtl());

        PromptCacheConfig manual5m = PromptCacheConfig.manualOnly(PromptCacheTtl.FIVE_MINUTES);
        assertEquals(Boolean.FALSE, manual5m.getAutoCache());
        assertEquals(PromptCacheTtl.FIVE_MINUTES, manual5m.getTtl());

        assertTrue(PromptCacheConfig.builder().build().isEmpty());
    }

    @Test
    @DisplayName("mergeConfigs combines fields with primary taking precedence")
    void mergeConfigsLayered() {
        PromptCacheConfig defaults = PromptCacheConfig.autoCache(PromptCacheTtl.ONE_HOUR);
        PromptCacheConfig perRequest =
                PromptCacheConfig.builder().ttl(PromptCacheTtl.FIVE_MINUTES).build();

        PromptCacheConfig merged = PromptCacheConfig.mergeConfigs(perRequest, defaults);
        assertNotNull(merged);
        assertEquals(Boolean.TRUE, merged.getAutoCache());
        assertEquals(PromptCacheTtl.FIVE_MINUTES, merged.getTtl());

        PromptCacheConfig manualOverride = PromptCacheConfig.manualOnly();
        PromptCacheConfig mergedManual = PromptCacheConfig.mergeConfigs(manualOverride, defaults);
        assertEquals(Boolean.FALSE, mergedManual.getAutoCache());
        assertEquals(PromptCacheTtl.ONE_HOUR, mergedManual.getTtl());

        assertEquals(defaults, PromptCacheConfig.mergeConfigs(null, defaults));
        assertEquals(perRequest, PromptCacheConfig.mergeConfigs(perRequest, null));
        assertNull(PromptCacheConfig.mergeConfigs(null, null));
    }

    @Test
    @DisplayName("GenerateOptions merges and serializes promptCache")
    void generateOptionsMergeAndJsonRoundTrip() {
        GenerateOptions defaults =
                GenerateOptions.builder()
                        .promptCache(PromptCacheConfig.autoCache(PromptCacheTtl.ONE_HOUR))
                        .build();
        GenerateOptions perRequest =
                GenerateOptions.builder().promptCache(PromptCacheConfig.manualOnly()).build();

        GenerateOptions merged = GenerateOptions.mergeOptions(perRequest, defaults);
        assertNotNull(merged.getPromptCache());
        assertEquals(Boolean.FALSE, merged.getPromptCache().getAutoCache());
        assertEquals(PromptCacheTtl.ONE_HOUR, merged.getPromptCache().getTtl());

        String json = JsonUtils.getJsonCodec().toJson(merged);
        assertTrue(json.contains("\"1h\""));
        GenerateOptions restored = JsonUtils.getJsonCodec().fromJson(json, GenerateOptions.class);
        assertEquals(merged.getPromptCache(), restored.getPromptCache());
    }
}
