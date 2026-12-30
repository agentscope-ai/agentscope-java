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

/** Optional descriptions of what counts as true and false. */
public record BinaryCriteria(String trueDescription, String falseDescription) {
    /** Creates criteria, treating blank descriptions as missing. */
    public BinaryCriteria {
        if (trueDescription != null && trueDescription.isBlank()) {
            trueDescription = null;
        }
        if (falseDescription != null && falseDescription.isBlank()) {
            falseDescription = null;
        }
    }
}
