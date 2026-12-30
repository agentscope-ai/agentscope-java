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
package io.agentscope.core.classifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ClassifierPrimitivesTest {
    @Test
    void binaryUsesProbabilityOfTrue() {
        var question = new BinaryQuestion(" ", new BinaryCriteria("yes", "\t"));
        assertNull(question.instructions());
        assertEquals(new BinaryCriteria("yes", null), question.criteria());
        assertEquals(new BinaryCriteria(null, null), new BinaryCriteria(" ", ""));
        assertNull(new BinaryQuestion("test").criteria());
        for (double p : new double[] {0, .65, 1}) {
            var answer = new BinaryAnswer(p);
            assertEquals(p, answer.probability());
            assertTrue(question.accepts(answer));
        }
        reject(question, new ChoiceAnswer("yes"));
        reject(question, new ScoreAnswer(1));
    }

    @Test
    void rejectsInvalidProbabilitiesAndScores() {
        for (double p :
                new double[] {
                    -.01, 1.01, Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY
                }) {
            assertThrows(IllegalArgumentException.class, () -> new BinaryAnswer(p));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new ScoreAnswer(0, p, Map.of(), Map.of()));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new ScoreAnswer(0, null, Map.of(), Map.of(0, p)));
        }
        for (double score :
                new double[] {-1, Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY}) {
            assertThrows(IllegalArgumentException.class, () -> new ScoreAnswer(score));
        }
    }

    @Test
    void rubricSnapshotsLevelsWithoutProviderLimits() {
        var levels = new ArrayList<>(List.of(new ScoreQuestion.Level("low", "  ")));
        var question = new ScoreQuestion("\t", levels);
        levels.clear();
        assertEquals(ScoreQuestion.ofLabels(null, List.of("low")), question);
        assertEquals(List.of(new ScoreQuestion.Level("low")), question.levels());
        assertThrows(UnsupportedOperationException.class, question.levels()::clear);
        assertTrue(question.accepts(new ScoreAnswer(0)));
        reject(question, new ScoreAnswer(.1));
        assertTrue(
                ScoreQuestion.ofLabels("many", Collections.nCopies(11, "label"))
                        .accepts(new ScoreAnswer(10)));
        assertEquals(
                "levels",
                assertThrows(NullPointerException.class, () -> new ScoreQuestion(null, null))
                        .getMessage());
        assertEquals(
                "labels",
                assertThrows(NullPointerException.class, () -> ScoreQuestion.ofLabels(null, null))
                        .getMessage());
        assertThrows(
                NullPointerException.class,
                () -> new ScoreQuestion(null, Collections.singletonList(null)));
        assertThrows(IllegalArgumentException.class, () -> ScoreQuestion.ofLabels(null, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new ScoreQuestion.Level(" "));
        assertThrows(NullPointerException.class, () -> new ScoreQuestion.Level(null));
    }

    @Test
    void scoreSnapshotsBothMapsAndChecksCoverageIndependently() {
        var question = ScoreQuestion.ofLabels("rate", List.of("bad", "good", "great"));
        var legend = new LinkedHashMap<Integer, String>();
        legend.put(2, "great");
        legend.put(0, "bad");
        legend.put(1, "good");
        var probabilities = new LinkedHashMap<Integer, Double>();
        probabilities.put(0, 0.0);
        probabilities.put(2, .25);
        probabilities.put(1, .75);
        var answer = new ScoreAnswer(1.25, 1.0, legend, probabilities);
        legend.clear();
        probabilities.clear();
        assertEquals(List.of(2, 0, 1), List.copyOf(answer.legend().keySet()));
        assertEquals(List.of(0, 2, 1), List.copyOf(answer.probabilities().keySet()));
        assertThrows(UnsupportedOperationException.class, answer.legend()::clear);
        assertThrows(UnsupportedOperationException.class, answer.probabilities()::clear);
        assertTrue(question.accepts(answer));
        assertTrue(question.accepts(new ScoreAnswer(2, 0.0, answer.legend(), Map.of())));
        assertTrue(question.accepts(new ScoreAnswer(0, null, Map.of(), answer.probabilities())));
        assertEquals(new ScoreAnswer(2, null, Map.of(), Map.of()), new ScoreAnswer(2));
        reject(question, new BinaryAnswer(1));
        reject(question, new ScoreAnswer(2.5));
        reject(question, new ScoreAnswer(1, null, Map.of(0, "bad", 1, "good"), Map.of()));
        reject(question, new ScoreAnswer(1, null, Map.of(), Map.of(0, .2, 1, .3, 3, .5)));
    }

    @Test
    void scoreLegendAllowsProviderDescriptionsAndEnforcesIndexCoverage() {
        var question = ScoreQuestion.ofLabels(null, List.of("low", "high"));
        var described =
                new ScoreAnswer(
                        1.0,
                        null,
                        Map.of(0, "low: negligible damage", 1, "high: item unusable"),
                        Map.of(0, 0.0, 1, 1.0));
        assertTrue(question.accepts(described));
        var response =
                new ClassifierResponse(
                        new ClassifierRequest(
                                new ClassifierRequest.Text("item"), Map.of("severity", question)),
                        Map.of("severity", described));
        assertEquals(
                "high: item unusable",
                response.answer("severity", ScoreAnswer.class).legend().get(1));

        reject(question, new ScoreAnswer(1.0, null, Map.of(0, "low"), Map.of(0, 1.0)));
        reject(question, new ScoreAnswer(1.0, null, Map.of(), Map.of(0, 1.0)));
        reject(
                question,
                new ScoreAnswer(1.0, null, Map.of(0, "low", 2, "high"), Map.of(0, 0.5, 2, 0.5)));
        reject(question, new ScoreAnswer(1.0, null, Map.of(2, "high"), Map.of(2, 1.0)));
        reject(question, new ScoreAnswer(2.0, null, Map.of(), Map.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScoreAnswer(1.0, null, Map.of(0, "low"), Map.of(1, 1.0)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScoreAnswer(1.0, null, Map.of(-1, "low"), Map.of()));
    }

    @Test
    void rejectsInvalidMaps() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScoreAnswer(0, null, Map.of(0, "a"), Map.of(1, 1.0)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScoreAnswer(0, null, Map.of(-1, "a"), Map.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScoreAnswer(0, null, Map.of(), Map.of(-1, 0.0)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ScoreAnswer(0, null, Map.of(0, " "), Map.of()));
        assertThrows(NullPointerException.class, () -> new ScoreAnswer(0, null, null, Map.of()));
        assertThrows(NullPointerException.class, () -> new ScoreAnswer(0, null, Map.of(), null));
        assertThrows(
                NullPointerException.class,
                () -> new ScoreAnswer(0, null, Collections.singletonMap(null, "a"), Map.of()));
        assertThrows(
                NullPointerException.class,
                () -> new ScoreAnswer(0, null, Collections.singletonMap(0, null), Map.of()));
        assertThrows(
                NullPointerException.class,
                () -> new ScoreAnswer(0, null, Map.of(), Collections.singletonMap(null, 1.0)));
        assertThrows(
                NullPointerException.class,
                () -> new ScoreAnswer(0, null, Map.of(), Collections.singletonMap(0, null)));
    }

    @Test
    void refusalsDoNotInvalidateSiblingAnswers() {
        var request =
                new ClassifierRequest(
                        new ClassifierRequest.Text("test"),
                        Map.of(
                                "binary",
                                new BinaryQuestion(null),
                                "score",
                                ScoreQuestion.ofLabels(null, List.of("low", "high"))));
        var refused = new RefusalAnswer();
        assertEquals(
                .5,
                new ClassifierResponse(
                                request, Map.of("binary", refused, "score", new ScoreAnswer(.5)))
                        .answer("score", ScoreAnswer.class)
                        .score());
        assertEquals(
                1,
                new ClassifierResponse(
                                request, Map.of("score", refused, "binary", new BinaryAnswer(1)))
                        .answer("binary", BinaryAnswer.class)
                        .probability());
    }

    private static void reject(ClassifierQuestion question, ClassifierAnswer answer) {
        assertFalse(question.accepts(answer));
        var request =
                new ClassifierRequest(new ClassifierRequest.Text("test"), Map.of("q", question));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ClassifierResponse(request, Map.of("q", answer)));
    }
}
