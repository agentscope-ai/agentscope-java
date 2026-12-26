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

/** Asks how likely a condition is to be true. */
public record BinaryQuestion(String instructions, BinaryCriteria criteria)
        implements ClassifierQuestion {
    /** Creates a question, treating blank instructions as missing. */
    public BinaryQuestion {
        if (instructions != null && instructions.isBlank()) {
            instructions = null;
        }
    }

    /** Creates a question without true/false descriptions. */
    public BinaryQuestion(String instructions) {
        this(instructions, null);
    }

    /** {@inheritDoc} */
    @Override
    public boolean accepts(ClassifierAnswer answer) {
        return answer instanceof BinaryAnswer;
    }
}
