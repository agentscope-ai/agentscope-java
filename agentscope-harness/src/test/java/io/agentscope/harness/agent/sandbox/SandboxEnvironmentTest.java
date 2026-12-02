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
package io.agentscope.harness.agent.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** POSIX shell fallback used by sandbox backends without a native per-command environment. */
class SandboxEnvironmentTest {

    @Test
    void wrapperAppliesValueToWholeCompoundCommandAndPreservesQuotes() throws Exception {
        // The wrapper is only used by POSIX sandbox backends; Windows local shell uses the native
        // process environment instead.
        assumeFalse(System.getProperty("os.name").toLowerCase().contains("win"));
        String command = "printf '%s\\n' \"$AS_TEST_TOKEN\" && printf '%s\\n' \"$AS_TEST_TOKEN\"";
        String wrapped =
                SandboxEnvironment.commandWithEnvironment(
                        command, Map.of("AS_TEST_TOKEN", "a'b c $d `e`"));

        Process process = new ProcessBuilder("sh", "-c", wrapped).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertEquals(0, process.waitFor(), output);
        assertEquals("a'b c $d `e`\na'b c $d `e`\n", output);
    }

    @Test
    void rejectsInvalidVariableNames() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        SandboxEnvironment.commandWithEnvironment(
                                "echo hi", Map.of("BAD-NAME", "value")));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        SandboxEnvironment.commandWithEnvironment(
                                "echo hi", Map.of("1BAD", "value")));
    }

    @Test
    void rejectsNullValues() {
        Map<String, String> environment = new HashMap<>();
        environment.put("AS_TEST_TOKEN", null);

        IllegalArgumentException error =
                assertThrows(
                        IllegalArgumentException.class,
                        () -> SandboxEnvironment.commandWithEnvironment("echo hi", environment));
        assertTrue(error.getMessage().contains("AS_TEST_TOKEN"));
    }
}
