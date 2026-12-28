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
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.node.NullNode;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.Frame;
import io.agentscope.durable.DurableTypes.JournalHead;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.HarnessContext;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BackendThreadJournalHistoryReadTest {
    @Test
    void historicalReadUsesCommittedJournalWithoutLeaseOwnership() {
        var thread = new ThreadKey(new SessionKey("ns", "session"), "main");
        var context = mock(HarnessContext.class);
        when(context.lease()).thenReturn(new Lease(thread, "turn", "owner", 1, 100));
        var turn = mock(TurnView.class);
        when(turn.turnId()).thenReturn("turn");
        var frame = mock(Frame.class);
        when(frame.tools()).thenReturn(List.of());
        when(frame.turn()).thenReturn(turn);
        when(frame.input()).thenReturn(NullNode.instance);
        when(frame.checkpoint()).thenReturn(NullNode.instance);
        when(frame.journalHead()).thenReturn(new JournalHead("branch", 3, 3, "commit"));
        when(context.initialFrame()).thenReturn(frame);
        var stored =
                new JournalEvent(
                        JournalEvent.SCHEMA_VERSION,
                        "event-1",
                        1,
                        1,
                        "state/restored",
                        "run",
                        "turn",
                        true,
                        "{}");
        when(context.committedJournal("branch", 0, 10))
                .thenReturn(List.of(DurableJson.value(stored)));
        when(context.journal(anyLong(), anyInt()))
                .thenThrow(new AssertionError("lease-scoped journal read must not be used"));

        var events = new BackendThreadJournal(context, Map.of()).readAfter(0, 10);

        assertEquals(1, events.size());
        assertEquals("event-1", events.get(0).eventId());
        verify(context).committedJournal("branch", 0, 10);
    }
}
