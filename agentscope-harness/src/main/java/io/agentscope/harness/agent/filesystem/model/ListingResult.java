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
package io.agentscope.harness.agent.filesystem.model;

import java.util.Objects;

/**
 * A directory listing or search result together with the backend's truncation signal.
 * A truncated query can return usable rows (even an empty page) or an error. A false
 * flag means that the backend did not report truncation. Tool display limits are separate.
 *
 * @param result the ordinary ls, glob or grep result
 * @param truncated whether the backend reported incomplete output
 */
public record ListingResult<R>(R result, boolean truncated) {
    public ListingResult {
        Objects.requireNonNull(result, "result");
    }

    /** Wrap a result from a backend that did not report truncation. */
    public static <R> ListingResult<R> of(R result) {
        return new ListingResult<>(result, false);
    }
}
