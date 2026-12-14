/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.durable.store;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.ModelExecutions.Result;

/** Immutable, replayable output. Only references committed by the execution ledger are visible. */
public interface ModelOutputStore {
    /**
     * Durably store the completed response. The locator may contain an object reference or a broker position
     * that supports independent reads after consumer or process replacement.
     */
    JsonNode write(Result result);

    /** Read a completed response without advancing a consumer-group cursor. */
    Result read(JsonNode locator);
}
