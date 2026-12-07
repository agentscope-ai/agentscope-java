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
package io.agentscope.examples.documentation2.judge;

import io.agentscope.extensions.judge.bailian.BailianDecisionClient;
import io.agentscope.extensions.judge.bailian.BailianDecisionException;
import io.agentscope.extensions.judge.bailian.BailianDecisionResult;
import io.agentscope.extensions.judge.jev.ChoiceAnswer;
import io.agentscope.extensions.judge.jev.ChoiceQuestion;
import io.agentscope.extensions.judge.jev.NoulAnswer;
import io.agentscope.extensions.judge.jev.NoulQuestion;
import io.agentscope.extensions.judge.jev.ScoreAnswer;
import io.agentscope.extensions.judge.jev.ScoreQuestion;
import io.agentscope.extensions.judge.jev.SystemOneRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bailian decision-model examples. Running main makes a real request using DASHSCOPE_API_KEY,
 * BAILIAN_WORKSPACE_ID and BAILIAN_REGION (for example {@code cn-beijing}).
 */
public class BailianDecisionExample {
    public static void main(String[] args) {
        BailianDecisionClient client =
                BailianDecisionClient.builder()
                        .workspace(
                                System.getenv("BAILIAN_WORKSPACE_ID"),
                                System.getenv("BAILIAN_REGION"))
                        .model("decision-model")
                        .build();

        Map<String, Object> teams = new LinkedHashMap<>();
        teams.put("billing", "Payments, refunds and invoices");
        teams.put("technical", "Product failures and integration problems");
        SystemOneRequest request =
                SystemOneRequest.builder()
                        .state(
                                Map.of(
                                        "ticket_id",
                                        "T-1001",
                                        "content",
                                        "My payment has not arrived 24 hours after checkout."))
                        .question(
                                "department",
                                new ChoiceQuestion("Which team should handle this?", teams))
                        .question(
                                "escalate", new NoulQuestion("Should on-call be paged now?", null))
                        .question(
                                "severity",
                                new ScoreQuestion(
                                        "How severe is the problem?",
                                        List.of(
                                                "Minor, no feature affected",
                                                "Partly affected, a workaround exists",
                                                "Core feature unavailable, no workaround",
                                                "Severe business or security impact")))
                        .build();

        try {
            BailianDecisionResult result = client.decideBlocking(request);
            result.answers()
                    .forEach(
                            (id, answer) -> {
                                if (answer instanceof ChoiceAnswer choice) {
                                    System.out.println(
                                            id
                                                    + ": "
                                                    + choice.choice()
                                                    + " "
                                                    + choice.probabilities());
                                } else if (answer instanceof NoulAnswer noul) {
                                    System.out.println(id + ": p=" + noul.noul());
                                } else if (answer instanceof ScoreAnswer score) {
                                    System.out.println(
                                            id + ": " + score.score() + " / " + score.legend());
                                }
                            });
            Long inputTokens = result.usage().inputTokens();
            System.out.println(
                    "input tokens: " + (inputTokens == null ? "not reported" : inputTokens));
        } catch (BailianDecisionException e) {
            System.err.println(
                    "Bailian error "
                            + e.getErrorCode()
                            + " (request "
                            + e.getRequestId()
                            + "): "
                            + e.getMessage());
        }
    }
}
