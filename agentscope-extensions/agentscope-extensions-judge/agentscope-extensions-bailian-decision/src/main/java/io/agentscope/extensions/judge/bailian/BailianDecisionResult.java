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
package io.agentscope.extensions.judge.bailian;

import io.agentscope.extensions.judge.jev.Answer;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Validated response of the Bailian decision model.
 *
 * <p>Answers reuse the System One answer types from {@code agentscope-extensions-jev}: {@link
 * io.agentscope.extensions.judge.jev.NoulAnswer}, {@link
 * io.agentscope.extensions.judge.jev.ChoiceAnswer} and {@link
 * io.agentscope.extensions.judge.jev.ScoreAnswer}.
 *
 * @param model model identity echoed by the provider
 * @param requestId provider request id for troubleshooting, or {@code null} when absent
 * @param answers answers keyed by the request's question ids
 * @param usage provider-reported metering; never {@code null}, fields may be {@code null}
 * @param latencyMs server-side latency in milliseconds, or {@code null} when absent
 */
public record BailianDecisionResult(
        String model,
        String requestId,
        Map<String, Answer> answers,
        BailianDecisionUsage usage,
        Double latencyMs) {

    public BailianDecisionResult {
        answers =
                answers == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(answers));
        usage = usage == null ? new BailianDecisionUsage(null) : usage;
    }
}
