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
package io.agentscope.harness.agent.filesystem.remote.store;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits key lists so a statement stays under a back end's bound-parameter limit.
 *
 * <p>PostgreSQL and MySQL reject a statement with more than 65535 bound parameters, and {@link
 * BaseStore#getMany} compiles to one {@code IN (...)} per statement.
 */
public final class KeyBatches {

    /** Keys read per statement. */
    public static final int MAX_KEYS_PER_STATEMENT = 500;

    private KeyBatches() {}

    /** Contiguous batches of {@code keys}, in order, each at most {@link #MAX_KEYS_PER_STATEMENT}. */
    public static List<List<String>> of(List<String> keys) {
        List<List<String>> batches = new ArrayList<>();
        for (int from = 0; from < keys.size(); from += MAX_KEYS_PER_STATEMENT) {
            batches.add(keys.subList(from, Math.min(from + MAX_KEYS_PER_STATEMENT, keys.size())));
        }
        return batches;
    }
}
