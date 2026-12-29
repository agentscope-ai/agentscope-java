/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.sop;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.sop.state.SopPhase;
import io.agentscope.core.sop.state.SopStepRunState;
import io.agentscope.core.sop.state.VerificationResult;
import java.util.Objects;
import reactor.core.publisher.Flux;

/**
 * A reusable step definition. Subclasses keep all per-run progress in the supplied
 * {@link SopStepRunState} so that concurrent runs can share a definition.
 */
public abstract class SopStepBase {

    private final String subject;
    private final String description;
    private final int maxAttempts;

    /** Define a step with up to three attempts. */
    protected SopStepBase(String subject, String description) {
        this(subject, description, 3);
    }

    protected SopStepBase(String subject, String description, int maxAttempts) {
        this.subject = Objects.requireNonNull(subject, "subject");
        this.description = Objects.requireNonNull(description, "description");
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1");
        }
        this.maxAttempts = maxAttempts;
    }

    public final String subject() {
        return subject;
    }

    public final String description() {
        return description;
    }

    public final int maxAttempts() {
        return maxAttempts;
    }

    /** Override to declare the step's concrete state type for creation and restoration. */
    public Class<? extends SopStepRunState> stateType() {
        return SopStepRunState.class;
    }

    /**
     * Start or resume a single attempt in the caller's context. Record one verdict when
     * the attempt settles. A pause or interruption consumes no attempt.
     */
    public abstract Flux<AgentEvent> streamEvents(
            SopInput input, SopStepRunState state, RuntimeContext context);

    /**
     * Append the verdict and keep accepted work for the next step. A refusal clears
     * the submission for a fresh attempt. The engine enforces the attempt limit.
     */
    protected final void record(
            SopStepRunState state, boolean passed, String message, String verifier) {
        state.addVerification(new VerificationResult(passed, message, verifier));
        if (passed) {
            state.setPhase(SopPhase.COMPLETED);
        } else {
            state.setSubmission(null);
            state.setPhase(SopPhase.PENDING);
        }
    }
}
