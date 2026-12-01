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

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Constructor validation for the public lease value. */
class ProtocolTaskLeaseTest {

    private static final Instant EXPIRES_AT = Instant.parse("2026-01-01T00:00:30Z");

    @Test
    void rejectsBlankTaskId() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new ProtocolTaskLease(" ", "node-a", "lease-a", EXPIRES_AT));
    }

    @Test
    void rejectsNullOwner() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new ProtocolTaskLease("t1", null, "lease-a", EXPIRES_AT));
    }

    @Test
    void rejectsBlankLeaseId() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new ProtocolTaskLease("t1", "node-a", " ", EXPIRES_AT));
    }

    @Test
    void rejectsNullExpiry() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new ProtocolTaskLease("t1", "node-a", "lease-a", null));
    }
}
