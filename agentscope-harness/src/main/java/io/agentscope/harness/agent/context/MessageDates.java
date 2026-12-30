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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.chrono.IsoChronology;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Shared calendar-date resolution, formatting, and timestamp parsing for Harness context. */
public final class MessageDates {

    /** Canonical English ISO calendar date format used across prompts and projections. */
    public static final DateTimeFormatter DATE_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd (EEEE)", Locale.ENGLISH);

    /** RuntimeContext attribute holding the calendar date frozen at turn start. */
    public static final String TURN_DATE_ATTRIBUTE = "agentscope.harness.turn_date";

    /** Summary metadata key storing the earliest covered calendar date ({@code yyyy-MM-dd}). */
    public static final String METADATA_COVERED_DATE_START =
            "agentscope.compaction.covered_date_start";

    /** Summary metadata key storing the latest covered calendar date ({@code yyyy-MM-dd}). */
    public static final String METADATA_COVERED_DATE_END = "agentscope.compaction.covered_date_end";

    private static final DateTimeFormatter LOCAL_SPACE_DATE_TIME =
            new DateTimeFormatterBuilder()
                    .appendPattern("uuuu-MM-dd HH:mm:ss")
                    .optionalStart()
                    .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
                    .optionalEnd()
                    .toFormatter(Locale.ROOT)
                    .withChronology(IsoChronology.INSTANCE)
                    .withResolverStyle(ResolverStyle.STRICT);

    /** Inclusive calendar-date span covered by a summary message. */
    public record DateRange(LocalDate start, LocalDate end) {
        public DateRange {
            Objects.requireNonNull(start, "start");
            Objects.requireNonNull(end, "end");
        }

        /** Returns {@code true} when this range spans a single calendar day. */
        public boolean isSingleDay() {
            return start.equals(end);
        }

        /** Formats this range in canonical English ISO form. */
        public String format() {
            return isSingleDay() ? formatDate(start) : formatDate(start) + " to " + formatDate(end);
        }
    }

    private MessageDates() {}

    /** Resolves the call's {@link Clock} from {@code rc}, falling back to the JVM default zone. */
    public static Clock resolveClock(RuntimeContext rc) {
        Clock clock = rc == null ? null : rc.get(Clock.class);
        return clock != null ? clock : Clock.systemDefaultZone();
    }

    /** Freezes the current calendar date on {@code rc} once per agent turn. */
    public static LocalDate freezeTurnDate(RuntimeContext rc) {
        LocalDate today = LocalDate.now(resolveClock(rc));
        if (rc != null) rc.put(TURN_DATE_ATTRIBUTE, today);
        return today;
    }

    /** Returns the frozen turn date on {@code rc}, or today from {@link #resolveClock}. */
    public static LocalDate resolveTurnDate(RuntimeContext rc) {
        if (rc != null && rc.get(TURN_DATE_ATTRIBUTE) instanceof LocalDate frozen) return frozen;
        return LocalDate.now(resolveClock(rc));
    }

    /** Formats a calendar date as {@code yyyy-MM-dd (EEEE)} in {@link Locale#ENGLISH}. */
    public static String formatDate(LocalDate date) {
        return Objects.requireNonNull(date, "date").format(DATE_FORMATTER);
    }

    /** Resolves a summary message's covered {@link DateRange}, falling back to its timestamp. */
    public static DateRange resolveSummaryDateRange(Msg msg, ZoneId zone) {
        LocalDate start = parseMetaDate(msg, METADATA_COVERED_DATE_START, zone);
        LocalDate end = parseMetaDate(msg, METADATA_COVERED_DATE_END, zone);
        LocalDate fallback = msg == null ? null : parseDate(msg.getTimestamp(), zone);
        LocalDate lo = start != null ? start : (end != null ? end : fallback);
        return lo == null ? null : new DateRange(lo, end != null ? end : lo);
    }

    /**
     * Defensively parses canonical local ({@code yyyy-MM-dd HH:mm:ss[.SSS]}), ISO-8601
     * instant/offset/zoned (converted to {@code zone}), ISO local datetime, or ISO local date
     * strings. Returns {@code null} for {@code null}, blank, or unparseable values.
     */
    public static LocalDate parseDate(String timestamp, ZoneId zone) {
        if (timestamp == null) return null;
        String s = timestamp.trim();
        if (s.isEmpty()) return null;
        ZoneId z = zone != null ? zone : ZoneId.systemDefault();
        if (s.length() >= 19 && s.charAt(10) == ' ') {
            try {
                return LocalDateTime.parse(s, LOCAL_SPACE_DATE_TIME).toLocalDate();
            } catch (DateTimeParseException ignored) {
                // Fall through to ISO parsers.
            }
        }
        int t = s.indexOf('T') >= 0 ? s.indexOf('T') : s.indexOf('t');
        if (t > 0) {
            String iso = s.charAt(t) == 't' ? s.substring(0, t) + 'T' + s.substring(t + 1) : s;
            if (iso.endsWith("z")) iso = iso.substring(0, iso.length() - 1) + "Z";
            try {
                boolean zoned =
                        iso.endsWith("Z")
                                || iso.endsWith("]")
                                || iso.indexOf('+', t + 1) > 0
                                || iso.indexOf('-', t + 1) > 0;
                return zoned
                        ? ZonedDateTime.parse(iso).withZoneSameInstant(z).toLocalDate()
                        : LocalDateTime.parse(iso).toLocalDate();
            } catch (DateTimeParseException ignored) {
                return null;
            }
        }
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    /** Returns {@code true} for genuine non-synthetic, non-summary {@link MsgRole#USER} messages. */
    public static boolean isRealUserMessage(Msg msg) {
        if (msg == null
                || msg.getRole() != MsgRole.USER
                || ConversationCompactor.SUMMARY_MSG_NAME.equals(msg.getName())) {
            return false;
        }
        Map<String, Object> md = msg.getMetadata();
        return md == null
                || (!Boolean.TRUE.equals(md.get(Msg.METADATA_SYNTHETIC))
                        && !Boolean.TRUE.equals(md.get("synthetic")));
    }

    private static LocalDate parseMetaDate(Msg msg, String key, ZoneId zone) {
        if (msg == null || msg.getMetadata() == null) return null;
        return msg.getMetadata().get(key) instanceof String text ? parseDate(text, zone) : null;
    }
}
