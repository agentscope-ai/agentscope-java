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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class ClassifierValidationTest {

    private static final ClassifierRequest.Text TEXT = new ClassifierRequest.Text("Hello");
    private static final ChoiceQuestion TOPIC =
            new ChoiceQuestion(null, Map.of("orders", "Orders"));

    @Test
    void rejectsNullAndBlankProbabilityEntries() {
        var probabilities = new LinkedHashMap<>(Map.of("orders", 0.8));
        probabilities.put(null, 0.2);
        assertNullArgument(
                "probability name", () -> new ChoiceAnswer("orders", null, probabilities));

        probabilities.remove(null);
        probabilities.put(" ", 0.2);
        assertThrows(
                IllegalArgumentException.class,
                () -> new ChoiceAnswer("orders", null, probabilities));

        probabilities.remove(" ");
        probabilities.put("other", null);
        assertNullArgument("probability", () -> new ChoiceAnswer("orders", null, probabilities));
    }

    @Test
    void identifiesNullRequiredArguments() {
        var questions = Map.of("topic", TOPIC);
        var request = new ClassifierRequest(TEXT, questions);
        assertNullArgument("state", () -> new ClassifierRequest(null, questions));
        assertNullArgument("questions", () -> new ClassifierRequest(TEXT, null));
        assertNullArgument("options", () -> new ClassifierRequest(TEXT, questions, null));
        assertNullArgument("value", () -> new ClassifierRequest.Text(null));
        assertNullArgument("value", () -> new ClassifierRequest.Json(null));
        assertNullArgument("criteria", () -> new ChoiceQuestion(null, null));
        assertNullArgument("choice", () -> new ChoiceAnswer(null));
        assertNullArgument("probabilities", () -> new ChoiceAnswer("orders", null, null));
        assertNullArgument("request", () -> new ClassifierResponse(null, Map.of()));
        assertNullArgument("answers", () -> new ClassifierResponse(request, null));
    }

    @Test
    void rejectsNullNamesAndRequiredMapValues() {
        var questions = new LinkedHashMap<String, ClassifierQuestion>();
        questions.put(null, TOPIC);
        assertNullArgument("question name", () -> new ClassifierRequest(TEXT, questions));
        questions.clear();
        questions.put("topic", null);
        assertNullArgument("question", () -> new ClassifierRequest(TEXT, questions));

        var criteria = new LinkedHashMap<String, String>();
        criteria.put(null, "Unnamed choice");
        assertNullArgument("choice name", () -> new ChoiceQuestion(null, criteria));

        var request = new ClassifierRequest(TEXT, Map.of("topic", TOPIC));
        var answers = new LinkedHashMap<String, ClassifierAnswer>();
        answers.put("topic", null);
        assertNullArgument("answer", () -> new ClassifierResponse(request, answers));

        var response = new ClassifierResponse(request, Map.of("topic", new ChoiceAnswer("orders")));
        assertNullArgument("name", () -> response.answer(null, ChoiceAnswer.class));
        assertNullArgument("type", () -> response.answer("topic", null));
    }

    @Test
    void blankInstructionsUseTheSameFallbackAsMissingInstructions() {
        var criteria = TOPIC.criteria();
        assertNull(new ChoiceQuestion(null, criteria).instructions());
        assertNull(new ChoiceQuestion("", criteria).instructions());
        assertNull(new ChoiceQuestion(" \t\n", criteria).instructions());
        assertEquals(
                " Choose a topic ",
                new ChoiceQuestion(" Choose a topic ", criteria).instructions());
    }

    @Test
    void leavesJsonNullsAndOpaqueOptionsIntact() {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("unset", null);
        var json = new ClassifierRequest.Json(fields);
        var request = new ClassifierRequest(json, Map.of("topic", TOPIC), fields);

        assertTrue(json.value().containsKey("unset"));
        assertNull(json.value().get("unset"));
        assertTrue(request.options().containsKey("unset"));
        assertNull(request.options().get("unset"));
    }

    private static void assertNullArgument(String name, Executable executable) {
        assertEquals(name, assertThrows(NullPointerException.class, executable).getMessage());
    }
}
