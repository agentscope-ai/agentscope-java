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
package io.agentscope.harness.agent.filesystem.util;

/** Bounded unified diff previews for literal file replacements. */
public final class UnifiedDiff {
    public static final int MAX_CHARS = 16_000;
    public static final String TRUNCATED = "\n[diff truncated]";
    private static final int CONTEXT = 3;

    private final StringBuilder result = new StringBuilder();
    private final StringBuilder hunk = new StringBuilder();
    private int oldStart = 1;
    private int newStart = 1;
    private int oldLineCount;
    private int newLineCount;

    private UnifiedDiff() {}

    /** Render a new file without constructing an unbounded copy of the content. */
    public static String creation(String path, String content) {
        UnifiedDiff diff = new UnifiedDiff();
        diff.result.append("--- /dev/null\n+++ b/").append(label(path)).append('\n');
        if (content != null && !content.isEmpty()) {
            diff.lines('+', content, 0, content.length());
        }
        return diff.finish();
    }

    /** Resolve headers at the tool boundary, after any composite filesystem path remapping. */
    public static String edit(String path, String hunks) {
        if (hunks == null || hunks.isEmpty()) {
            return "";
        }
        String file = label(path);
        return bound("--- a/" + file + "\n+++ b/" + file + "\n" + hunks);
    }

    private static String label(String path) {
        return path.replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    /**
     * Use the same non-overlapping literal matches as stringReplacement. This keeps line numbers
     * exact without a general-purpose diff or a second read of a potentially newer file.
     */
    public static String hunks(
            String original, String updated, String oldString, String newString) {
        String before = FilesystemUtils.normalizeLineEndings(original);
        if (before.equals(updated) || oldString.isEmpty()) {
            return "";
        }
        String normalizedOld = FilesystemUtils.normalizeLineEndings(oldString);
        int replacementLengthDelta =
                FilesystemUtils.normalizeLineEndings(newString).length() - normalizedOld.length();
        UnifiedDiff diff = new UnifiedDiff();
        int cursor = 0;
        int cumulativeOffset = 0;
        int match = before.indexOf(normalizedOld);
        while (match >= 0) {
            int start = before.lastIndexOf('\n', match - 1) + 1;
            if (!diff.context(before, cursor, start)) {
                return diff.finish();
            }
            int updatedStartOffset = start + cumulativeOffset;
            // Multiple replacements on one line form a single pair of removed/added spans.
            int end = start;
            do {
                int matchEnd = match + normalizedOld.length();
                cumulativeOffset += replacementLengthDelta;
                if (matchEnd >= end) {
                    int updatedMatchEnd = matchEnd + cumulativeOffset;
                    boolean aligned =
                            before.charAt(matchEnd - 1) == '\n'
                                    && (updatedMatchEnd == 0
                                            || updated.charAt(updatedMatchEnd - 1) == '\n');
                    end = aligned ? matchEnd : lineEnd(before, matchEnd);
                }
                match = before.indexOf(normalizedOld, matchEnd);
            } while (match >= 0 && match < end);
            diff.lines('-', before, start, end);
            diff.lines('+', updated, updatedStartOffset, end + cumulativeOffset);
            cursor = end;
        }
        diff.trailingContext(before, cursor, before.length());
        return diff.finish();
    }

    private static int lineEnd(String text, int from) {
        int newline = text.indexOf('\n', from);
        return newline < 0 ? text.length() : newline + 1;
    }

    private int trailingContext(String text, int from, int to) {
        int head = from;
        if (!hunk.isEmpty()) {
            for (int i = 0; i < CONTEXT && head < to; i++) {
                head = lineEnd(text, head);
            }
            lines(' ', text, from, head);
        }
        return head;
    }

    /** Finish counting the current hunk even when its preview is full. */
    private boolean context(String text, int from, int to) {
        int head = trailingContext(text, from, to);
        int tail = to;
        for (int i = 0; i < CONTEXT && tail > head; i++) {
            tail = text.lastIndexOf('\n', tail - 2) + 1;
        }
        if (head < tail) {
            flush();
            if (full()) {
                return false;
            }
            for (int pos = head; pos < tail; pos = lineEnd(text, pos)) {
                oldStart++;
                newStart++;
            }
        }
        lines(' ', text, tail, to);
        return true;
    }

    private void lines(char prefix, String text, int start, int end) {
        while (start < end) {
            int next = Math.min(end, lineEnd(text, start));
            if (!full()) {
                int remaining = MAX_CHARS - result.length() - hunk.length();
                hunk.append(prefix).append(text, start, start + Math.min(next - start, remaining));
                if (text.charAt(next - 1) != '\n') {
                    hunk.append("\n\\ No newline at end of file\n");
                }
            }
            if (prefix != '+') oldLineCount++;
            if (prefix != '-') newLineCount++;
            start = next;
        }
    }

    private boolean full() {
        return result.length() + hunk.length() > MAX_CHARS;
    }

    private void flush() {
        if (!hunk.isEmpty()) {
            result.append("@@ -")
                    .append(range(oldStart, oldLineCount))
                    .append(" +")
                    .append(range(newStart, newLineCount))
                    .append(" @@\n")
                    .append(hunk);
            oldStart += oldLineCount;
            newStart += newLineCount;
            oldLineCount = newLineCount = 0;
            hunk.setLength(0);
        }
    }

    private static String range(int start, int count) {
        return count == 1 ? String.valueOf(start) : (count == 0 ? start - 1 : start) + "," + count;
    }

    private String finish() {
        flush();
        return bound(result.toString());
    }

    /** Apply the same UTF-16 budget to Java and native sandbox previews. */
    public static String bound(String diff) {
        if (diff.length() <= MAX_CHARS) {
            return diff;
        }
        int cut = MAX_CHARS - TRUNCATED.length();
        if (Character.isHighSurrogate(diff.charAt(cut - 1))) {
            cut--;
        }
        return diff.substring(0, cut) + TRUNCATED;
    }
}
