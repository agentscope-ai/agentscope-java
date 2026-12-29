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
package io.agentscope.harness.agent.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Unit tests for {@link MessageDates}. */
class MessageDatesTest {

    private static final ZoneId SH = ZoneId.of("Asia/Shanghai");
    private static final ZoneId UTC = ZoneOffset.UTC;

    @Test
    void parseDateHandlesCanonicalIsoOffsetZonedAndInvalidInputs() {
        assertNull(MessageDates.parseDate(null, UTC));
        assertNull(MessageDates.parseDate("   ", UTC));
        assertNull(MessageDates.parseDate("not-a-timestamp", UTC));
        assertNull(MessageDates.parseDate("2026-13-45 99:00:00", UTC));
        assertNull(MessageDates.parseDate("2026-02-29 01:02:03", UTC));
        assertNull(MessageDates.parseDate("2026-02-29 01:02:03.456", UTC));
        assertNull(MessageDates.parseDate("2026-04-31 09:00:00", UTC));
        assertNull(MessageDates.parseDate("2026-12-08 24:00:00", UTC));
        assertNull(MessageDates.parseDate("2026-02-29T01:02:03", UTC));
        assertNull(MessageDates.parseDate("2026-02-29T01:02:03.456", UTC));
        assertNull(MessageDates.parseDate("2026-02-29T01:02:03Z", UTC));
        assertNull(MessageDates.parseDate("2026-04-31T09:00:00", UTC));
        assertNull(MessageDates.parseDate("2026-04-31T09:00:00+08:00", UTC));
        assertNull(MessageDates.parseDate("2026-02-29", UTC));
        assertNull(MessageDates.parseDate("2026-04-31", UTC));
        assertNull(
                MessageDates.resolveSummaryDateRange(
                        Msg.builder()
                                .role(MsgRole.USER)
                                .name(ConversationCompactor.SUMMARY_MSG_NAME)
                                .textContent("s")
                                .timestamp("2026-02-29 01:02:03")
                                .metadata(
                                        Map.of(
                                                MessageDates.METADATA_COVERED_DATE_START,
                                                "2026-02-29",
                                                MessageDates.METADATA_COVERED_DATE_END,
                                                "2026-04-31"))
                                .build(),
                        UTC));
        assertDate(2024, 2, 29, "2024-02-29 01:02:03.456", UTC);
        assertDate(2024, 2, 29, "2024-02-29T01:02:03.456Z", UTC);
        assertDate(2026, 12, 8, "2026-12-08 09:15:30.123", SH);
        assertDate(2026, 12, 8, "2026-12-08 09:15:30", UTC);
        assertDate(2026, 4, 12, "2026-04-11T23:00:00Z", SH);
        assertDate(2026, 4, 11, "2026-04-11T23:00:00Z", UTC);
        assertDate(2026, 4, 12, "2026-04-11t23:00:00z", SH);
        assertDate(2026, 4, 12, "2026-04-11T23:00:00-05:00", UTC);
        assertDate(2026, 4, 11, "2026-04-12T01:00:00+08:00[Asia/Shanghai]", UTC);
        assertDate(2026, 12, 8, "2026-12-08T14:20:00", UTC);
        assertDate(2026, 12, 8, "2026-12-08", UTC);
    }

    @Test
    void formatDateRangeTurnDateFreezeAndRealUserChecks() {
        LocalDate d1 = LocalDate.of(2026, 12, 8);
        LocalDate d2 = LocalDate.of(2026, 12, 10);
        assertEquals("2026-12-08 (Tuesday)", new MessageDates.DateRange(d1, d1).format());
        assertEquals(
                "2026-12-08 (Tuesday) to 2026-12-10 (Thursday)",
                new MessageDates.DateRange(d1, d2).format());

        RuntimeContext rc = RuntimeContext.empty();
        rc.put(Clock.class, Clock.fixed(Instant.parse("2026-12-08T23:59:00Z"), UTC));
        assertEquals(d1, MessageDates.freezeTurnDate(rc));
        rc.put(Clock.class, Clock.fixed(Instant.parse("2026-12-09T00:01:00Z"), UTC));
        assertEquals(d1, MessageDates.resolveTurnDate(rc));
        assertEquals(LocalDate.of(2026, 12, 9), MessageDates.freezeTurnDate(rc));

        assertTrue(MessageDates.isRealUserMessage(user(null, Map.of())));
        assertFalse(MessageDates.isRealUserMessage(Msg.builder().role(MsgRole.ASSISTANT).build()));
        assertFalse(
                MessageDates.isRealUserMessage(
                        user(ConversationCompactor.SUMMARY_MSG_NAME, Map.of())));
        assertFalse(
                MessageDates.isRealUserMessage(user(null, Map.of(Msg.METADATA_SYNTHETIC, true))));
        assertFalse(MessageDates.isRealUserMessage(user(null, Map.of("synthetic", true))));
    }

    private static void assertDate(int y, int m, int d, String raw, ZoneId z) {
        assertEquals(LocalDate.of(y, m, d), MessageDates.parseDate(raw, z));
    }

    private static Msg user(String name, Map<String, Object> md) {
        return Msg.builder().role(MsgRole.USER).name(name).textContent("x").metadata(md).build();
    }
}
