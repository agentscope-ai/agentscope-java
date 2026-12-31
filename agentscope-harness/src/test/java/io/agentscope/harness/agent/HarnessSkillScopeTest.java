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
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.model.Model;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.middleware.HarnessSkillMiddleware;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HarnessSkillScopeTest {
    @TempDir Path workspace;

    private HarnessAgent.Builder builder() {
        AgentSkillRepository repo = mock(AgentSkillRepository.class);
        when(repo.getSource()).thenReturn("market");
        when(repo.getAllSkills())
                .thenReturn(
                        List.of(
                                new AgentSkill(
                                        "report",
                                        "Report",
                                        "Run",
                                        Map.of("SKILL.md", "Run"),
                                        "market")));
        return HarnessAgent.builder()
                .model(mock(Model.class))
                .workspace(workspace)
                .filesystem(new LocalFilesystemSpec().isolationScope(IsolationScope.SESSION))
                .disableDefaultWorkspaceSkills()
                .skillRepository(repo);
    }

    @Test
    void unsetAndResetScopeFollowTheFilesystem() {
        var builder = builder();
        try (var agent = builder.build()) {
            assertStaged(agent, "first", "first");
        }
        try (var agent = builder.skillScope(IsolationScope.AGENT).skillScope(null).build()) {
            assertStaged(agent, "second", "second");
        }
    }

    @Test
    void sessionsCanShareTheCacheWithoutSharingTheFilesystem() {
        try (var agent = builder().skillScope(IsolationScope.AGENT).build()) {
            for (String session : List.of("first", "second")) {
                var context = assertStaged(agent, session, "_shared");
                assertEquals(
                        List.of(session),
                        agent.getWorkspaceManager().getNamespaceFactory().getNamespace(context));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bothSubagentFactoriesCaptureTheOverride(boolean declared) {
        var parent = builder().skillScope(IsolationScope.AGENT);
        var declaration =
                SubagentDeclaration.builder()
                        .name("worker")
                        .description("worker")
                        .inlineAgentsBody("work")
                        .build();
        var factory =
                declared
                        ? HarnessAgentBuilderSupport.buildDeclaredFactory(
                                parent, declaration, workspace, null)
                        : HarnessAgentBuilderSupport.buildGeneralPurposeFactory(
                                parent, workspace, null);
        parent.skillScope(IsolationScope.USER);
        try (var child = (HarnessAgent) factory.create(RuntimeContext.empty())) {
            assertStaged(child, "first", "_shared");
        }
    }

    private RuntimeContext assertStaged(HarnessAgent agent, String session, String scope) {
        var context = RuntimeContext.builder().userId("alice").sessionId(session).build();
        var middleware =
                agent.getDelegate().getMiddlewares().stream()
                        .filter(HarnessSkillMiddleware.class::isInstance)
                        .map(HarnessSkillMiddleware.class::cast)
                        .findFirst()
                        .orElseThrow();
        String root = ".skills-cache/" + scope + "/market/report";
        assertEquals(List.of(root), middleware.prestageForProjection(context));
        var cache = agent.getWorkspaceManager().getWorkspace().resolve(root);
        assertTrue(Files.isRegularFile(cache.resolve("SKILL.md")));
        return context;
    }
}
