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
package io.agentscope.core.diagnostics;

import java.util.List;

/**
 * In-memory fingerprint of one prepared model request. It contains only digests, weights and
 * small structural counters; request text never enters the snapshot.
 */
record PromptCacheSnapshot(
        String modelIdentity,
        List<Section> sections,
        int totalWeight,
        int messageCount,
        int toolCount,
        int activeGroupCount) {

    PromptCacheSnapshot {
        sections = List.copyOf(sections);
    }

    record Section(String label, String hash, int weight, boolean synthetic) {}
}
