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

import java.time.Duration;
import java.util.Objects;

/**
 * 启发式算法参数与资源上限。距离采用范围为 [0, 2] 的余弦距离。
 * 默认阈值尚未经过业务数据校准。
 */
public record DriftConfig(
        int windowSize,
        int confirmationTurns,
        int requiredSupport,
        double baselineAlpha,
        double deviationAlpha,
        double shiftDistance,
        double supportDistance,
        double highDeviation,
        double highContinuity,
        Duration embeddingTimeout,
        int maxSessions,
        int queueCapacity,
        int maxTextChars,
        int maxDimensions,
        int listenerQueueCapacity) {

    public DriftConfig {
        if (confirmationTurns < 1
                || requiredSupport < 1
                || requiredSupport > confirmationTurns
                || windowSize <= confirmationTurns) {
            throw new IllegalArgumentException(
                    "Require windowSize > confirmationTurns >= requiredSupport >= 1");
        }
        fraction(baselineAlpha, "baselineAlpha", false);
        fraction(deviationAlpha, "deviationAlpha", false);
        distance(shiftDistance, "shiftDistance");
        distance(supportDistance, "supportDistance");
        distance(highDeviation, "highDeviation");
        fraction(highContinuity, "highContinuity", true);
        Objects.requireNonNull(embeddingTimeout, "embeddingTimeout");
        if (embeddingTimeout.isNegative()
                || embeddingTimeout.isZero()
                || embeddingTimeout.compareTo(Duration.ofDays(1)) > 0) {
            throw new IllegalArgumentException(
                    "embeddingTimeout must be positive and at most one day");
        }
        if (maxSessions < 1
                || queueCapacity < 1
                || maxTextChars < 1
                || maxDimensions < 1
                || listenerQueueCapacity < 1) {
            throw new IllegalArgumentException("Resource limits must be positive");
        }
    }

    public static DriftConfig defaults() {
        return new DriftConfig(
                32,
                3,
                2,
                0.2,
                0.25,
                0.35,
                0.20,
                0.35,
                0.5,
                Duration.ofSeconds(5),
                128,
                64,
                4096,
                8192,
                16);
    }

    private static void fraction(double value, String name, boolean zeroAllowed) {
        if (!Double.isFinite(value) || value > 1 || (zeroAllowed ? value < 0 : value <= 0)) {
            throw new IllegalArgumentException(
                    name + " must be in " + (zeroAllowed ? "[0, 1]" : "(0, 1]"));
        }
    }

    private static void distance(double value, String name) {
        if (!Double.isFinite(value) || value <= 0 || value > 2) {
            throw new IllegalArgumentException(name + " must be in (0, 2]");
        }
    }
}
