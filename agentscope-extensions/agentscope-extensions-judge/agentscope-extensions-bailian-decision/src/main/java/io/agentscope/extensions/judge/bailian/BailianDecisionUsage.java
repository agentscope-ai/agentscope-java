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

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Metering reported by the Bailian decision model.
 *
 * <p>Bailian reports input tokens only. A {@code null} value means the provider did not report
 * the figure; it is never replaced with zero.
 *
 * @param inputTokens provider-reported input tokens, or {@code null} when not reported
 */
public record BailianDecisionUsage(@JsonProperty("input_tokens") Long inputTokens) {}
