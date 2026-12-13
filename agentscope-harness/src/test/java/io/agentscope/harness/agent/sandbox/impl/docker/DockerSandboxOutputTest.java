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
package io.agentscope.harness.agent.sandbox.impl.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class DockerSandboxOutputTest {

    @Test
    void cappedOutputDrainsTheRemainingBufferedStream() throws Exception {
        byte[] output = "x".repeat(128 * 1024).getBytes(StandardCharsets.UTF_8);
        try (InputStream stream = new BufferedInputStream(new ByteArrayInputStream(output), 8192)) {
            Method read =
                    DockerSandbox.class.getDeclaredMethod(
                            "readStream", InputStream.class, int.class);
            read.setAccessible(true);

            assertEquals("x".repeat(16), read.invoke(null, stream, 16));
            assertEquals(-1, stream.read(), "remaining output must not block a command writer");
        }
    }
}
