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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.SkillBox;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.skill.repository.RuntimeContextSkillRepository;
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
import reactor.core.publisher.Flux;

/** Unit tests for {@link BaseScheduleAgentTask}. */
class BaseScheduleAgentTaskTest {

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
        AgentSkillRepository repository = mock(AgentSkillRepository.class);
        AgentSkill skill =
                new AgentSkill(
                        "scheduled-skill",
                        "SCHEDULED_SKILL_MARKER",
                        "# Scheduled skill instructions",
                        null);
        when(repository.getAllSkills()).thenReturn(List.of(skill));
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
        verify(repository, atLeast(2)).getAllSkills();
        assertEquals(2, model.inputs.size());
        for (int i = 0; i < model.inputs.size(); i++) {
            assertTrue(
                    model.inputs.get(i).get(0).getTextContent().contains("SCHEDULED_SKILL_MARKER"));
            assertTrue(
                    model.toolSchemas.get(i).stream()
                            .anyMatch(tool -> "load_skill_through_path".equals(tool.getName())));
        }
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
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.<ContentBlock>of(TextBlock.builder().text("ok").build()))
                            .build());
        }
    }
}
