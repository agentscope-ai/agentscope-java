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

package io.agentscope.durable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableTypes.Frame;
import io.agentscope.durable.DurableTypes.JournalHead;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class JournalReplayCacheTest {
    private final JournalReplayCache cache = new JournalReplayCache();
    private final ThreadKey thread = new ThreadKey(new SessionKey("tenant", "session"), "main");
    private final Lease first = new Lease(thread, "turn", "host", 1, 100);
    private final Lease next = new Lease(thread, "turn", "host", 2, 200);
    private final JournalHead head = new JournalHead("branch", 8, 2, "commit");

    private Frame frame(ThreadKey key, JournalHead journal, String version) {
        return new Frame(
                new ThreadSpec(key, new ThreadBinding("agent", version, "state")),
                null,
                null,
                null,
                null,
                List.of(),
                List.of(),
                0,
                journal,
                null,
                0,
                null,
                null,
                null);
    }

    @Test
    void branchBoundaryPositionCommitAndBindingMustAgree() {
        var initial = frame(thread, head, "v1");
        for (var invalid :
                List.of(
                        frame(thread, new JournalHead("restored", 8, 2, "commit"), "v1"),
                        frame(thread, new JournalHead("branch", 8, 4, "commit"), "v1"),
                        frame(thread, new JournalHead("branch", 7, 2, "commit"), "v1"),
                        frame(thread, new JournalHead("branch", 8, 2, "other"), "v1"),
                        frame(thread, head, "v2"))) {
            cache.put(first, initial, 1, "prefix");
            assertTrue(cache.find(next, invalid, String.class).isEmpty());
            assertTrue(cache.find(next, initial, String.class).isEmpty());
        }
    }

    @Test
    void noReuseAcrossTenantsTurnsOrRuntimes() {
        var initial = frame(thread, head, "v1");
        cache.put(first, initial, 1, "prefix");
        var other = new ThreadKey(new SessionKey("other", "session"), "main");
        var lease = new Lease(other, "turn", "host", 2, 200);
        assertTrue(cache.find(lease, frame(other, head, "v1"), String.class).isEmpty());
        assertTrue(new JournalReplayCache().find(next, initial, String.class).isEmpty());
        assertEquals(Optional.of("prefix"), cache.find(next, initial, String.class));
        var later = new Lease(thread, "other", "host", 3, 300);
        assertTrue(cache.find(later, initial, String.class).isEmpty());
    }

    @Test
    void lateOwnerCannotReadOverwriteOrDiscardANewerSnapshot() {
        var initial = frame(thread, head, "v1");
        var appended = frame(thread, new JournalHead("branch", 12, 2, "new"), "v1");
        cache.put(first, initial, 1, "first");
        assertEquals(Optional.of("first"), cache.find(next, appended, String.class));
        cache.put(next, appended, 1, "next");
        assertTrue(cache.find(first, initial, String.class).isEmpty());
        cache.put(first, initial, 1, "stale");
        cache.remove(first);
        assertEquals(Optional.of("next"), cache.find(next, appended, String.class));
        cache.close();
        cache.put(next, appended, 1, "closed");
        assertTrue(cache.find(next, appended, String.class).isEmpty());
    }

    @Test
    void memoryPressureEvictsOldestThread() {
        var initial = frame(thread, head, "v1");
        cache.put(first, initial, JournalReplayCache.MAX_PREFIX_BYTES, "first");
        for (String name : List.of("a", "b")) {
            var other = new ThreadKey(thread.session(), name);
            var lease = new Lease(other, "turn", "host", 1, 100);
            cache.put(lease, frame(other, head, "v1"), JournalReplayCache.MAX_PREFIX_BYTES, name);
        }
        assertTrue(cache.find(next, initial, String.class).isEmpty());
    }
}
