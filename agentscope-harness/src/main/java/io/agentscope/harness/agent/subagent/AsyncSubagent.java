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
package io.agentscope.harness.agent.subagent;

import io.agentscope.harness.agent.HarnessAgent;
import java.util.Objects;
import java.util.function.Supplier;

/** One allowed background worker and the defaults for its delegated Jobs. */
public record AsyncSubagent(
        String name,
        String description,
        Target target,
        boolean includeParentContext,
        boolean wakeOnCompletion) {
    /** Deployment-specific target, interpreted when the execution host assembles the definition. */
    public interface Target {}

    public record Local(Supplier<HarnessAgent.Builder> factory) implements Target {
        public Local {
            Objects.requireNonNull(factory, "factory");
        }
    }

    public AsyncSubagent {
        if (name == null || name.isBlank() || description == null || description.isBlank())
            throw new IllegalArgumentException("An async subagent needs a name and description");
        Objects.requireNonNull(target, "target");
    }

    public AsyncSubagent includeParentContext(boolean enabled) {
        return new AsyncSubagent(name, description, target, enabled, wakeOnCompletion);
    }

    public AsyncSubagent wakeOnCompletion(boolean enabled) {
        return new AsyncSubagent(name, description, target, includeParentContext, enabled);
    }
}
