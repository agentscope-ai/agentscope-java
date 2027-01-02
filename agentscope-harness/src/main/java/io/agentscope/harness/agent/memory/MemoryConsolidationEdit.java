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
package io.agentscope.harness.agent.memory;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A bounded view of the original memory on which a recovery call can replace one line range. */
final class MemoryConsolidationEdit {

    private static final Pattern HEADER =
            Pattern.compile("REPLACE ([1-9][0-9]{0,8}) ([1-9][0-9]{0,8})\\r?\\n");
    static final int MAX_HEADER_CHARS = "REPLACE 999999999 999999999\r\n".length();

    private final String original;
    private final List<Integer> starts = new ArrayList<>();
    private final String numbered;

    MemoryConsolidationEdit(String original, int inputCap) {
        this.original = original;
        StringBuilder view = new StringBuilder();
        int start = 0;
        while (start < original.length()) {
            int lf = original.indexOf('\n', start);
            int next = lf < 0 ? original.length() : lf + 1;
            String label = (starts.size() + 1) + ": ";
            if ((long) view.length() + label.length() + (next - start) > inputCap) {
                break;
            }
            starts.add(start);
            view.append(label).append(original, start, next);
            start = next;
        }
        numbered = view.toString();
    }

    String numbered() {
        return numbered;
    }

    /** Rejects malformed edits, hidden lines, and a result larger than the body budget. */
    String apply(String response, int maxChars) {
        Matcher header = HEADER.matcher(response);
        if (!header.lookingAt()) {
            return null;
        }
        int first = Integer.parseInt(header.group(1));
        int last = Integer.parseInt(header.group(2));
        String replacement = response.substring(header.end());
        if (last < first || last > starts.size() || replacement.isBlank()) {
            return null;
        }
        int start = starts.get(first - 1);
        int lastStart = starts.get(last - 1);
        int end = original.indexOf('\n', lastStart);
        if (end < 0) {
            end = original.length();
        } else if (end > lastStart && original.charAt(end - 1) == '\r') {
            end--;
        }
        if ((long) original.length() - (end - start) + replacement.length() > maxChars) {
            return null;
        }
        return original.substring(0, start) + replacement + original.substring(end);
    }
}
