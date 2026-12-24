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
package io.agentscope.extensions.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.DynamicSkillMiddleware;
import io.agentscope.core.skill.SkillBox;
import io.agentscope.core.skill.SkillHook;
import io.agentscope.core.skill.repository.RuntimeContextSkillRepository;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.scheduler.config.DashScopeModelConfig;
import io.agentscope.extensions.scheduler.config.ModelConfig;
import io.agentscope.extensions.scheduler.config.RuntimeAgentConfig;
import io.agentscope.extensions.scheduler.config.ScheduleConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Unit tests for {@link BaseScheduleAgentTask}. */
class BaseScheduleAgentTaskTest {

    private static final String LOADER = "load_skill_through_path";

    private RuntimeAgentConfig runtimeAgentConfig;
    private ScheduleConfig scheduleConfig;
    private AgentScheduler mockScheduler;

    @BeforeEach
    void setUp() {
        DashScopeModelConfig modelConfig =
                DashScopeModelConfig.builder().apiKey("test-key").modelName("qwen-max").build();

        runtimeAgentConfig =
                RuntimeAgentConfig.builder()
                        .name("TestAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("You are a test assistant")
                        .build();

        scheduleConfig = ScheduleConfig.builder().build();

        mockScheduler = mock(AgentScheduler.class);
    }

    @Test
    void testConstructor() {
        BaseScheduleAgentTask task =
                new BaseScheduleAgentTask(runtimeAgentConfig, scheduleConfig, mockScheduler);

        assertNotNull(task);
        assertNotNull(task.getId());
        assertEquals("TestAgent", task.getName());
    }

    @Test
    void testGetId() {
        BaseScheduleAgentTask task =
                new BaseScheduleAgentTask(runtimeAgentConfig, scheduleConfig, mockScheduler);

        String id = task.getId();
        assertNotNull(id);
        assertFalse(id.isEmpty());
    }

    @Test
    void testGetName() {
        BaseScheduleAgentTask task =
                new BaseScheduleAgentTask(runtimeAgentConfig, scheduleConfig, mockScheduler);

        assertEquals("TestAgent", task.getName());
    }

    @Test
    void testIsCancelled() {
        BaseScheduleAgentTask task =
                new BaseScheduleAgentTask(runtimeAgentConfig, scheduleConfig, mockScheduler);

        assertFalse(task.isCancelled());
    }

    @Test
    void testCancel() {
        BaseScheduleAgentTask task =
                new BaseScheduleAgentTask(runtimeAgentConfig, scheduleConfig, mockScheduler);

        task.cancel();

        assertTrue(task.isCancelled());
        verify(mockScheduler).cancel("TestAgent");
    }

    @Test
    void testGetScheduleConfig() {
        BaseScheduleAgentTask task =
                new BaseScheduleAgentTask(runtimeAgentConfig, scheduleConfig, mockScheduler);

        assertEquals(scheduleConfig, task.getScheduleConfig());
    }

    @Test
    void testGetAgentConfig() {
        BaseScheduleAgentTask task =
                new BaseScheduleAgentTask(runtimeAgentConfig, scheduleConfig, mockScheduler);

        assertEquals(runtimeAgentConfig, task.getAgentConfig());
    }

    @Test
    void testGetExecutionCount() {
        BaseScheduleAgentTask task =
                new BaseScheduleAgentTask(runtimeAgentConfig, scheduleConfig, mockScheduler);

        assertEquals(0, task.getExecutionCount());
    }

    @Test
    void testIncrementExecutionCount() {
        BaseScheduleAgentTask task =
                new BaseScheduleAgentTask(runtimeAgentConfig, scheduleConfig, mockScheduler);

        assertEquals(0, task.getExecutionCount());

        task.incrementExecutionCount();
        assertEquals(1, task.getExecutionCount());

        task.incrementExecutionCount();
        assertEquals(2, task.getExecutionCount());
    }

    @Test
    void testRunWithCancelledTask() {
        BaseScheduleAgentTask task =
                new BaseScheduleAgentTask(runtimeAgentConfig, scheduleConfig, mockScheduler);

        task.cancel();

        assertThrows(IllegalStateException.class, () -> task.run());
    }

    @Test
    void testRunLoadsConfiguredSkillsForEveryExecution() {
        CapturingModel model = new CapturingModel();
        ModelConfig modelConfig = mock(ModelConfig.class);
        when(modelConfig.createModel()).thenReturn(model);
        // Plain repositories are served only by explicit selection; the context-scoped
        // request-bound read is the serving path under the version contract.
        RuntimeContextSkillRepository repository = mock(RuntimeContextSkillRepository.class);
        AgentSkill skill =
                new AgentSkill(
                        "scheduled-skill",
                        "SCHEDULED_SKILL_MARKER",
                        "# Scheduled skill instructions",
                        null);
        when(repository.getAllSkills(any(RuntimeContext.class))).thenReturn(List.of(skill));
        RuntimeAgentConfig config =
                RuntimeAgentConfig.builder()
                        .name("SkillAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("You are a test assistant")
                        .skillRepository(repository)
                        .build();
        BaseScheduleAgentTask task =
                new BaseScheduleAgentTask(config, scheduleConfig, mockScheduler);

        Msg first = task.run().block();
        Msg second = task.run().block();

        assertNotNull(first);
        assertNotNull(second);
        assertEquals("ok", first.getTextContent());
        assertEquals("ok", second.getTextContent());
        verify(repository, atLeast(2)).getAllSkills(any(RuntimeContext.class));
        assertEquals(2, model.inputs.size());
        for (int i = 0; i < model.inputs.size(); i++) {
            assertTrue(
                    model.inputs.get(i).get(0).getTextContent().contains("SCHEDULED_SKILL_MARKER"));
            assertTrue(
                    model.toolSchemas.get(i).stream()
                            .anyMatch(tool -> "load_skill_through_path".equals(tool.getName())));
        }
    }

    private BaseScheduleAgentTask skillTask(
            CapturingModel model, Toolkit toolkit, List<Hook> hooks) {
        ModelConfig modelConfig = mock(ModelConfig.class);
        when(modelConfig.createModel()).thenReturn(model);
        // Plain repositories are served only by explicit selection; the context-scoped
        // request-bound read is the serving path under the version contract.
        RuntimeContextSkillRepository repository = mock(RuntimeContextSkillRepository.class);
        when(repository.getAllSkills(any(RuntimeContext.class)))
                .thenReturn(
                        List.of(
                                new AgentSkill(
                                        "report",
                                        "Repository report",
                                        "instructions",
                                        Map.of("data.txt", "repository content"))));
        RuntimeAgentConfig config =
                RuntimeAgentConfig.builder()
                        .name("SkillAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("test")
                        .toolkit(toolkit)
                        .hooks(hooks)
                        .skillRepository(repository)
                        .build();
        return new BaseScheduleAgentTask(config, scheduleConfig, mockScheduler);
    }

    private void assertRejectedBeforeModel(Toolkit toolkit, List<Hook> hooks, String reason) {
        CapturingModel model = new CapturingModel();
        var task = skillTask(model, toolkit, hooks);
        var original = toolkit.getTool(LOADER);
        var failure = assertThrows(IllegalStateException.class, () -> task.run().block());
        assertTrue(failure.getMessage().contains(reason), failure.getMessage());
        assertTrue(model.inputs.isEmpty());
        verifyNoInteractions(task.getAgentConfig().getSkillRepositories().get(0));
        assertSame(original, toolkit.getTool(LOADER));
    }

    @Test
    void rejectsStaticLoaderBeforeModel() {
        Toolkit toolkit = new Toolkit();
        SkillBox box = new SkillBox(toolkit);
        box.registerSkill(new AgentSkill("other", "Other", "instructions", null));
        box.registerSkillLoadTool();
        assertRejectedBeforeModel(toolkit, List.of(), LOADER);
    }

    public static class CustomLoader {
        @Tool(name = LOADER, description = "Custom loader")
        public String load() {
            return "custom";
        }
    }

    @Test
    void rejectsCallerProvidedCustomLoaderWithoutReplacingIt() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new CustomLoader());
        assertRejectedBeforeModel(toolkit, List.of(), LOADER);
    }

    @Test
    void rejectsCustomLoaderFromHookOnAgentCopy() {
        Hook hook =
                new Hook() {
                    @Override
                    public List<Object> tools() {
                        return List.of(new CustomLoader());
                    }

                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        return Mono.just(event);
                    }
                };
        assertRejectedBeforeModel(new Toolkit(), List.of(hook), LOADER);
    }

    @Test
    void rejectsStaticCatalogEvenWithoutStaticLoader() {
        Toolkit toolkit = new Toolkit();
        SkillBox box = new SkillBox(toolkit);
        box.registerSkill(new AgentSkill("other", "Other", "instructions", null));
        assertRejectedBeforeModel(toolkit, List.of(new SkillHook(box)), "SkillHook");
    }

    @Test
    void rejectsGroupedRuntimeLoaderRegardlessOfActivation() {
        Toolkit toolkit = new Toolkit();
        DynamicSkillMiddleware.toolOnly(List.of()).registerSkillTools(toolkit);
        toolkit.createToolGroup("initial", "Initial", false);
        toolkit.addToolToGroup("initial", LOADER);
        assertRejectedBeforeModel(toolkit, List.of(), LOADER);

        toolkit.updateToolGroups(List.of("initial"), true);
        assertRejectedBeforeModel(toolkit, List.of(), LOADER);

        toolkit.createToolGroup("other", "Other", false);
        toolkit.addToolToGroup("other", LOADER);
        assertRejectedBeforeModel(toolkit, List.of(), LOADER);
    }

    @Test
    void rejectsExternallyRoutedRuntimeLoaderBeforeModel() {
        Toolkit toolkit = new Toolkit();
        new DynamicSkillMiddleware(List.of()).registerSkillTools(toolkit);
        toolkit.routeExternally(LOADER);

        assertRejectedBeforeModel(toolkit, List.of(), "routed externally");
        assertTrue(toolkit.isExternalTool(LOADER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"skillId", "path"})
    void rejectsRuntimeLoaderWithPresetResourceArgument(String key) {
        Toolkit toolkit = new Toolkit();
        new DynamicSkillMiddleware(List.of()).registerSkillTools(toolkit);
        toolkit.updateToolPresetParameters(LOADER, Map.of(key, "missing"));

        assertRejectedBeforeModel(toolkit, List.of(), "preset");
    }

    @Test
    void customLoaderIsAllowedWithoutSkillRepositories() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new CustomLoader());
        var original = toolkit.getTool(LOADER);
        ModelConfig config = mock(ModelConfig.class);
        when(config.createModel()).thenReturn(new CapturingModel());
        var agent =
                RuntimeAgentConfig.builder()
                        .name("custom")
                        .modelConfig(config)
                        .sysPrompt("test")
                        .toolkit(toolkit)
                        .build();
        var task = new BaseScheduleAgentTask(agent, scheduleConfig, mockScheduler);
        assertEquals("ok", task.run().block().getTextContent());
        assertSame(original, toolkit.getTool(LOADER));
    }

    public static class OtherTools {
        @Tool(name = "other_tool", description = "Tool in the newly activated group")
        public String other() {
            return "other";
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"new", "preinstalled", "unrelated-preset"})
    void ungroupedRuntimeLoaderReadsScheduledResourceAfterGroupReset(String registration) {
        Toolkit toolkit = new Toolkit();
        if (!"new".equals(registration)) {
            new DynamicSkillMiddleware(List.of()).registerSkillTools(toolkit);
        }
        if ("unrelated-preset".equals(registration)) {
            toolkit.updateToolPresetParameters(LOADER, Map.of("sessionId", "scheduled"));
        }
        var original = toolkit.getTool(LOADER);
        toolkit.createToolGroup("initial", "Initial", true);
        toolkit.createToolGroup("other", "Other", false);
        toolkit.registerTool(new OtherTools());
        toolkit.addToolToGroup("other", "other_tool");
        toolkit.registerMetaTool();
        CapturingModel model = new CapturingModel();
        model.toolCalls =
                List.of(
                        ToolUseBlock.builder()
                                .id("reset")
                                .name("reset_equipped_tools")
                                .input(Map.of("to_activate", List.of("other")))
                                .build(),
                        ToolUseBlock.builder()
                                .id("read")
                                .name(LOADER)
                                .input(Map.of("skillId", "report_custom", "path", "data.txt"))
                                .build());
        assertEquals("ok", skillTask(model, toolkit, List.of()).run().block().getTextContent());
        assertSame(original, toolkit.getTool(LOADER));
        assertEquals(List.of("initial"), toolkit.getActiveGroups());
        assertEquals(3, model.inputs.size());
        for (int round = 0; round < 2; round++) {
            assertTrue(model.inputs.get(round).get(0).getTextContent().contains("report_custom"));
            assertEquals(
                    1,
                    model.toolSchemas.get(round).stream()
                            .filter(t -> LOADER.equals(t.getName()))
                            .count());
        }
        assertFalse(
                model.toolSchemas.get(0).stream().anyMatch(t -> "other_tool".equals(t.getName())));
        assertTrue(
                model.toolSchemas.get(1).stream().anyMatch(t -> "other_tool".equals(t.getName())));
        assertTrue(
                model.inputs.get(2).stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .filter(r -> "read".equals(r.getId()))
                        .flatMap(r -> r.getOutput().stream())
                        .anyMatch(
                                b ->
                                        b instanceof TextBlock text
                                                && text.getText().contains("repository content")));
    }

    @Test
    void repeatedAndConcurrentRunsDoNotMaterializeSkillResources() {
        ModelConfig modelConfig = mock(ModelConfig.class);
        when(modelConfig.createModel()).thenReturn(new CapturingModel());
        RuntimeContextSkillRepository repository = mock(RuntimeContextSkillRepository.class);
        AgentSkill skill =
                new AgentSkill(
                        "report", "Report", "instructions", Map.of("data.txt", "x".repeat(65536)));
        var contexts = new ConcurrentLinkedQueue<RuntimeContext>();
        when(repository.getAllSkills(any(RuntimeContext.class)))
                .thenAnswer(
                        invocation -> {
                            contexts.add(invocation.getArgument(0));
                            return List.of(skill);
                        });
        RuntimeAgentConfig config =
                RuntimeAgentConfig.builder()
                        .name("SkillAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("test")
                        .skillRepository(repository)
                        .build();
        BaseScheduleAgentTask task =
                new BaseScheduleAgentTask(config, scheduleConfig, mockScheduler);

        assertEquals(20L, Flux.range(0, 20).flatMap(i -> task.run(), 4).count().block());
        assertTrue(contexts.size() >= 20);
        for (RuntimeContext context : contexts) {
            SkillBox box = context.get(SkillBox.class);
            assertNotNull(box);
            assertNull(box.getCodeExecutionWorkDir());
            assertNull(box.getUploadDir());
            assertEquals(
                    skill.getResource("data.txt"),
                    box.getSkill(skill.getSkillId()).getResource("data.txt"));
        }
    }

    @Test
    void testGetIdUniqueness() {
        BaseScheduleAgentTask task1 =
                new BaseScheduleAgentTask(runtimeAgentConfig, scheduleConfig, mockScheduler);
        BaseScheduleAgentTask task2 =
                new BaseScheduleAgentTask(runtimeAgentConfig, scheduleConfig, mockScheduler);

        assertFalse(task1.getId().equals(task2.getId()));
    }

    private static final class CapturingModel extends ChatModelBase {
        private List<ToolUseBlock> toolCalls = List.of();
        private final List<List<Msg>> inputs = new ArrayList<>();
        private final List<List<ToolSchema>> toolSchemas = new ArrayList<>();

        @Override
        public String getModelName() {
            return "capturing";
        }

        @Override
        protected synchronized Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            inputs.add(List.copyOf(messages));
            toolSchemas.add(tools != null ? List.copyOf(tools) : List.of());
            if (inputs.size() <= toolCalls.size()) {
                ToolUseBlock call = toolCalls.get(inputs.size() - 1);
                return Flux.just(ChatResponse.builder().content(List.of(call)).build());
            }
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.<ContentBlock>of(TextBlock.builder().text("ok").build()))
                            .build());
        }
    }
}
