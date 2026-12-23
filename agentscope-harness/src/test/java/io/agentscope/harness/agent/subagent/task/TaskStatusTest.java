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
package io.agentscope.harness.agent.subagent.task;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Locale;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Isolated("Changes the JVM default locale")
class TaskStatusTest {

    @ParameterizedTest
    @ValueSource(strings = {"en-US", "tr-TR", "az-AZ"})
    void filtersPreserveTheirMeaningAcrossLocales(String languageTag) {
        Locale original = Locale.getDefault();
        Locale display = Locale.getDefault(Locale.Category.DISPLAY);
        Locale format = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.forLanguageTag(languageTag));
            assertEquals(TaskStatus.PENDING, TaskStatus.parseFilter("pending"));
            assertEquals(TaskStatus.RUNNING, TaskStatus.parseFilter(" RuNnInG "));
            assertEquals(TaskStatus.COMPLETED, TaskStatus.parseFilter("COMPLETED"));
            assertEquals(TaskStatus.FAILED, TaskStatus.parseFilter("\tfailed\n"));
            assertEquals(TaskStatus.CANCELLED, TaskStatus.parseFilter("\u2003cancelled\u2003"));
            for (String unfiltered : new String[] {null, "", "\t\n", "\u2003", " all ", "ALL"}) {
                assertNull(TaskStatus.parseFilter(unfiltered));
            }
            assertThrows(IllegalArgumentException.class, () -> TaskStatus.parseFilter("runnning"));
        } finally {
            Locale.setDefault(original);
            Locale.setDefault(Locale.Category.DISPLAY, display);
            Locale.setDefault(Locale.Category.FORMAT, format);
        }
    }
}
