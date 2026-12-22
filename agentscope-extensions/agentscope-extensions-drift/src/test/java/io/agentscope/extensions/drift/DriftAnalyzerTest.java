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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.extensions.drift.DriftSnapshot.Label;
import io.agentscope.extensions.drift.DriftSnapshot.Transition;
import org.junit.jupiter.api.Test;

class DriftAnalyzerTest {
    private final DriftAnalyzer analyzer = new DriftAnalyzer(DriftConfig.defaults());
    private final double[] a = {1, 0};
    private final double[] b = {0, 1};

    private void accept(int sequence, double[] vector) {
        analyzer.accept(sequence, "input-" + sequence, false, vector);
    }

    @Test
    void confirmsOnExactlyKthTurnAndBackfillsOriginalCandidate() {
        accept(1, a);
        accept(2, b);
        accept(3, b);
        accept(4, b);
        assertEquals(Transition.PENDING, analyzer.turns().get(1).transition());
        assertEquals(0, analyzer.decidedCount());
        accept(5, a);
        assertEquals(Transition.ROOTED, analyzer.turns().get(1).transition());
        assertEquals(Transition.NONE, analyzer.turns().get(4).transition());
        assertEquals(1, analyzer.decidedCount());
        assertEquals(1.0, analyzer.continuity());
        accept(6, b);
        assertEquals(0.0, analyzer.turns().get(5).distance(), 1e-12);
    }

    @Test
    void orphanReducesContinuityAndExpiresByCandidatePosition() {
        accept(1, a);
        accept(2, b);
        accept(3, a);
        accept(4, a);
        accept(5, a);
        assertEquals(Transition.ORPHAN, analyzer.turns().get(1).transition());
        assertEquals(0.0, analyzer.continuity());
        assertEquals(Label.SPIN, analyzer.label());
        for (int i = 6; i <= 34; i++) accept(i, a);
        assertEquals(32, analyzer.turns().size());
        assertEquals(0, analyzer.decidedCount());
        assertEquals(1.0, analyzer.continuity());
    }

    @Test
    void missingEvidenceCannotEstablishOrphanButCanStillConfirmSupport() {
        accept(1, a);
        accept(2, b);
        analyzer.missing(3);
        accept(4, a);
        accept(5, a);
        assertEquals(Transition.INSUFFICIENT_EVIDENCE, analyzer.turns().get(1).transition());
        assertEquals(0, analyzer.decidedCount());
        DriftAnalyzer supported = new DriftAnalyzer(DriftConfig.defaults());
        supported.accept(1, "a", false, a);
        supported.accept(2, "b", false, b);
        supported.missing(3);
        supported.accept(4, "b", false, b);
        supported.accept(5, "b", false, b);
        assertEquals(Transition.ROOTED, supported.turns().get(1).transition());
    }

    @Test
    void gradualExplorationDoesNotProduceCandidatesFromAccumulatedDistance() {
        for (int i = 1; i <= 50; i++) {
            double angle = i * 0.06;
            accept(i, new double[] {Math.cos(angle), Math.sin(angle)});
        }
        assertTrue(analyzer.turns().stream().allMatch(t -> t.transition() == Transition.NONE));
        assertEquals(Label.DEEP, analyzer.label());
    }

    @Test
    void persistentNewTopicDoesNotCreateCandidateEveryTurn() {
        accept(1, a);
        for (int i = 2; i <= 16; i++) accept(i, b);
        assertEquals(
                1,
                analyzer.turns().stream().filter(t -> t.transition() != Transition.NONE).count());
    }

    @Test
    void largeGapRemainsBoundedAndMakesMetricsUnavailable() {
        accept(1, a);
        accept(2, b);
        analyzer.missing(1_000_000);
        assertEquals(32, analyzer.turns().size());
        assertEquals(1_000_000, analyzer.processed());
        assertNull(analyzer.deviation());
        assertNull(analyzer.continuity());
        assertEquals(Label.UNAVAILABLE, analyzer.label());
    }

    @Test
    void opposingSupportVectorsFallBackToCandidateBaseline() {
        DriftConfig config =
                new DriftConfig(
                        4,
                        1,
                        1,
                        .2,
                        .25,
                        .35,
                        2,
                        .35,
                        .5,
                        java.time.Duration.ofSeconds(1),
                        2,
                        2,
                        32,
                        8,
                        1);
        DriftAnalyzer analyzer = new DriftAnalyzer(config);
        analyzer.accept(1, "a", false, new double[] {1, 0});
        analyzer.accept(2, "candidate", false, new double[] {0, 1});
        analyzer.accept(3, "opposite", false, new double[] {0, -1});
        assertEquals(Transition.ROOTED, analyzer.turns().get(1).transition());
        assertEquals(1.0, analyzer.continuity());
        assertDoesNotThrow(() -> analyzer.missing(4));
    }

    @Test
    void consecutiveUnrelatedInputsShareOneCandidateAndDelayDriftUntilSettlement() {
        for (int i = 1; i <= 9; i++) {
            int topic = i == 6 ? 1 : i == 7 ? 2 : i == 8 ? 3 : 0;
            double[] vector = new double[4];
            vector[topic] = 1;
            accept(i, vector);
            if (i == 7 || i == 8) {
                assertEquals(Label.EXTEND, analyzer.label());
                assertEquals(0, analyzer.decidedCount());
            }
        }
        assertEquals(Label.DRIFT, analyzer.label());
        assertEquals(1, analyzer.decidedCount());
        assertEquals(Transition.ORPHAN, analyzer.turns().get(5).transition());
        assertEquals(Transition.NONE, analyzer.turns().get(6).transition());
        assertEquals(Transition.NONE, analyzer.turns().get(7).transition());
    }

    @Test
    void highThresholdsIncludeEqualityAndAllFourLabelsAreReachable() {
        for (double threshold : new double[] {0.25, Math.nextUp(0.25)}) {
            var config =
                    new DriftConfig(
                            4,
                            1,
                            1,
                            .2,
                            .25,
                            .35,
                            .2,
                            threshold,
                            1.0,
                            java.time.Duration.ofSeconds(1),
                            1,
                            1,
                            32,
                            8,
                            1);
            var subject = new DriftAnalyzer(config);
            subject.accept(1, "a", false, a);
            assertEquals(Label.DEEP, subject.label());
            subject.accept(2, "b", false, b);
            assertEquals(threshold == .25 ? Label.EXTEND : Label.DEEP, subject.label());
            assertEquals(0, subject.decidedCount());
            // D remains exactly .25 after an orphan settles.
            subject.accept(3, "unsupported", false, new double[] {.75, Math.sqrt(7) / 4});
            assertEquals(threshold == .25 ? Label.DRIFT : Label.SPIN, subject.label());
            assertEquals(0.0, subject.continuity());
            subject.missing(4);
            assertEquals(Label.UNAVAILABLE, subject.label());
        }
    }

    @Test
    void validatesVectorsAndNormalizesWithoutOverflow() {
        assertArrayEquals(
                new double[] {Math.sqrt(0.5), Math.sqrt(0.5)},
                DriftAnalyzer.unit(new double[] {Double.MAX_VALUE, Double.MAX_VALUE}, 2),
                1e-12);
        for (double[] invalid :
                new double[][] {{}, {0, 0}, {Double.NaN}, {Double.POSITIVE_INFINITY}}) {
            assertThrows(IllegalArgumentException.class, () -> DriftAnalyzer.unit(invalid, 8));
        }
        accept(1, a);
        assertThrows(IllegalArgumentException.class, () -> accept(2, new double[] {1}));
        assertEquals(1, analyzer.processed());
    }
}
