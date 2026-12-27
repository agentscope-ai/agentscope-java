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
package io.ma.managed.server.toolworker.durable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.Executor;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.ma.managed.server.durable.ManagedMcpClients;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedRuntimeClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedHandsCompatibilityTest {
    @TempDir Path directory;

    // Captured from ManagedDefinitions.freeze and ToolBinding.call at the named revisions.
    // Leave profile as JSON until ManagedRuntimeClient.profile runs in the Worker under test.
    private record Wire(JsonNode profile, ExecutionRequest request) {
        static Wire load(String name) throws IOException {
            try (var in =
                    Objects.requireNonNull(
                            Wire.class.getResourceAsStream("/managed-hands/" + name + ".json"))) {
                return DurableJson.convert(
                        DurableJson.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8)),
                        Wire.class);
            }
        }
    }

    @Test
    void resolvesOnlyHandsBindingsFromTheSessionsFrozenProfile() throws IOException {
        var legacy = Wire.load("a8578d525-legacy");
        var workspace = Wire.load("f20e55d3a-workspace");
        var platform = mock(ManagedRuntimeClient.class);
        when(platform.profile(any())).thenCallRealMethod();
        for (var wire : List.of(legacy, workspace)) {
            when(platform.call("profile", Map.of("session", wire.request().session())))
                    .thenReturn(wire.profile());
        }
        var provider = mock(Executor.class);
        var resolved = new ArrayList<String>();
        try (var records = JdbcRecordStore.sqlite(directory.resolve("hands.db"));
                var hands =
                        new ManagedHandsExecutors(
                                records,
                                platform,
                                (profile, binding) -> {
                                    assertEquals("read_file", binding.name());
                                    assertEquals(
                                            "fs.download",
                                            binding.target().required("operation").asText());
                                    assertEquals(
                                            ManagedProfile.Permission.ASK,
                                            profile.tool(binding.name()).permission());
                                    resolved.add(profile.session().key().sessionId());
                                    return provider;
                                },
                                mock(ManagedMcpClients.class),
                                null,
                                1,
                                1,
                                1,
                                error -> fail(error))) {
            // Replay this class and resources on a8578d525 with -Dtest.preWorkspaceHands=true.
            // Only the expected outcome changes; the reader and resolver are from that checkout.
            if (Boolean.getBoolean("test.preWorkspaceHands")) {
                var failure =
                        assertThrows(
                                DurableException.class, () -> hands.resolve(workspace.request()));
                assertEquals(DurableException.Code.INVALID, failure.code());
                var badKind = assertInstanceOf(InvalidFormatException.class, failure.getCause());
                assertEquals(ManagedProfile.Kind.class, badKind.getTargetType());
                assertEquals("WORKSPACE", badKind.getValue());
                assertTrue(resolved.isEmpty());
            } else {
                assertSame(provider, hands.resolve(workspace.request()));
                assertWorkspaceNotOnHands(hands, workspace.request());
                assertEquals(List.of("workspace"), resolved);
            }

            // A failed profile read must not poison another Session on the same Worker.
            hands.resolve(legacy.request()).startExecution(legacy.request());
            verify(provider).startExecution(legacy.request());
            assertWorkspaceNotOnHands(hands, legacy.request());
            assertEquals("legacy", resolved.get(resolved.size() - 1));
        }
    }

    private static void assertWorkspaceNotOnHands(
            ManagedHandsExecutors hands, ExecutionRequest read) {
        var call = new ToolCall("native", "hands", "workspace_read_file", read.call().arguments());
        assertThrows(
                SecurityException.class,
                () ->
                        hands.resolve(
                                new ExecutionRequest(
                                        "native", read.thread(), read.turnId(), call)));
    }
}
