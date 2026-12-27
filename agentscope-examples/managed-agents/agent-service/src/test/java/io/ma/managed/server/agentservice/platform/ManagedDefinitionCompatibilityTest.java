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
package io.ma.managed.server.agentservice.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.Executor;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.ma.managed.server.agentservice.execution.agentscope.AgentScopeHarness;
import io.ma.managed.server.agentservice.execution.agentscope.ManagedAdmissions;
import io.ma.managed.server.durable.ManagedMcpClients;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import io.ma.managed.server.web.managed.service.VaultCrypto;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import reactor.core.publisher.Flux;

class ManagedDefinitionCompatibilityTest {
    @TempDir Path directory;

    @Test
    void defaultAllowStillFreezesTheSameProfileAndHandsBindingAsBeforeWorkspace() {
        var input =
                DurableJson.parse(
                        """
                        {"session":{"ownerId":"owner"},"environment":{"type":"local"},"agentSnapshot":{
                         "name":"agent","model":"model","tools":[{"type":"agent_toolset",
                         "defaultConfig":{"enabled":true,"permissionPolicy":{"type":"always_allow"}},
                         "configs":[{"name":"execute","enabled":false},{"name":"write_file","enabled":false},
                                    {"name":"read_file","permissionPolicy":{"type":"always_ask"}}]}]}}
                        """);
        var models =
                DurableJson.parse(
                        """
                        {"model":{"provider":"openai","api":"openai-completions","id":"model","credentialEnv":"MANAGED_MODEL_KEY"}}
                        """);
        var profile =
                new ManagedDefinitions(models, mock(ManagedMcpClients.class))
                        .freeze("tenant", "namespace", "legacy", input);
        assertEquals(Set.of("read_file"), profile.tools().keySet());
        // Values captured from a8578d525, also used by the legacy Hands wire fixture.
        assertEquals(
                "fe51d1762d7e470d513de85eb505bfdb946675cf1b3ef3c312bf1241037bc15e",
                profile.binding().definitionVersion());
        assertEquals(
                "d748dfb0f44b1f2ccf1320d1eb606771d8e32e06920153e557a38fb07ec00855",
                DurableJson.hash(profile));
        assertEquals(
                "292c3da04c5db83729591a0b4e8051680962da7409f3d8907dc475b5eee4698e",
                profile.binding("read_file", "hands").digest());
    }

    @Test
    void upgradedHarnessRunsTheStoredProfileWithoutGrantingAPreviouslyIgnoredTool()
            throws IOException {
        // The old writer preserved the opt-in in resolved, but did not admit that tool.
        // Restore its actual platform:profile and platform:tools, without refreezing them.
        var key = ManagedProfile.key("tenant", "namespace", "workspace");
        var thread = ManagedProfileStore.primaryThread(key);
        try (var in =
                        Objects.requireNonNull(
                                getClass()
                                        .getResourceAsStream(
                                                "/managed-profile/a8578d525-ignored-workspace.json"));
                var records = JdbcRecordStore.sqlite(directory.resolve("upgrade.db"))) {
            var fixture = DurableJson.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            var policy =
                    ((ObjectNode) ManagedDurablePlatformTest.policy())
                            .put("namespace", "namespace");
            records.transaction(
                    key.storageKey(),
                    tx -> {
                        tx.put(ManagedProfileStore.PROFILE, fixture.required("profile"));
                        var execution = tx.scope(thread.storageKey());
                        execution.put(ManagedProfileStore.POLICY, policy);
                        execution.put(ManagedProfileStore.TOOLS, fixture.required("tools"));
                        return null;
                    });
            var profiles =
                    new ManagedProfileStore(
                            records,
                            new VaultCrypto(
                                    new MockEnvironment(), "local-only-compatibility-test-key"));
            var profile = profiles.get(key);
            var ignored = profile.resolved().at("/agentSnapshot/tools/0/configs/3");
            assertEquals("workspace_read_file", ignored.required("name").textValue());
            assertTrue(ignored.required("enabled").booleanValue());
            assertEquals(Set.of("read_file"), profile.tools().keySet());
            assertEquals(profile, profiles.admit(profile, policy));
            assertEquals(
                    fixture.required("tools").at("/read_file/binding").textValue(),
                    profile.binding("read_file", "hands").digest());

            var model = mock(Model.class);
            when(model.getModelName()).thenReturn("model");
            var advertised = ConcurrentHashMap.<String>newKeySet();
            when(model.stream(anyList(), anyList(), any()))
                    .thenAnswer(
                            invocation -> {
                                List<ToolSchema> tools = invocation.getArgument(1);
                                tools.forEach(tool -> advertised.add(tool.getName()));
                                return Flux.just(
                                        ChatResponse.builder()
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("done")
                                                                        .build()))
                                                .build());
                            });
            var backend =
                    new TransactionalSessionBackend(
                            records, new RecordObjectStore(records), ManagedAdmissions.policy());
            try (var runtime =
                    AgentScopeHarness.runtime(
                            backend,
                            profiles,
                            ignoredModel -> model,
                            mock(Executor.class),
                            mock(Executor.class),
                            1,
                            LiveEvents.none())) {
                runtime.createSession(key, profile.binding().harness());
                var run =
                        new ManagedAdmissions(records, runtime, profiles)
                                .submit(
                                        key,
                                        "request",
                                        DurableJson.value("Hello"),
                                        ManagedDurablePlatformTest.ACTOR,
                                        5);
                runtime.tick(thread);
                assertEquals(
                        TurnStatus.SUCCEEDED,
                        backend.turn(thread, run.runId()).status(),
                        () -> String.valueOf(runtime.lastFailure(thread)));
                assertTrue(advertised.contains("read_file"));
                assertFalse(advertised.contains("workspace_read_file"));
                assertFalse(advertised.contains("workspace_write_file"));
            }
        }
    }
}
