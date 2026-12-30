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
package io.agentscope.core.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.CapabilitySurface;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.test.MockModel;
import io.agentscope.core.message.Msg;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.skill.repository.AgentSkillRepositoryInfo;
import io.agentscope.core.tool.SchemaOnlyTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.ToolMergeMode;
import io.agentscope.core.tool.ToolRequestConfig;
import io.agentscope.core.tool.Toolkit;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class DynamicSkillMiddlewareTest {

    /**
     * Minimal fake agent standing in for the framework caller — direct middleware invocation
     * must pass a non-null agent per the {@code onSystemPrompt} contract.
     */
    private final Agent agent = org.mockito.Mockito.mock(Agent.class);

    @TempDir Path workDir;

    /** Minimal context-scoped repository stub: name discovery, null-version pulls, and the
     * per-call bulk read all serve the same unstamped in-memory list — a repository without
     * version capability; these tests exercise the SkillBox invariants against it. */
    private static final class StubRepo
            implements io.agentscope.core.skill.repository.RuntimeContextSkillRepository {
        List<AgentSkill> skills;

        StubRepo(List<AgentSkill> skills) {
            this.skills = skills;
        }

        /** Latest pull: a null version answers the unstamped skill; any version answers null. */
        @Override
        public AgentSkill getSkill(String name, String version) {
            if (name == null || version != null) {
                return null;
            }
            for (AgentSkill skill : skills) {
                if (skill != null && name.equals(skill.getName())) {
                    return skill;
                }
            }
            return null;
        }

        @Override
        public AgentSkill getSkill(String name) {
            return null;
        }

        @Override
        public List<String> getAllSkillNames() {
            List<String> names = new java.util.ArrayList<>(skills.size());
            for (AgentSkill skill : skills) {
                if (skill != null && skill.getName() != null) {
                    names.add(skill.getName());
                }
            }
            return names;
        }

        @Override
        public List<AgentSkill> getAllSkills() {
            return skills;
        }

        /** Per-call contextual read the middleware uses for repositories without version
         * stamps. */
        @Override
        public List<AgentSkill> getAllSkills(RuntimeContext context) {
            return skills;
        }

        @Override
        public boolean save(List<AgentSkill> skills, boolean force) {
            return false;
        }

        @Override
        public boolean delete(String skillName) {
            return false;
        }

        @Override
        public boolean skillExists(String skillName) {
            return false;
        }

        @Override
        public AgentSkillRepositoryInfo getRepositoryInfo() {
            return null;
        }

        @Override
        public String getSource() {
            return "stub";
        }

        @Override
        public void setWriteable(boolean writeable) {}

        @Override
        public boolean isWriteable() {
            return false;
        }
    }

    private DynamicSkillMiddleware middleware(List<AgentSkill> skills) {
        return new DynamicSkillMiddleware(List.of(new StubRepo(skills)));
    }

    /**
     * Direct onSystemPrompt calls bypass the agent call() entry, so no surface would ride the
     * rc — the grant layer treats that as unrestricted (trusted assembler code; see {@link
     * #directUseWithoutSurfaceKeepsVisibleSkills}). Seeding ALLOW_ALL keeps those tests on the
     * surface-present path and states the trusted intent explicitly.
     */
    private static RuntimeContext grantRc() {
        RuntimeContext rc = RuntimeContext.empty();
        rc.put(CapabilitySurface.class, CapabilitySurface.ALLOW_ALL);
        return rc;
    }

    @Test
    void emptyRepositoryProducesNoBox() {
        DynamicSkillMiddleware mw = middleware(List.of());
        RuntimeContext rc = grantRc();

        String prompt = mw.onSystemPrompt(agent, rc, "base").block();

        assertEquals("base", prompt);
        assertNull(rc.get(SkillBox.class), "no box should be exposed for an empty repository");
    }

    @Test
    void repositorySkillIsExposedViaRuntimeContext() {
        AgentSkill skill = new AgentSkill("my-skill", "My Skill", "# Content", null);
        DynamicSkillMiddleware mw = middleware(List.of(skill));
        RuntimeContext rc = grantRc();

        String prompt = mw.onSystemPrompt(agent, rc, "base").block();

        assertNotNull(
                rc.get(SkillBox.class), "the per-call SkillBox must be exposed via RuntimeContext");
        assertTrue(prompt.contains("my-skill"), "the skill prompt must contain the skill name");
    }

    @Test
    void directUseWithoutSurfaceKeepsVisibleSkills() {
        // Pre-grant compatibility: onSystemPrompt invoked outside an agent call() funnel
        // carries no surface on the rc. Direct middleware use is trusted assembler code
        // (the same stance as the core execution gates), so the skills must stay visible.
        AgentSkill skill = new AgentSkill("my-skill", "My Skill", "# Content", null);
        DynamicSkillMiddleware mw = middleware(List.of(skill));
        RuntimeContext rc = RuntimeContext.empty();

        String prompt = mw.onSystemPrompt(agent, rc, "base").block();

        assertTrue(
                prompt.contains("my-skill"),
                "direct use without a surface must keep visible skills (pre-grant usage)");
        assertNotNull(rc.get(SkillBox.class), "the per-call SkillBox must still be exposed");
    }

    @Test
    void restrictedSurfaceStillFiltersOnDirectUse() {
        // The unrestricted default for a missing surface must not weaken filtering when a
        // surface IS present: an alpha-only grant keeps alpha and cuts beta.
        AgentSkill alpha = new AgentSkill("alpha", "Alpha", "# Alpha", null);
        AgentSkill beta = new AgentSkill("beta", "Beta", "# Beta", null);
        DynamicSkillMiddleware mw = middleware(List.of(alpha, beta));
        RuntimeContext rc = RuntimeContext.empty();
        rc.put(
                CapabilitySurface.class,
                new CapabilitySurface(java.util.Set.of("alpha"), null, null));

        String prompt = mw.onSystemPrompt(agent, rc, "base").block();

        assertTrue(prompt.contains("alpha"), "the granted skill must stay visible");
        assertFalse(prompt.contains("beta"), "the ungranted skill must be cut");
    }

    @Test
    void reusedRuntimeContextClearsStaleBox() {
        AgentSkill skill = new AgentSkill("my-skill", "My Skill", "# Content", null);
        StubRepo repo = new StubRepo(List.of(skill));
        DynamicSkillMiddleware mw = new DynamicSkillMiddleware(List.of(repo));
        RuntimeContext rc = grantRc();

        mw.onSystemPrompt(agent, rc, "base").block();
        assertNotNull(rc.get(SkillBox.class));

        // Repository becomes empty → a reused RuntimeContext must no longer serve the stale box.
        repo.skills = List.of();
        mw.onSystemPrompt(agent, rc, "base").block();
        assertNull(
                rc.get(SkillBox.class), "a reused RuntimeContext must have its stale box cleared");
    }

    @Test
    void toolOnlyReadsMemoryAndOriginWithoutCreatingDirectories() throws Exception {
        Path origin = Files.createDirectory(workDir.resolve("origin"));
        Files.writeString(origin.resolve("guide.txt"), "from disk");
        AgentSkill memory =
                spy(
                        new AgentSkill(
                                "memory",
                                "Memory",
                                "instructions",
                                Map.of("guide.txt", "from memory")));
        AgentSkill disk =
                new AgentSkill(
                        Map.of("name", "disk", "description", "Disk"),
                        "instructions",
                        Map.of(),
                        "local",
                        origin);
        var middleware =
                DynamicSkillMiddleware.toolOnly(
                        List.of(new StubRepo(List.of(memory)), new StubRepo(List.of(disk))));
        RuntimeContext rc = grantRc();
        String prompt = middleware.onSystemPrompt(agent, rc, "").block();
        assertTrue(prompt.contains(memory.getSkillId()));
        assertTrue(prompt.contains(disk.getSkillId()));
        verify(memory, never()).getResourcePaths();
        verify(memory, never()).getResource(anyString());
        SkillBox box = rc.get(SkillBox.class);
        assertNull(box.getCodeExecutionWorkDir());
        assertNull(box.getUploadDir());
        for (AgentSkill skill : List.of(memory, disk)) {
            String result =
                    box.loadSkillResource(
                            ToolCallParam.builder()
                                    .input(
                                            Map.of(
                                                    "skillId",
                                                    skill.getSkillId(),
                                                    "path",
                                                    "guide.txt"))
                                    .runtimeContext(rc)
                                    .build());
            assertTrue(result.contains("from " + skill.getName()), result);
        }
        try (var entries = Files.list(workDir)) {
            assertEquals(List.of(origin), entries.toList());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectsMultipleActiveDynamicSkillMiddlewaresWithToolOnly(boolean automatic) {
        AgentSkillRepository first = mock(AgentSkillRepository.class);
        AgentSkillRepository second = mock(AgentSkillRepository.class);
        Model model = mock(Model.class);
        var builder =
                ReActAgent.builder()
                        .name("conflicting-skills")
                        .model(model)
                        .middleware(DynamicSkillMiddleware.toolOnly(List.of(first)));
        if (automatic) {
            builder.skillRepository(second);
        } else {
            builder.middleware(DynamicSkillMiddleware.toolOnly(List.of(second)));
        }

        var failure = assertThrows(IllegalStateException.class, builder::build);
        assertTrue(failure.getMessage().contains("one ordered repository list"));
        verifyNoInteractions(first, second, model);
    }

    @ParameterizedTest
    @CsvSource({
        "EXTERNAL_ONLY,",
        "EXTERNAL_ONLY,other",
        "EXTERNAL_ONLY,load_skill_through_path",
        "MERGE_EXTERNAL_PRIORITY,load_skill_through_path",
        ",load_skill_through_path"
    })
    void toolOnlyRejectsHiddenOrShadowedLoaderPerCall(ToolMergeMode mode, String external) {
        AgentSkill skill = new AgentSkill("report", "Report", "instructions", null);
        StubRepo repo = spy(new StubRepo(List.of(skill)));
        MockModel model = new MockModel("ok");
        try (var agent =
                ReActAgent.builder()
                        .name("tool-only")
                        .model(model)
                        .middleware(DynamicSkillMiddleware.toolOnly(List.of(repo)))
                        .build()) {
            var restricted = toolRequest(mode, external);
            var failure =
                    assertThrows(
                            IllegalStateException.class,
                            () -> agent.call(List.<Msg>of(), restricted).block());
            assertTrue(failure.getMessage().contains(SkillToolFactory.LOAD_TOOL_NAME));
            // Tool-only validation fails the call before any repository read; under the
            // version contract the middleware reads context-scoped repositories through
            // the catalog and per-call contextual reads, so "no interaction at all"
            // is the invariant, not the absence of one bulk-read method.
            verifyNoInteractions(repo);
            assertEquals(0, model.getCallCount());

            agent.call(List.<Msg>of(), toolRequest(ToolMergeMode.MERGE_EXTERNAL_PRIORITY, "other"))
                    .block();
            assertTrue(
                    model.getLastMessages().get(0).getTextContent().contains(skill.getSkillId()));
            assertEquals(
                    List.of(SkillToolFactory.LOAD_TOOL_NAME, "other"),
                    model.getLastTools().stream().map(ToolSchema::getName).toList());
            var loader = agent.getToolkit().getTool(SkillToolFactory.LOAD_TOOL_NAME);
            assertNotNull(loader);

            assertThrows(
                    IllegalStateException.class,
                    () -> agent.streamEvents(List.of(), toolRequest(mode, external)).blockLast());
            verify(repo, times(1)).getAllSkillNames(any());
            assertEquals(1, model.getCallCount());

            agent.call(List.<Msg>of()).block();
            assertEquals(2, model.getCallCount());
            // Per-call freshness on the live tier: the establishment catalog default made
            // one contextual read, the second call adds its own per-call bulk read.
            verify(repo, times(2)).getAllSkills(any());
            assertTrue(
                    model.getLastMessages().get(0).getTextContent().contains(skill.getSkillId()));
            assertEquals(
                    List.of(SkillToolFactory.LOAD_TOOL_NAME),
                    model.getLastTools().stream().map(ToolSchema::getName).toList());
            assertSame(loader, agent.getToolkit().getTool(SkillToolFactory.LOAD_TOOL_NAME));
        }
    }

    @Test
    void toolOnlyUsesTheSameRequestSnapshotAsModelAndExecutor() {
        var repo = mock(AgentSkillRepository.class);
        var model = new MockModel("ok");
        var reset =
                new MiddlewareBase() {
                    @Override
                    public Mono<String> onSystemPrompt(
                            Agent agent, RuntimeContext ctx, String prompt) {
                        ctx.setToolRequestConfig(null);
                        return Mono.just(prompt);
                    }
                };
        try (var agent =
                ReActAgent.builder()
                        .name("tool-snapshot")
                        .model(model)
                        .middleware(reset)
                        .middleware(DynamicSkillMiddleware.toolOnly(List.of(repo)))
                        .build()) {
            var restricted = toolRequest(ToolMergeMode.EXTERNAL_ONLY, null);
            assertThrows(
                    IllegalStateException.class,
                    () -> agent.call(List.<Msg>of(), restricted).block());
            verifyNoInteractions(repo);
            assertEquals(0, model.getCallCount());
        }
    }

    private static RuntimeContext toolRequest(ToolMergeMode mode, String name) {
        Map<String, SchemaOnlyTool> tools =
                name == null
                        ? Map.of()
                        : Map.of(
                                name,
                                new SchemaOnlyTool(name, "External", Map.of("type", "object")));
        return RuntimeContext.builder()
                .toolRequestConfig(new ToolRequestConfig(tools, mode))
                .build();
    }

    @Test
    void alternatingContentKeepsMaterializedResourcesIsolated() throws Exception {
        AgentSkill a =
                new AgentSkill(
                        "shared", "Shared", "instructions", java.util.Map.of("data.txt", "A"));
        AgentSkill b =
                new AgentSkill(
                        "shared", "Shared", "instructions", java.util.Map.of("data.txt", "B"));
        StubRepo repo = new StubRepo(List.of(a));
        DynamicSkillMiddleware mw = new DynamicSkillMiddleware(List.of(repo), true);
        RuntimeContext rcA = grantRc();
        RuntimeContext rcB = grantRc();
        mw.onSystemPrompt(agent, rcA, "").block();
        SkillBox boxA = rcA.get(SkillBox.class);
        String id = boxA.getAllSkillIds().iterator().next();
        Path fileA = boxA.getUploadDir().resolve(id).resolve("data.txt");
        repo.skills = List.of(b);
        mw.onSystemPrompt(agent, rcB, "").block();
        SkillBox boxB = rcB.get(SkillBox.class);
        org.junit.jupiter.api.Assertions.assertNotEquals(boxA.getUploadDir(), boxB.getUploadDir());
        assertEquals(
                "B",
                java.nio.file.Files.readString(
                        boxB.getUploadDir().resolve(id).resolve("data.txt")));
        repo.skills = List.of(a);
        mw.onSystemPrompt(agent, rcA, "").block();
        SkillBox boxA2 = rcA.get(SkillBox.class);
        assertNotSame(
                boxA, boxA2, "content A again is a fresh per-call build, not a cached instance");
        assertEquals(
                "A",
                java.nio.file.Files.readString(fileA),
                "the earlier box's materialized files stay intact");
        assertEquals(
                "A",
                java.nio.file.Files.readString(
                        boxA2.getUploadDir().resolve(id).resolve("data.txt")),
                "the fresh build re-materializes content A");
    }

    @Test
    void concurrentBuildsEachGetAFullyMaterializedBox() throws Exception {
        AgentSkill skill =
                new AgentSkill(
                        "shared",
                        "Shared",
                        "instructions",
                        java.util.Map.of("data.txt", "complete resource"));
        var barrier = new java.util.concurrent.CyclicBarrier(8);
        DynamicSkillMiddleware mw =
                new DynamicSkillMiddleware(List.of(new StubRepo(List.of(skill)))) {
                    @Override
                    protected List<AgentSkill> filterVisible(
                            List<AgentSkill> raw, RuntimeContext ctx) {
                        try {
                            barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new AssertionError(e);
                        }
                        return raw;
                    }
                };
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            var futures = new java.util.ArrayList<java.util.concurrent.Future<SkillBox>>();
            for (int i = 0; i < 8; i++) {
                futures.add(
                        pool.submit(
                                () -> {
                                    RuntimeContext rc = grantRc();
                                    mw.onSystemPrompt(agent, rc, "").block();
                                    SkillBox box = rc.get(SkillBox.class);
                                    assertEquals(
                                            "complete resource",
                                            java.nio.file.Files.readString(
                                                    box.getUploadDir()
                                                            .resolve(skill.getSkillId())
                                                            .resolve("data.txt")));
                                    return box;
                                }));
            }
            // Every concurrent build must complete fully and independently — no call observes
            // another call's box, its directory, or any partial state.
            var distinct = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (var future : futures) {
                distinct.add(future.get(15, java.util.concurrent.TimeUnit.SECONDS));
            }
            assertEquals(8, distinct.size(), "per-call builds must not share box instances");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void rebuildNeverRewritesAnActiveBoxsFiles() throws Exception {
        AgentSkill skill =
                new AgentSkill(
                        "shared",
                        "Shared",
                        "instructions",
                        java.util.Map.of("data.txt", "original"));
        StubRepo repo = new StubRepo(List.of(skill));
        DynamicSkillMiddleware mw = new DynamicSkillMiddleware(List.of(repo));
        RuntimeContext rc = grantRc();
        mw.onSystemPrompt(agent, rc, "").block();
        SkillBox active = rc.get(SkillBox.class);
        Path activeFile = active.getUploadDir().resolve(skill.getSkillId()).resolve("data.txt");
        for (int i = 0; i < 3; i++) {
            repo.skills = List.of(new AgentSkill("other" + i, "Other", "content", null));
            mw.onSystemPrompt(agent, grantRc(), "").block();
        }
        // An executing skill may have modified its workspace; rebuilding must leave it alone.
        java.nio.file.Files.writeString(activeFile, "in use");
        repo.skills = List.of(skill);
        mw.onSystemPrompt(agent, rc, "").block();
        org.junit.jupiter.api.Assertions.assertNotEquals(
                active.getUploadDir(), rc.get(SkillBox.class).getUploadDir());
        assertEquals("in use", java.nio.file.Files.readString(activeFile));
        assertEquals(
                "original",
                java.nio.file.Files.readString(
                        rc.get(SkillBox.class)
                                .getUploadDir()
                                .resolve(skill.getSkillId())
                                .resolve("data.txt")));
    }

    @Test
    void contextualRepositoryReceivesExactRequest() {
        var repo =
                org.mockito.Mockito.mock(
                        io.agentscope.core.skill.repository.RuntimeContextSkillRepository.class);
        RuntimeContext a = RuntimeContext.builder().userId("A").sessionId("s").build();
        RuntimeContext b = RuntimeContext.builder().userId("B").sessionId("s").build();
        org.mockito.Mockito.when(repo.getAllSkillNames(a)).thenReturn(List.of("skill-a"));
        org.mockito.Mockito.when(repo.getAllSkillNames(b)).thenReturn(List.of("skill-b"));
        org.mockito.Mockito.when(repo.getSkill("skill-a", null, a))
                .thenReturn(new AgentSkill("skill-a", "A", "A", null));
        org.mockito.Mockito.when(repo.getSkill("skill-b", null, b))
                .thenReturn(new AgentSkill("skill-b", "B", "B", null));
        DynamicSkillMiddleware mw = new DynamicSkillMiddleware(List.of(repo));
        assertTrue(mw.onSystemPrompt(agent, a, "").block().contains("skill-a"));
        assertTrue(mw.onSystemPrompt(agent, b, "").block().contains("skill-b"));
        // Discovery and the null-version pull both route with the exact request context; the
        // context-less bulk read is never the establishment path.
        org.mockito.Mockito.verify(repo, org.mockito.Mockito.never()).getAllSkills();
    }

    @Test
    void constructorHasNoRegistrationSideEffects() {
        Toolkit toolkit = new Toolkit();

        new DynamicSkillMiddleware(List.of(new StubRepo(List.of())));

        assertNull(
                toolkit.getTool(SkillToolFactory.LOAD_TOOL_NAME),
                "construction must not register any tool");
        assertTrue(
                toolkit.getToolNames().isEmpty(), "construction must leave the toolkit untouched");
    }

    @Test
    void firstPromptPassRegistersSkillToolsExactlyOnce() {
        DynamicSkillMiddleware mw = new DynamicSkillMiddleware(List.of(new StubRepo(List.of())));
        var builder =
                ReActAgent.builder()
                        .name("skill-lazy")
                        .model(org.mockito.Mockito.mock(io.agentscope.core.model.Model.class))
                        .middleware(mw);
        try (var first = builder.build();
                var second = builder.build()) {
            assertNull(
                    first.getToolkit().getTool(SkillToolFactory.LOAD_TOOL_NAME),
                    "build alone must not register the load tool");
            assertNull(
                    second.getToolkit().getTool(SkillToolFactory.LOAD_TOOL_NAME),
                    "an agent without a prompt pass must stay unregistered");

            mw.onSystemPrompt(first, grantRc(), "base").block();

            assertNotNull(
                    first.getToolkit().getTool(SkillToolFactory.LOAD_TOOL_NAME),
                    "the first prompt pass must make the load tool available");
            // Repeated passes must not duplicate the registration.
            mw.onSystemPrompt(first, grantRc(), "base").block();
            assertEquals(
                    1,
                    first.getToolkit().getToolSchemas().stream()
                            .filter(s -> SkillToolFactory.LOAD_TOOL_NAME.equals(s.getName()))
                            .count(),
                    "repeated passes must not register the load tool twice");
            // Each agent registers on its own toolkit at its own first pass.
            mw.onSystemPrompt(second, grantRc(), "base").block();
            assertNotNull(
                    second.getToolkit().getTool(SkillToolFactory.LOAD_TOOL_NAME),
                    "a rebuilt agent must gain the load tool at its own first pass");
        }
    }

    @Test
    void existingBuilderUsageKeepsToolsWorking() {
        var builder =
                ReActAgent.builder()
                        .name("skill-auto")
                        .model(org.mockito.Mockito.mock(io.agentscope.core.model.Model.class))
                        .skillRepository(new StubRepo(List.of()));
        try (var agent = builder.build()) {
            DynamicSkillMiddleware mw =
                    (DynamicSkillMiddleware)
                            agent.getMiddlewares().stream()
                                    .filter(DynamicSkillMiddleware.class::isInstance)
                                    .findFirst()
                                    .orElseThrow();
            assertNull(
                    agent.getToolkit().getTool(SkillToolFactory.LOAD_TOOL_NAME),
                    "build alone must not register the load tool");

            mw.onSystemPrompt(agent, grantRc(), "").block();

            assertNotNull(
                    agent.getToolkit().getTool(SkillToolFactory.LOAD_TOOL_NAME),
                    "auto-installed dynamic skills must gain the load tool at the first"
                            + " prompt pass");
        }
    }

    @Test
    void directUseRegistersSkillToolsLazilyOnInvokingAgentsToolkit() {
        Toolkit toolkit = new Toolkit();
        Agent wired = org.mockito.Mockito.mock(Agent.class);
        org.mockito.Mockito.when(wired.getToolkit()).thenReturn(toolkit);
        DynamicSkillMiddleware mw = new DynamicSkillMiddleware(List.of(new StubRepo(List.of())));
        assertNull(
                toolkit.getTool(SkillToolFactory.LOAD_TOOL_NAME), "construction must not register");

        mw.onSystemPrompt(wired, grantRc(), "base").block();

        assertNotNull(
                toolkit.getTool(SkillToolFactory.LOAD_TOOL_NAME),
                "the first prompt pass must lazily register the load tool on the agent's"
                        + " toolkit");
    }

    @Test
    void registerSkillToolsIsANoopWhenLoadToolIsAlreadyPresent() {
        Toolkit toolkit = new Toolkit();
        DynamicSkillMiddleware.toolOnly(List.of()).registerSkillTools(toolkit);
        var preexisting = toolkit.getTool(SkillToolFactory.LOAD_TOOL_NAME);
        assertNotNull(preexisting);

        DynamicSkillMiddleware mw = new DynamicSkillMiddleware(List.of(new StubRepo(List.of())));
        mw.registerSkillTools(toolkit);

        assertSame(
                preexisting,
                toolkit.getTool(SkillToolFactory.LOAD_TOOL_NAME),
                "an already-present same-named tool must not be overwritten");
        assertEquals(
                1,
                toolkit.getToolSchemas().stream()
                        .filter(s -> SkillToolFactory.LOAD_TOOL_NAME.equals(s.getName()))
                        .count(),
                "the load tool must not be registered twice");
    }

    @Test
    void toolOnlyRejectsStaticLoaderWhileDefaultRegistrationPreservesIt() {
        Toolkit toolkit = new Toolkit();
        new SkillBox(toolkit).registerSkillLoadTool();
        var original = toolkit.getTool(SkillToolFactory.LOAD_TOOL_NAME);
        new DynamicSkillMiddleware(List.of()).registerSkillTools(toolkit);
        assertSame(original, toolkit.getTool(SkillToolFactory.LOAD_TOOL_NAME));
        var strict = DynamicSkillMiddleware.toolOnly(List.of());
        assertThrows(IllegalStateException.class, () -> strict.registerSkillTools(toolkit));
        assertSame(original, toolkit.getTool(SkillToolFactory.LOAD_TOOL_NAME));
    }

    @Test
    void getSkillFilterReturnsBuilderBaselineWithAllDefault() {
        var builder =
                ReActAgent.builder()
                        .name("skill-filter-baseline")
                        .model(org.mockito.Mockito.mock(io.agentscope.core.model.Model.class));
        try (var built = builder.build()) {
            assertNotNull(built.getSkillFilter(), "getSkillFilter must never return null");
            assertTrue(
                    built.getSkillFilter().isAllowed("any_skill"),
                    "an unset builder filter must default to SkillFilter.all()");
        }

        SkillFilter baseline = SkillFilter.only("alpha");
        try (var built = builder.copy().skillFilter(baseline).build()) {
            assertSame(
                    baseline,
                    built.getSkillFilter(),
                    "the builder-configured baseline must be returned as-is");
            assertTrue(built.getSkillFilter().isAllowed("alpha"));
            assertFalse(built.getSkillFilter().isAllowed("beta"));
        }
    }

    @Test
    void runtimeOverlayComposesOverAgentBaseline() {
        AgentSkill alpha = new AgentSkill("alpha", "Alpha", "alpha content", null);
        AgentSkill beta = new AgentSkill("beta", "Beta", "beta content", null);
        DynamicSkillMiddleware mw =
                new DynamicSkillMiddleware(List.of(new StubRepo(List.of(alpha, beta))));
        org.mockito.Mockito.when(agent.getSkillFilter())
                .thenReturn(SkillFilter.only("alpha", "beta"));

        String baseline = mw.onSystemPrompt(agent, grantRc(), "").block();
        assertTrue(baseline.contains("alpha"), "the agent baseline must show alpha");
        assertTrue(baseline.contains("beta"), "the agent baseline must show beta");

        RuntimeContext rc = grantRc();
        rc.put(SkillFilter.class, SkillFilter.disable("alpha"));
        String overlayed = mw.onSystemPrompt(agent, rc, "").block();
        assertFalse(overlayed.contains("alpha"), "the runtime overlay must disable alpha");
        assertTrue(
                overlayed.contains("beta"),
                "skills not named by the overlay must fall through to the baseline decision");
    }

    @Test
    void baselineResolvesFromEachInvokingAgent() {
        AgentSkill alpha = new AgentSkill("alpha", "Alpha", "alpha content", null);
        AgentSkill gamma = new AgentSkill("gamma", "Gamma", "gamma content", null);
        DynamicSkillMiddleware mw =
                new DynamicSkillMiddleware(List.of(new StubRepo(List.of(alpha, gamma))));
        Agent alphaOnly = org.mockito.Mockito.mock(Agent.class);
        org.mockito.Mockito.when(alphaOnly.getSkillFilter()).thenReturn(SkillFilter.only("alpha"));
        Agent gammaOnly = org.mockito.Mockito.mock(Agent.class);
        org.mockito.Mockito.when(gammaOnly.getSkillFilter()).thenReturn(SkillFilter.only("gamma"));

        String forAlpha = mw.onSystemPrompt(alphaOnly, grantRc(), "").block();
        String forGamma = mw.onSystemPrompt(gammaOnly, grantRc(), "").block();

        assertTrue(forAlpha.contains("alpha"), "agent A's baseline must apply to its pass");
        assertFalse(forAlpha.contains("gamma"), "agent A's baseline must exclude gamma");
        assertTrue(forGamma.contains("gamma"), "agent B's baseline must apply to its pass");
        assertFalse(forGamma.contains("alpha"), "agent B's baseline must exclude alpha");
    }

    @Test
    void baselineDefaultsToAllSkillsWhenAgentExposesNone() {
        AgentSkill alpha = new AgentSkill("alpha", "Alpha", "alpha content", null);
        AgentSkill gamma = new AgentSkill("gamma", "Gamma", "gamma content", null);
        DynamicSkillMiddleware mw =
                new DynamicSkillMiddleware(List.of(new StubRepo(List.of(alpha, gamma))));

        String prompt = mw.onSystemPrompt(agent, grantRc(), "").block();

        assertTrue(prompt.contains("alpha"), "no agent baseline must default to all-allowed");
        assertTrue(prompt.contains("gamma"), "no agent baseline must default to all-allowed");
    }

    @Test
    void boxMaterialisesUnderSystemTempWhenAgentProvidesNoWorkDir() throws Exception {
        AgentSkill skill =
                new AgentSkill(
                        "shared", "Shared", "instructions", java.util.Map.of("data.txt", "x"));
        Agent bare = org.mockito.Mockito.mock(Agent.class);
        DynamicSkillMiddleware mw =
                new DynamicSkillMiddleware(List.of(new StubRepo(List.of(skill))));

        RuntimeContext rc = grantRc();
        mw.onSystemPrompt(bare, rc, "").block();

        SkillBox box = rc.get(SkillBox.class);
        String id = box.getAllSkillIds().iterator().next();
        assertEquals(
                "x",
                java.nio.file.Files.readString(box.getUploadDir().resolve(id).resolve("data.txt")),
                "materialisation must work (under the OS temp dir) without an agent-provided"
                        + " work directory");
    }

    @Test
    void runsReloadOnBoundedElastic() {
        AtomicReference<String> reloadThreadName = new AtomicReference<>();
        // Contextual mock: the request-bound name catalog is the discovery source, and the
        // null-version pull is the reload whose thread the test pins down. A plain
        // repository would need an explicit selection — covered by the plain-repo
        // contract tests.
        io.agentscope.core.skill.repository.RuntimeContextSkillRepository repo =
                org.mockito.Mockito.mock(
                        io.agentscope.core.skill.repository.RuntimeContextSkillRepository.class);
        org.mockito.Mockito.when(repo.getAllSkillNames(anyCtx())).thenReturn(List.of("my-skill"));
        org.mockito.Mockito.when(
                        repo.getSkill(
                                org.mockito.ArgumentMatchers.eq("my-skill"),
                                org.mockito.ArgumentMatchers.isNull(),
                                anyCtx()))
                .thenAnswer(
                        invocation -> {
                            reloadThreadName.set(Thread.currentThread().getName());
                            return new AgentSkill("my-skill", "My Skill", "# C", null);
                        });
        DynamicSkillMiddleware mw = new DynamicSkillMiddleware(List.of(repo));

        StepVerifier.create(mw.onSystemPrompt(null, grantRc(), "base"))
                .assertNext(prompt -> assertTrue(prompt.contains("my-skill")))
                .verifyComplete();

        assertNotNull(reloadThreadName.get(), "the null-version pull must have been invoked");
        assertTrue(
                reloadThreadName.get().contains("boundedElastic"),
                "blocking reload must run on boundedElastic, but ran on " + reloadThreadName.get());
    }

    @Test
    void perCallBoxRebuildKeepsSessionReadsBounded() {
        AgentSkill skill = new AgentSkill("my-skill", "My Skill", "# Content", null);
        // Contextual mock of a repository without version stamps: names and null pulls at
        // establishment feed the first pass; later passes use the per-call bulk read.
        io.agentscope.core.skill.repository.RuntimeContextSkillRepository repo =
                org.mockito.Mockito.mock(
                        io.agentscope.core.skill.repository.RuntimeContextSkillRepository.class);
        org.mockito.Mockito.when(
                        repo.getAllSkillNames(
                                org.mockito.ArgumentMatchers.any(RuntimeContext.class)))
                .thenReturn(List.of("my-skill"));
        org.mockito.Mockito.when(
                        repo.getSkill(
                                org.mockito.ArgumentMatchers.eq("my-skill"),
                                org.mockito.ArgumentMatchers.isNull(),
                                org.mockito.ArgumentMatchers.any(RuntimeContext.class)))
                .thenReturn(skill);
        org.mockito.Mockito.when(
                        repo.getAllSkills(org.mockito.ArgumentMatchers.any(RuntimeContext.class)))
                .thenReturn(List.of(skill));
        DynamicSkillMiddleware mw = new DynamicSkillMiddleware(List.of(repo));
        RuntimeContext rc = grantRc();

        String first = mw.onSystemPrompt(null, rc, "base").block();
        SkillBox firstBox = rc.get(SkillBox.class);
        String second = mw.onSystemPrompt(null, rc, "base").block();
        SkillBox secondBox = rc.get(SkillBox.class);

        assertEquals(first, second);
        assertNotSame(
                firstBox, secondBox, "each call builds its own box; no cross-call box sharing");
        // Session state, not box caching, keeps repository reads bounded: establishment reads
        // serve the first pass, the bulk re-read serves the second — the box is rebuilt per
        // call while the repository interaction stays at one establishment + one re-read.
        org.mockito.Mockito.verify(repo, org.mockito.Mockito.times(1)).getAllSkillNames(anyCtx());
        org.mockito.Mockito.verify(repo, org.mockito.Mockito.times(1))
                .getSkill(
                        org.mockito.ArgumentMatchers.eq("my-skill"),
                        org.mockito.ArgumentMatchers.isNull(),
                        anyCtx());
        org.mockito.Mockito.verify(repo, org.mockito.Mockito.times(1)).getAllSkills(anyCtx());
    }

    private static RuntimeContext anyCtx() {
        return org.mockito.ArgumentMatchers.any(RuntimeContext.class);
    }
}
