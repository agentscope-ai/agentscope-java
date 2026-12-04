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
package io.agentscope.core.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Binary/source compatibility of the pre-attempt public constructors: legacy call sites
 * compiled against the pre-attempt signatures keep resolving and keep their auto-generated
 * event id/createdAt behaviour.
 */
class ModelCallEventConstructorCompatTest {

    @Test
    @DisplayName("ModelCallStartEvent legacy (id, createdAt, replyId) overload resolves")
    void startEventLegacyOverloadResolves() {
        ModelCallStartEvent event =
                new ModelCallStartEvent("id-1", "2026-01-01T00:00:00Z", "reply-1");
        assertEquals("id-1", event.getId());
        assertEquals("2026-01-01T00:00:00Z", event.getCreatedAt());
        assertEquals("reply-1", event.getReplyId());
        assertEquals(1, event.getAttempt(), "legacy callers default to attempt 1");
    }

    @Test
    @DisplayName("ModelCallEndEvent legacy (id, createdAt, replyId, usage) overload resolves")
    void endEventLegacyOverloadResolves() {
        ModelCallEndEvent event =
                new ModelCallEndEvent("id-2", "2026-01-01T00:00:00Z", "reply-2", null);
        assertEquals("id-2", event.getId());
        assertEquals("reply-2", event.getReplyId());
        assertNull(event.getFinishReason());
    }

    @Test
    @DisplayName("Convenience constructors keep auto-generated identity")
    void convenienceCtorsKeepGeneratedIdentity() {
        ModelCallStartEvent start = new ModelCallStartEvent("reply-a");
        assertNotNull(start.getId());
        assertNotNull(start.getCreatedAt());

        ModelCallEndEvent end = new ModelCallEndEvent("reply-b", null);
        assertNotNull(end.getId());
        assertNotNull(end.getCreatedAt());
    }
}
