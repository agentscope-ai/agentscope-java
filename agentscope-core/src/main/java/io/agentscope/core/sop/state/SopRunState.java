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
package io.agentscope.core.sop.state;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.agentscope.core.message.Msg;
import io.agentscope.core.state.State;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Progress of a single SOP run, independent of the agents' own conversation state.
 * The input and step lists have fixed order. Each run owns its mutable step states.
 */
public record SopRunState(
        String id, List<Msg> inputs, List<SopStepRunState> steps, String createdAt)
        implements State {

    /** Start a run with a fresh identity and the supplied per-run step states. */
    public SopRunState(List<Msg> inputs, List<SopStepRunState> steps) {
        this(UUID.randomUUID().toString(), inputs, steps, Instant.now().toString());
    }

    public SopRunState {
        Objects.requireNonNull(id, "id");
        inputs = List.copyOf(inputs);
        steps = List.copyOf(steps);
        Objects.requireNonNull(createdAt, "createdAt");
    }

    /** Derive progress from the current steps, ignoring any cached phase in stored JSON. */
    @JsonProperty(value = "phase", access = JsonProperty.Access.READ_ONLY)
    public SopPhase phase() {
        EnumSet<SopPhase> phases = EnumSet.noneOf(SopPhase.class);
        for (SopStepRunState step : steps) {
            phases.add(step.getPhase());
        }
        if (phases.isEmpty()) {
            return SopPhase.PENDING;
        }
        if (phases.size() == 1) {
            return phases.iterator().next();
        }
        if (phases.contains(SopPhase.FAILED)) {
            return SopPhase.FAILED;
        }
        return phases.contains(SopPhase.AWAITING) ? SopPhase.AWAITING : SopPhase.RUNNING;
    }
}
