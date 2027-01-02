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
package io.agentscope.core.tool.coding;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ShellEnvironmentTest {

    @Test
    void constructorCopiesVariablesIntoUnmodifiableView() {
        Map<String, String> gitVariables = new HashMap<>();
        gitVariables.put("FOO", "one");
        Map<String, Map<String, String>> source = new HashMap<>();
        source.put("git", gitVariables);

        ShellEnvironment environment = new ShellEnvironment(source);
        gitVariables.put("FOO", "two");
        source.put("npm", Map.of("BAR", "two"));

        assertEquals("one", environment.cliEnvironment().get("git").get("FOO"));
        assertEquals(1, environment.cliEnvironment().size());
        assertThrows(
                UnsupportedOperationException.class,
                () -> environment.cliEnvironment().put("npm", Map.of("BAR", "two")));
        assertThrows(
                UnsupportedOperationException.class,
                () -> environment.cliEnvironment().get("git").put("BAR", "two"));
    }

    @Test
    void constructorTreatsNullAndEmptyAsEmpty() {
        assertTrue(new ShellEnvironment(null).cliEnvironment().isEmpty());
        assertTrue(new ShellEnvironment(Map.of()).cliEnvironment().isEmpty());
    }

    @Test
    void constructorIgnoresEmptyCliVariables() {
        ShellEnvironment environment =
                new ShellEnvironment(Map.of("git", Map.of(), "npm", Map.of("FOO", "bar")));

        assertEquals(1, environment.cliEnvironment().size());
        assertEquals(Map.of("FOO", "bar"), environment.cliEnvironment().get("npm"));
        assertFalse(environment.cliEnvironment().containsKey("git"));
    }

    @Test
    void constructorRejectsEmptyCliType() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new ShellEnvironment(Map.of("", Map.of("FOO", "v"))));
    }

    @Test
    void constructorRejectsNullCliType() {
        Map<String, Map<String, String>> variables = new HashMap<>();
        variables.put(null, Map.of("FOO", "v"));

        assertThrows(IllegalArgumentException.class, () -> new ShellEnvironment(variables));
    }

    @Test
    void constructorRejectsEmptyName() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new ShellEnvironment(Map.of("git", Map.of("", "v"))));
    }

    @Test
    void constructorRejectsNullName() {
        Map<String, String> variables = new HashMap<>();
        variables.put(null, "v");

        assertThrows(
                IllegalArgumentException.class,
                () -> new ShellEnvironment(Map.of("git", variables)));
    }

    @Test
    void constructorRejectsNullValue() {
        Map<String, String> variables = new HashMap<>();
        variables.put("FOO", null);

        assertThrows(
                IllegalArgumentException.class,
                () -> new ShellEnvironment(Map.of("git", variables)));
    }

    @Test
    void constructorRejectsNullCliVariables() {
        Map<String, Map<String, String>> variables = new HashMap<>();
        variables.put("git", null);

        assertThrows(IllegalArgumentException.class, () -> new ShellEnvironment(variables));
    }
}
