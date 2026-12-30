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

package io.agentscope.durable.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableException;
import java.util.Set;
import org.junit.jupiter.api.Test;

class HandsAffinityTest {
    @Test
    void separatesScopesTenantsAndAmbiguousIdentifiers() {
        var route = HandsAffinity.device("a", "b/c", "d");
        assertEquals(route, HandsAffinity.device("a", "b/c", "d"));
        assertEquals(
                7,
                Set.of(
                                route,
                                HandsAffinity.device("a/b", "c", "d"),
                                HandsAffinity.device("x", "b/c", "d"),
                                HandsAffinity.device("a", "b/c", "e"),
                                HandsAffinity.user("a", "b/c"),
                                HandsAffinity.worker("a", "b/c"),
                                "hands")
                        .size());
    }

    @Test
    void keepsLongIdentifiersBoundedAndOpaque() {
        String id = "用户".repeat(128);
        var route = HandsAffinity.device(id, id, id);
        assertTrue(route.length() <= 256);
        assertFalse(route.contains(id));
    }

    @Test
    void invalidScopeNeverDefaultsToPool() {
        assertThrows(DurableException.class, () -> HandsAffinity.user(null, "user"));
        assertThrows(DurableException.class, () -> HandsAffinity.device("t", "u", " "));
        assertThrows(DurableException.class, () -> HandsAffinity.worker("t", "w".repeat(257)));
    }
}
