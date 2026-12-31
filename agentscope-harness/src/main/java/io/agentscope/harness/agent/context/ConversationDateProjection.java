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

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Request-only temporal projection for cross-day conversations. Same-day sessions pass through
 * unchanged; cross-day sessions prepend immutable {@code <CONVERSATION_DATE>} blocks onto request
 * copies of compaction summaries, each day group's first genuine user turn, and cross-day tool
 * resumes without mutating durable state or altering {@link Msg#isRequestProjection(List)}.
 */
final class ConversationDateProjection {

    static final String METADATA_DATE_ANNOTATED = "agentscope.context.date_annotated";
    private static final String MODE_USER = "user_prefix";
    private static final String MODE_TOOL = "tool_prefix";
    private static final String TAG_OPEN = "<CONVERSATION_DATE>";
    private static final String TAG_CLOSE = "</CONVERSATION_DATE>";

    private ConversationDateProjection() {}

    static List<Msg> strip(List<Msg> input) {
        if (input == null || input.isEmpty() || !hasAnnotations(input)) {
            return input == null ? List.of() : input;
        }
        return input.stream().map(ConversationDateProjection::stripMessage).toList();
    }

    static boolean hasAnnotations(List<Msg> messages) {
        return messages != null
                && messages.stream().anyMatch(ConversationDateProjection::isAnnotated);
    }

    /** Pass-scoped projection session that memoizes annotated copies for {@code MessagePrices}. */
    static final class Session {

        private final LocalDate turnDate;
        private final ZoneId zone;
        private final Map<Msg, Map<String, Msg>> cache =
                Collections.synchronizedMap(new IdentityHashMap<>());

        Session(LocalDate turnDate, ZoneId zone) {
            this.turnDate = turnDate;
            this.zone = zone != null ? zone : ZoneId.systemDefault();
        }

        List<Msg> project(List<Msg> input) {
            if (input == null || input.isEmpty()) return input == null ? List.of() : input;
            List<Msg> stripped = strip(input);
            if (!isCrossDay(stripped)) return stripped;

            LocalDate activeUserDate = null;
            LocalDate lastObservedDate = null;
            boolean changed = false;
            List<Msg> out = new ArrayList<>(stripped.size());
            for (Msg msg : stripped) {
                if (ConversationCompactor.SUMMARY_MSG_NAME.equals(msg.getName())) {
                    MessageDates.DateRange range = MessageDates.resolveSummaryDateRange(msg, zone);
                    if (range != null) {
                        out.add(cachedAnnotate(msg, MODE_USER, range.format()));
                        changed = true;
                        lastObservedDate = range.end();
                        if (range.isSingleDay()) activeUserDate = range.end();
                        continue;
                    }
                } else if (MessageDates.isRealUserMessage(msg)) {
                    LocalDate d = MessageDates.parseDate(msg.getTimestamp(), zone);
                    if (d != null && !d.equals(activeUserDate)) {
                        activeUserDate = d;
                        lastObservedDate = d;
                        out.add(cachedAnnotate(msg, MODE_USER, MessageDates.formatDate(d)));
                        changed = true;
                        continue;
                    }
                } else if (msg.getRole() == MsgRole.TOOL) {
                    LocalDate d = MessageDates.parseDate(msg.getTimestamp(), zone);
                    if (d != null
                            && lastObservedDate != null
                            && d.isAfter(lastObservedDate)
                            && (turnDate == null || !d.isAfter(turnDate))) {
                        Msg ann = cachedAnnotate(msg, MODE_TOOL, MessageDates.formatDate(d));
                        if (ann != msg) {
                            activeUserDate = d;
                            lastObservedDate = d;
                            changed = true;
                        }
                        out.add(ann);
                        continue;
                    }
                }
                out.add(msg);
            }
            return changed ? List.copyOf(out) : stripped;
        }

        private boolean isCrossDay(List<Msg> messages) {
            Set<LocalDate> dates = new LinkedHashSet<>();
            for (Msg msg : messages) {
                if (msg.getRole() == MsgRole.SYSTEM) continue;
                if (ConversationCompactor.SUMMARY_MSG_NAME.equals(msg.getName())) {
                    MessageDates.DateRange range = MessageDates.resolveSummaryDateRange(msg, zone);
                    if (range != null) {
                        dates.add(range.start());
                        dates.add(range.end());
                    }
                } else if (MessageDates.isRealUserMessage(msg)) {
                    LocalDate d = MessageDates.parseDate(msg.getTimestamp(), zone);
                    if (d != null) dates.add(d);
                } else if (msg.getRole() == MsgRole.TOOL) {
                    LocalDate d = MessageDates.parseDate(msg.getTimestamp(), zone);
                    if (d != null && (turnDate == null || !d.isAfter(turnDate))) dates.add(d);
                }
                if (dates.size() >= 2) return true;
            }
            return turnDate != null && dates.stream().anyMatch(d -> d.isBefore(turnDate));
        }

        private Msg cachedAnnotate(Msg msg, String mode, String label) {
            return cache.computeIfAbsent(msg, ignored -> new ConcurrentHashMap<>())
                    .computeIfAbsent(
                            mode + ":" + label,
                            k ->
                                    MODE_USER.equals(mode)
                                            ? annotateUser(msg, label)
                                            : annotateTool(msg, label));
        }
    }

    private static Msg annotateUser(Msg msg, String label) {
        List<ContentBlock> blocks = new ArrayList<>(msg.getContent().size() + 1);
        blocks.add(dateBlock(label));
        blocks.addAll(msg.getContent());
        return withAnnotationMetadata(msg.withContent(blocks), MODE_USER);
    }

    private static Msg annotateTool(Msg msg, String label) {
        List<ContentBlock> blocks = msg.getContent();
        for (int i = 0; i < blocks.size(); i++) {
            if (blocks.get(i) instanceof ToolResultBlock tr) {
                List<ContentBlock> existing = tr.getOutput() == null ? List.of() : tr.getOutput();
                List<ContentBlock> output = new ArrayList<>(existing.size() + 1);
                output.add(dateBlock(label));
                output.addAll(existing);
                List<ContentBlock> updated = new ArrayList<>(blocks);
                updated.set(i, withOutput(tr, output));
                return withAnnotationMetadata(msg.withContent(updated), MODE_TOOL);
            }
        }
        return msg;
    }

    private static Msg stripMessage(Msg msg) {
        if (!isAnnotated(msg)) return msg;
        Object mode = msg.getMetadata().get(METADATA_DATE_ANNOTATED);
        Msg restored = msg;
        List<ContentBlock> content = msg.getContent();
        if (MODE_USER.equals(mode) && !content.isEmpty() && isDateBlock(content.get(0))) {
            restored = msg.withContent(content.subList(1, content.size()));
        } else if (MODE_TOOL.equals(mode)) {
            for (int i = 0; i < content.size(); i++) {
                if (content.get(i) instanceof ToolResultBlock tr
                        && tr.getOutput() != null
                        && !tr.getOutput().isEmpty()
                        && isDateBlock(tr.getOutput().get(0))) {
                    List<ContentBlock> updated = new ArrayList<>(content);
                    updated.set(
                            i, withOutput(tr, tr.getOutput().subList(1, tr.getOutput().size())));
                    restored = msg.withContent(updated);
                    break;
                }
            }
        }
        Map<String, Object> cleaned = new LinkedHashMap<>(restored.getMetadata());
        cleaned.remove(METADATA_DATE_ANNOTATED);
        return restored.withMetadata(cleaned);
    }

    private static ToolResultBlock withOutput(ToolResultBlock tr, List<ContentBlock> output) {
        return ToolResultBlock.builder()
                .id(tr.getId())
                .name(tr.getName())
                .output(output)
                .metadata(tr.getMetadata())
                .state(tr.getState())
                .executionDetails(tr.getExecutionDetails())
                .build();
    }

    private static Msg withAnnotationMetadata(Msg msg, String mode) {
        Map<String, Object> updated = new LinkedHashMap<>(msg.getMetadata());
        updated.put(METADATA_DATE_ANNOTATED, mode);
        return msg.withMetadata(updated);
    }

    private static boolean isAnnotated(Msg msg) {
        return msg != null
                && msg.getMetadata() != null
                && msg.getMetadata().containsKey(METADATA_DATE_ANNOTATED);
    }

    private static TextBlock dateBlock(String label) {
        return TextBlock.builder().text(TAG_OPEN + label + TAG_CLOSE).build();
    }

    private static boolean isDateBlock(ContentBlock block) {
        return block instanceof TextBlock tb
                && tb.getText() != null
                && tb.getText().startsWith(TAG_OPEN)
                && tb.getText().endsWith(TAG_CLOSE);
    }
}
