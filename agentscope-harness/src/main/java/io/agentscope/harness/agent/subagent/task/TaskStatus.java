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
package io.agentscope.harness.agent.subagent.task;

import java.util.Locale;

/**
 * Lifecycle status of a background subagent task. Terminal statuses ({@link #isTerminal()}) will
 * never change, so status checks can be skipped for finished tasks.
 */
public enum TaskStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED;

    /**
     * Parses an optional task list filter without depending on the JVM locale.
     *
     * @param filter the status name, or null, blank, or {@code all} for an unfiltered list
     * @return the selected status, or null for an unfiltered list
     * @throws IllegalArgumentException if the filter is not recognized
     */
    public static TaskStatus parseFilter(String filter) {
        if (filter == null) {
            return null;
        }
        String normalized = filter.strip().toUpperCase(Locale.ROOT);
        if (normalized.isEmpty() || normalized.equals("ALL")) {
            return null;
        }
        try {
            return valueOf(normalized);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown task status filter: " + filter, e);
        }
    }

    /**
     * Whether this status represents a final state that will never change. Useful for skipping
     * redundant status polling on tasks that are already done.
     */
    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED || this == CANCELLED;
    }
}
