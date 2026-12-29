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
package io.agentscope.extensions.redis.store;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.UnifiedJedis;

/**
 * Inputs that the store must refuse before they can alias two namespaces onto one Redis key.
 *
 * <p>No server is needed: validation runs before the first command.
 */
@DisplayName("RedisStore key encoding validation")
class RedisStoreValidationTest {

    private UnifiedJedis jedis;
    private RedisStore store;

    @BeforeEach
    void setUp() {
        jedis = new UnifiedJedis("redis://localhost:6379");
        store = new RedisStore(jedis);
    }

    @AfterEach
    void tearDown() throws Exception {
        jedis.close();
    }

    @Test
    void putRejectsNulInNamespaceSegment() {
        assertThrows(
                IllegalArgumentException.class,
                () -> store.put(List.of("a\0b"), "k", Map.of("v", 1)));
    }

    @Test
    void listKeysSendsOneBoundedPageToRedis() {
        var client = mock(UnifiedJedis.class);
        new RedisStore(client).listKeys(List.of("ws"), "/notes/", 3, 2000);
        verify(client)
                .zrangeByLex(
                        any(byte[].class), any(byte[].class), any(byte[].class), eq(2000), eq(3));
        verifyNoMoreInteractions(client);
    }

    @Test
    void getManyRejectsNulInKey() {
        assertThrows(
                IllegalArgumentException.class,
                () -> store.getMany(List.of("ns"), List.of("k\0x")));
    }
}
