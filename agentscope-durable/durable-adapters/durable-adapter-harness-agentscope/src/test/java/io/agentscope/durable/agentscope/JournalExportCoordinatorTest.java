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
package io.agentscope.durable.agentscope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.journal.JournalExportSink;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.SessionBackend;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class JournalExportCoordinatorTest {

    @Test
    void cursorIsSharedAcrossLookupsAndAdvanceIsIdempotent() {
        var thread = new ThreadKey(new SessionKey("ns", "shared-cursor"), "main");
        var backend = mock(SessionBackend.class);
        var seed = mock(JournalExportSink.class);
        when(seed.name()).thenReturn("seed");
        JournalExportCoordinator.register(backend, thread, seed);

        var first = JournalExportCoordinator.find(backend, thread);
        first.advance("sink", 0, 5);

        // A recreated journal looks up the same coordinator, so it resumes at the shared cursor
        // instead of replaying the whole history.
        var second = JournalExportCoordinator.find(backend, thread);
        assertEquals(5, second.cursor("sink"));

        // A repeated acknowledgement of an already-advanced batch is not a conflict.
        second.advance("sink", 0, 5);
        assertEquals(5, second.cursor("sink"));

        second.advance("sink", 5, 9);
        assertEquals(9, second.cursor("sink"));
    }

    @Test
    void branchChangeResetsCursorAndRejectsStaleAdvance() {
        var thread = new ThreadKey(new SessionKey("ns", "branch-cursor"), "main");
        var backend = mock(SessionBackend.class);
        var sink = mock(JournalExportSink.class);
        when(sink.name()).thenReturn("sink");
        JournalExportCoordinator.register(backend, thread, sink);
        var coordinator = JournalExportCoordinator.find(backend, thread);

        coordinator.advance("sink", "branch-a", 0, 5);
        assertEquals(5, coordinator.cursor("sink", "branch-a"));

        assertEquals(0, coordinator.cursor("sink", "branch-b"));
        coordinator.advance("sink", "branch-b", 0, 3);
        assertEquals(3, coordinator.cursor("sink", "branch-b"));
        assertThrows(
                IllegalStateException.class, () -> coordinator.advance("sink", "branch-a", 0, 5));
    }

    @Test
    void threadCloseHookDropsTheCoordinatorAndItsCursor() {
        var thread = new ThreadKey(new SessionKey("ns", "close-hook"), "main");
        var backend = mock(SessionBackend.class);
        var sink = mock(JournalExportSink.class);
        when(sink.name()).thenReturn("sink");
        var hook = new AtomicReference<Runnable>();
        doAnswer(
                        invocation -> {
                            hook.set(invocation.getArgument(1));
                            return null;
                        })
                .when(backend)
                .onThreadClosed(eq(thread), any());

        JournalExportCoordinator.register(backend, thread, sink);
        JournalExportCoordinator.find(backend, thread).advance("sink", 0, 7);
        assertEquals(7, JournalExportCoordinator.find(backend, thread).cursor("sink"));

        // Closing the Thread drops the coordinator, so its sinks and cursor become unreachable.
        hook.get().run();
        assertNull(JournalExportCoordinator.find(backend, thread));
        verify(backend).onThreadClosed(eq(thread), any());
    }
}
