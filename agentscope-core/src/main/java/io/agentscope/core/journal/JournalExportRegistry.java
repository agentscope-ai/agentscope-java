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
package io.agentscope.core.journal;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Process-wide export sinks per Thread.
 *
 * <p>An invocation journal and a settlement journal are different instances for the same Thread.
 * A sink registered through the recorder must still see settlement writes, so the registration is
 * keyed by Thread rather than by journal instance.
 */
public final class JournalExportRegistry {
    private static final Map<String, Map<String, JournalExportSink>> SINKS =
            new ConcurrentHashMap<>();

    private JournalExportRegistry() {}

    public static void register(String threadKey, JournalExportSink sink) {
        if (threadKey == null || sink == null) return;
        SINKS.computeIfAbsent(threadKey, key -> new ConcurrentHashMap<>()).put(sink.name(), sink);
    }

    public static Collection<JournalExportSink> sinks(String threadKey) {
        var sinks = threadKey == null ? null : SINKS.get(threadKey);
        return sinks == null ? List.of() : List.copyOf(sinks.values());
    }
}
