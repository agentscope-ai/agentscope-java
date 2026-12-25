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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class ClassifierModelTest {

    private static final ClassifierRequest.Text TEXT = new ClassifierRequest.Text("Hello");
    private static final ChoiceQuestion TOPIC =
            new ChoiceQuestion(
                    "Select a topic", Map.of("orders", "Order status", "other", "Other"));

    private record ScoreAnswer(double score) implements ClassifierAnswer {}

    private record ScoreQuestion(String instructions) implements ClassifierQuestion {
        @Override
        public boolean accepts(ClassifierAnswer answer) {
            return answer instanceof ScoreAnswer;
        }
    }

    @Test
    void matchesDifferentAnswerTypesByNameNotPosition() {
        var questions = new LinkedHashMap<String, ClassifierQuestion>();
        questions.put("topic", TOPIC);
        questions.put("quality", new ScoreQuestion("Rate the reply"));
        var request =
                new ClassifierRequest(
                        new ClassifierRequest.Text("Where is my order?"),
                        questions,
                        Map.of("locale", "en"));
        var topic = new ChoiceAnswer("orders", 0.92, Map.of("orders", 0.87, "other", 0.13));
        ClassifierModel classifier =
                input ->
                        Mono.fromSupplier(
                                () -> {
                                    assertEquals(
                                            new ClassifierRequest.Text("Where is my order?"),
                                            input.state());
                                    assertEquals("en", input.options().get("locale"));
                                    assertEquals(TOPIC, input.questions().get("topic"));
                                    var answers = new LinkedHashMap<String, ClassifierAnswer>();
                                    answers.put("quality", new ScoreAnswer(3.5));
                                    answers.put("topic", topic);
                                    return new ClassifierResponse(input, answers);
                                });

        StepVerifier.create(classifier.classify(request))
                .assertNext(
                        response -> {
                            assertEquals(topic, response.answers().get("topic"));
                            assertEquals(
                                    3.5, response.answer("quality", ScoreAnswer.class).score());
                        })
                .verifyComplete();
    }

    @Test
    void preservesOptionalDescriptionsAndMissingProbabilities() {
        var criteria = new LinkedHashMap<String, String>();
        criteria.put("yes", null);
        criteria.put("no", "Not requested");
        var question = new ChoiceQuestion(null, criteria);
        var request =
                new ClassifierRequest(
                        new ClassifierRequest.Json(Map.of("messages", List.of("Hello"))),
                        Map.of("followUp", question));
        var answer = new ChoiceAnswer("yes");
        var response = new ClassifierResponse(request, Map.of("followUp", answer));

        criteria.clear();
        assertEquals(List.of("yes", "no"), List.copyOf(question.criteria().keySet()));
        assertNull(question.criteria().get("yes"));
        assertNull(answer.confidence());
        assertTrue(answer.probabilities().isEmpty());
        assertTrue(request.options().isEmpty());
        assertEquals(answer, response.answers().get("followUp"));
    }

    @Test
    void rejectsUnknownNamesOrWrongAnswerTypesOnLookup() {
        var request =
                new ClassifierRequest(new ClassifierRequest.Text("Hello"), Map.of("topic", TOPIC));
        var response = new ClassifierResponse(request, Map.of("topic", new ChoiceAnswer("other")));
        assertThrows(
                IllegalArgumentException.class,
                () -> response.answer("unknown", ChoiceAnswer.class));
        assertThrows(ClassCastException.class, () -> response.answer("topic", ScoreAnswer.class));
    }

    @Test
    void snapshotsMapsAcrossTheReactiveBoundary() {
        var state = new LinkedHashMap<String, Object>();
        state.put("text", "Hello");
        var questions = new LinkedHashMap<>(Map.of("topic", TOPIC));
        var options = new LinkedHashMap<>(Map.of("locale", "en"));
        var json = new ClassifierRequest.Json(state);
        var request = new ClassifierRequest(json, questions, options);
        var probabilities = new LinkedHashMap<>(Map.of("orders", 1.0, "other", 0.0));
        var answer = new ChoiceAnswer("orders", null, probabilities);
        var answers = new LinkedHashMap<>(Map.of("topic", answer));
        var response = new ClassifierResponse(request, answers);

        state.clear();
        questions.clear();
        options.clear();
        probabilities.clear();
        answers.clear();
        assertEquals("Hello", json.value().get("text"));
        assertEquals(TOPIC, request.questions().get("topic"));
        assertEquals("en", request.options().get("locale"));
        assertEquals(1.0, answer.probabilities().get("orders"));
        assertEquals(answer, response.answers().get("topic"));
        assertThrows(UnsupportedOperationException.class, json.value()::clear);
        assertThrows(UnsupportedOperationException.class, request.questions()::clear);
        assertThrows(UnsupportedOperationException.class, request.options()::clear);
        assertThrows(UnsupportedOperationException.class, TOPIC.criteria()::clear);
        assertThrows(UnsupportedOperationException.class, answer.probabilities()::clear);
        assertThrows(UnsupportedOperationException.class, response.answers()::clear);
    }

    @Test
    void rejectsMissingOrUnnamedQuestionsAndChoices() {
        var state = new ClassifierRequest.Text("Hello");
        assertThrows(IllegalArgumentException.class, () -> new ClassifierRequest(state, Map.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ClassifierRequest(state, Map.of(" ", TOPIC)));
        assertThrows(IllegalArgumentException.class, () -> new ChoiceQuestion(null, Map.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ChoiceQuestion(null, Map.of(" ", "Invalid")));
        assertThrows(IllegalArgumentException.class, () -> new ChoiceAnswer(""));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ChoiceAnswer("orders", null, Map.of("other", 1.0)));
    }

    @Test
    void rejectsNonFiniteAndOutOfRangeValues() {
        for (double invalid : new double[] {-0.1, 1.1, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new ChoiceAnswer("orders", invalid, Map.of()));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new ChoiceAnswer("orders", null, Map.of("orders", invalid)));
        }
    }

    @Test
    void rejectsMissingExtraOrIncompatibleAnswers() {
        var request =
                new ClassifierRequest(new ClassifierRequest.Text("Hello"), Map.of("topic", TOPIC));
        var answer = new ChoiceAnswer("other");
        assertThrows(
                IllegalArgumentException.class, () -> new ClassifierResponse(request, Map.of()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ClassifierResponse(request, Map.of("topic", answer, "extra", answer)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ClassifierResponse(request, Map.of("topic", new ScoreAnswer(1))));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ClassifierResponse(
                                request, Map.of("topic", new ChoiceAnswer("missing"))));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ClassifierResponse(
                                request,
                                Map.of(
                                        "topic",
                                        new ChoiceAnswer(
                                                "other",
                                                0.8,
                                                Map.of("other", 0.8, "unknown", 0.2)))));
    }

    @Test
    void emitsOneResponseWhenAnIndividualQuestionIsDeclined() {
        var request =
                new ClassifierRequest(
                        TEXT,
                        Map.of("topic", TOPIC, "quality", new ScoreQuestion("Rate the reply")));
        var topic = new ChoiceAnswer("orders");
        ClassifierModel classifier =
                input ->
                        Mono.fromSupplier(
                                () ->
                                        new ClassifierResponse(
                                                input,
                                                Map.of(
                                                        "topic",
                                                        topic,
                                                        "quality",
                                                        new RefusalAnswer())));

        StepVerifier.create(classifier.classify(request))
                .assertNext(
                        response -> {
                            assertEquals(topic, response.answer("topic", ChoiceAnswer.class));
                            assertInstanceOf(RefusalAnswer.class, response.answer("quality"));
                            assertEquals(
                                    new RefusalAnswer(),
                                    response.answer("quality", RefusalAnswer.class));
                            assertThrows(
                                    ClassCastException.class,
                                    () -> response.answer("quality", ScoreAnswer.class));
                            assertThrows(
                                    IllegalArgumentException.class,
                                    () -> response.answer("unknown"));
                        })
                .verifyComplete();
    }

    @Test
    void refusalDoesNotRelaxNameChecksOrValidationOfOtherAnswers() {
        var request = new ClassifierRequest(TEXT, Map.of("topic", TOPIC, "other", TOPIC));
        var refusal = new RefusalAnswer();
        assertThrows(
                IllegalArgumentException.class,
                () -> new ClassifierResponse(request, Map.of("topic", refusal)));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ClassifierResponse(request, Map.of("topic", refusal, "extra", refusal)));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ClassifierResponse(
                                request,
                                Map.of("topic", refusal, "other", new ChoiceAnswer("invalid"))));
        var response = new ClassifierResponse(request, Map.of("topic", refusal, "other", refusal));
        assertEquals(refusal, response.answer("topic"));
        assertEquals(refusal, response.answer("other"));
    }

    @Test
    void providerFailuresAndUnsupportedQuestionsSignalErrors() {
        var request = new ClassifierRequest(TEXT, Map.of("topic", TOPIC));
        for (var expected :
                List.of(
                        new IllegalStateException("Provider unavailable"),
                        new UnsupportedOperationException("Unsupported question"))) {
            ClassifierModel classifier = input -> Mono.error(expected);
            StepVerifier.create(classifier.classify(request))
                    .verifyErrorMatches(error -> error == expected);
        }
    }

    @Test
    void requestKeepsValueSemanticsAndConcreteAccessors() {
        Map<String, ChoiceQuestion> questions = Map.of("topic", TOPIC);
        Map<String, String> options = Map.of("locale", "en");
        var request = new ClassifierRequest(TEXT, questions, options);
        var same = new ClassifierRequest(new ClassifierRequest.Text("Hello"), questions, options);
        Map<String, ClassifierQuestion> returnedQuestions = request.questions();
        Map<String, Object> returnedOptions = request.options();

        assertEquals(questions, returnedQuestions);
        assertEquals(options, returnedOptions);
        assertEquals(same, request);
        assertEquals(same.hashCode(), request.hashCode());
        assertNotEquals(null, request);
        assertNotEquals(
                new ClassifierRequest(new ClassifierRequest.Text("Different"), questions, options),
                request);
        assertNotEquals(
                new ClassifierRequest(TEXT, Map.of("anotherTopic", TOPIC), options), request);
        assertNotEquals(new ClassifierRequest(TEXT, questions, Map.of("locale", "fr")), request);
        assertEquals(
                new ClassifierRequest(TEXT, questions, Map.of()),
                new ClassifierRequest(TEXT, questions));
        assertEquals(
                "ClassifierRequest[state=Text[value=Hello], questions="
                        + questions
                        + ", options={locale=en}]",
                request.toString());
    }
}
