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
package io.agentscope.extensions.drift;

import io.agentscope.core.agent.ThreadKey;
import java.util.List;

/** 不可变的旁路观测结果；标签不代表任务质量或上下文污染诊断。 */
public record DriftSnapshot(
        ThreadKey threadKey,
        long version,
        long submittedTurns,
        long processedTurns,
        Double deviation,
        Double continuity,
        Label label,
        int decidedCount,
        long droppedTurns,
        long failedTurns,
        long droppedNotifications,
        long listenerFailures,
        List<Turn> turns) {

    public DriftSnapshot {
        turns = List.copyOf(turns);
    }

    public enum Label {
        DEEP,
        EXTEND,
        SPIN,
        DRIFT,
        UNAVAILABLE
    }

    public enum Transition {
        NONE,
        PENDING,
        ROOTED,
        ORPHAN,
        INSUFFICIENT_EVIDENCE
    }

    /** text 是有界的用户原文，缺失轮为空；sequence 按非空用户输入批次编号。 */
    public record Turn(
            long sequence,
            String text,
            boolean truncated,
            Double distance,
            Transition transition,
            boolean available) {}
}
