/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.scheduler.quartz;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import io.agentscope.extensions.scheduler.ScheduleAgentTask;
import io.agentscope.extensions.scheduler.config.AgentConfig;
import io.agentscope.extensions.scheduler.config.ModelConfig;
import io.agentscope.extensions.scheduler.config.RuntimeAgentConfig;
import io.agentscope.extensions.scheduler.config.ScheduleConfig;
import io.agentscope.extensions.scheduler.config.ScheduleMode;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.quartz.CronScheduleBuilder;
import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.Trigger;
import org.quartz.Trigger.TriggerState;
import org.quartz.TriggerBuilder;
import org.quartz.UnableToInterruptJobException;

/**
 * Unit tests for {@link QuartzAgentScheduler}.
 *
 * <p>All tests use {@link StubModelConfig} and triggers that cannot fire before teardown, so no
 * test can reach a real model endpoint regardless of scheduling timing.
 */
@Timeout(30)
class QuartzAgentSchedulerTest {

    /**
     * Initial delay that keeps fixedRate/fixedDelay triggers far beyond the test's own lifetime.
     * Without an initial delay the trigger starts at {@code new Date()} and fires mid-test,
     * racing {@code tearDown}'s {@code scheduler.shutdown(true)}.
     */
    private static final long INITIAL_DELAY_MS = 60_000L;

    private static final ModelConfig STUB_MODEL_CONFIG = new StubModelConfig();

    private QuartzAgentScheduler scheduler;

    @BeforeEach
    void setUp() {
        scheduler = QuartzAgentScheduler.builder().autoStart(true).build();
    }

    @ParameterizedTest
    @EnumSource(
            value = ScheduleMode.class,
            names = {"CRON", "FIXED_RATE", "FIXED_DELAY"})
    void taskIsPublishedBeforeQuartzCanFire(ScheduleMode mode) throws Exception {
        Scheduler quartz = mock(Scheduler.class);
        QuartzAgentScheduler adapter =
                QuartzAgentScheduler.builder()
                        .scheduler(quartz)
                        .schedulerId("publication-" + UUID.randomUUID())
                        .autoStart(false)
                        .build();
        RuntimeAgentConfig config =
                RuntimeAgentConfig.builder()
                        .name("immediate")
                        .modelConfig(STUB_MODEL_CONFIG)
                        .sysPrompt("test prompt")
                        .build();
        ScheduleConfig timing =
                switch (mode) {
                    case CRON -> ScheduleConfig.builder().cron("0 0 8 * * ?").build();
                    case FIXED_RATE -> ScheduleConfig.builder().fixedRate(1000L).build();
                    case FIXED_DELAY -> ScheduleConfig.builder().fixedDelay(1000L).build();
                    default -> throw new AssertionError(mode);
                };
        doAnswer(
                        invocation -> {
                            JobDetail detail = invocation.getArgument(0);
                            Trigger trigger = invocation.getArgument(1);
                            // Quartz has stored the job and can dispatch it before scheduleJob
                            // returns.
                            when(quartz.checkExists(detail.getKey())).thenReturn(true);
                            when(quartz.getJobDetail(detail.getKey())).thenReturn(detail);
                            doReturn(List.of(trigger))
                                    .when(quartz)
                                    .getTriggersOfJob(detail.getKey());
                            QuartzScheduleAgentTask ready = adapter.getScheduledAgent("immediate");
                            assertNotNull(ready);
                            assertSame(
                                    config,
                                    ready.getAgentConfig(),
                                    "An early fire needs the full runtime config, not a"
                                            + " control-only fallback");
                            assertSame(timing, ready.getScheduleConfig());
                            assertSame(ready, adapter.schedule(config, timing));
                            JobExecutionContext context = mock(JobExecutionContext.class);
                            when(context.getJobDetail()).thenReturn(detail);
                            new AgentQuartzJob().execute(context);
                            assertEquals(1, ready.getExecutionCount());
                            return new Date();
                        })
                .when(quartz)
                .scheduleJob(any(JobDetail.class), any(Trigger.class));
        try {
            ScheduleAgentTask task = adapter.schedule(config, timing);
            assertSame(task, adapter.getScheduledAgent("immediate"));
            verify(quartz).scheduleJob(any(JobDetail.class), any(Trigger.class));
        } finally {
            adapter.shutdown();
        }
    }

    @Test
    void checkedSchedulingFailureRemovesPendingTaskAndAllowsRetry() throws Exception {
        assertSchedulingFailureRollsBack(false);
    }

    @Test
    void uncheckedSchedulingFailureRemovesPendingTaskAndAllowsRetry() throws Exception {
        assertSchedulingFailureRollsBack(true);
    }

    private void assertSchedulingFailureRollsBack(boolean unchecked) throws Exception {
        Scheduler quartz = mock(Scheduler.class);
        QuartzAgentScheduler adapter =
                QuartzAgentScheduler.builder()
                        .scheduler(quartz)
                        .schedulerId("rollback-" + UUID.randomUUID())
                        .autoStart(false)
                        .build();
        RuntimeAgentConfig config =
                RuntimeAgentConfig.builder()
                        .name("retry")
                        .modelConfig(STUB_MODEL_CONFIG)
                        .sysPrompt("test prompt")
                        .build();
        ScheduleConfig timing = ScheduleConfig.builder().fixedDelay(1000L).build();
        AtomicInteger attempts = new AtomicInteger();
        doAnswer(
                        invocation -> {
                            QuartzScheduleAgentTask pending = adapter.getScheduledAgent("retry");
                            assertNotNull(pending);
                            assertSame(config, pending.getAgentConfig());
                            if (attempts.incrementAndGet() == 1) {
                                if (unchecked)
                                    throw new IllegalStateException("scheduler unavailable");
                                throw new SchedulerException("scheduler unavailable");
                            }
                            return new Date();
                        })
                .when(quartz)
                .scheduleJob(any(JobDetail.class), any(Trigger.class));
        try {
            RuntimeException failure =
                    assertThrows(RuntimeException.class, () -> adapter.schedule(config, timing));
            if (unchecked) {
                assertEquals(IllegalStateException.class, failure.getClass());
            } else {
                assertEquals(SchedulerException.class, failure.getCause().getClass());
            }
            assertNull(adapter.getScheduledAgent("retry"));
            ScheduleAgentTask task = adapter.schedule(config, timing);
            assertNotNull(task);
            assertSame(task, adapter.getScheduledAgent("retry"));
            assertEquals(2, attempts.get(), "A failed attempt must not leave a cached task");
        } finally {
            adapter.shutdown();
        }
    }

    @Test
    void invalidCronRemovesPendingTaskAndAllowsCorrectedRetry() {
        RuntimeAgentConfig config =
                RuntimeAgentConfig.builder()
                        .name("invalid-cron-retry")
                        .modelConfig(STUB_MODEL_CONFIG)
                        .sysPrompt("test prompt")
                        .build();
        ScheduleConfig invalid = mock(ScheduleConfig.class);
        when(invalid.getScheduleMode()).thenReturn(ScheduleMode.CRON);
        when(invalid.getCronExpression()).thenReturn("invalid");

        assertThrows(RuntimeException.class, () -> scheduler.schedule(config, invalid));
        assertNull(scheduler.getScheduledAgent(config.getName()));
        ScheduleConfig corrected = ScheduleConfig.builder().cron("0 0 8 * * ?").build();
        ScheduleAgentTask task = scheduler.schedule(config, corrected);
        assertNotNull(task);
        assertSame(corrected, scheduler.getScheduledAgent(config.getName()).getScheduleConfig());
    }

    @Test
    void testGetAllScheduleAgentTasksFromQuartzFallback() throws SchedulerException {
        Scheduler mockScheduler = mock(Scheduler.class);
        QuartzAgentScheduler mockAgentScheduler =
                QuartzAgentScheduler.builder().scheduler(mockScheduler).build();

        // Mock Quartz returning one job key
        JobKey jobKey = new JobKey("QuartzOnlyTask", "agentscope-quartz");
        when(mockScheduler.getJobKeys(any())).thenReturn(Collections.singleton(jobKey));
        when(mockScheduler.checkExists(jobKey)).thenReturn(true);

        // Mock JobDetail
        JobDetail jobDetail =
                JobBuilder.newJob(AgentQuartzJob.class)
                        .withIdentity(jobKey)
                        .storeDurably(true)
                        .usingJobData("schedulerId", "test-id")
                        .usingJobData("taskName", "QuartzOnlyTask")
                        .build();
        when(mockScheduler.getJobDetail(jobKey)).thenReturn(jobDetail);

        // Mock Trigger (Cron)
        Trigger trigger =
                TriggerBuilder.newTrigger()
                        .withIdentity("trigger", "agentscope-quartz")
                        .withSchedule(CronScheduleBuilder.cronSchedule("0 0 8 * * ?"))
                        .build();
        // Since getTriggersOfJob returns List<? extends Trigger>, we need to be careful with
        // generics
        doReturn(Collections.singletonList(trigger)).when(mockScheduler).getTriggersOfJob(jobKey);

        // Act
        List<ScheduleAgentTask> tasks = mockAgentScheduler.getAllScheduleAgentTasks();

        // Assert
        assertNotNull(tasks);
        assertEquals(1, tasks.size());
        assertEquals("QuartzOnlyTask", tasks.get(0).getName());

        mockAgentScheduler.shutdown();
    }

    @AfterEach
    void tearDown() {
        if (scheduler != null) {
            scheduler.shutdown();
        }
    }

    @Test
    void testConstructorWithValidScheduler() {
        assertNotNull(scheduler);
    }

    @Test
    void testScheduleWithDefaultScheduleConfig() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;

        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("TestAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        // Use CRON as default for testing to avoid immediate execution issues if any
        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        ScheduleAgentTask task = scheduler.schedule(agentConfig, scheduleConfig);

        assertNotNull(task);
        assertEquals("TestAgent", task.getName());
    }

    @Test
    void testScheduleWithNullAgentConfig() {
        ScheduleConfig scheduleConfig = ScheduleConfig.builder().build();

        assertThrows(
                IllegalArgumentException.class, () -> scheduler.schedule(null, scheduleConfig));
    }

    @Test
    void testScheduleWithNullScheduleConfig() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;

        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("TestAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        assertThrows(IllegalArgumentException.class, () -> scheduler.schedule(agentConfig, null));
    }

    @Test
    void testScheduleWithEmptyAgentName() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        RuntimeAgentConfig.builder()
                                .name("")
                                .modelConfig(modelConfig)
                                .sysPrompt("Test prompt")
                                .build());
    }

    @Test
    void testCancel() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;

        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("TestAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        scheduler.schedule(agentConfig, scheduleConfig);

        boolean result = scheduler.cancel("TestAgent");
        assertTrue(result);

        assertNull(scheduler.getScheduledAgent("TestAgent"));
    }

    @Test
    void testCancelNonExistent() {
        boolean result = scheduler.cancel("NonExistentAgent");
        assertFalse(result);
    }

    @Test
    void testGetScheduledAgent() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;

        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("TestAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        scheduler.schedule(agentConfig, scheduleConfig);

        ScheduleAgentTask task = scheduler.getScheduledAgent("TestAgent");
        assertNotNull(task);
        assertEquals("TestAgent", task.getName());
    }

    @Test
    void testGetScheduledAgentWithNullName() {
        ScheduleAgentTask task = scheduler.getScheduledAgent(null);
        assertNull(task);
    }

    @Test
    void testGetScheduledAgentWithEmptyName() {
        ScheduleAgentTask task = scheduler.getScheduledAgent("");
        assertNull(task);
    }

    @Test
    void testGetScheduledAgentNotFound() {
        ScheduleAgentTask task = scheduler.getScheduledAgent("NonExistentAgent");
        assertNull(task);
    }

    @Test
    void testGetAllScheduleAgentTasks() {
        List<ScheduleAgentTask> tasks = scheduler.getAllScheduleAgentTasks();
        assertNotNull(tasks);
        assertEquals(0, tasks.size());
    }

    @Test
    void testGetAllScheduleAgentTasksAfterScheduling() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;

        RuntimeAgentConfig agentConfig1 =
                RuntimeAgentConfig.builder()
                        .name("TestAgent1")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        RuntimeAgentConfig agentConfig2 =
                RuntimeAgentConfig.builder()
                        .name("TestAgent2")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        scheduler.schedule(agentConfig1, scheduleConfig);
        scheduler.schedule(agentConfig2, scheduleConfig);

        List<ScheduleAgentTask> tasks = scheduler.getAllScheduleAgentTasks();
        assertNotNull(tasks);
        assertEquals(2, tasks.size());
    }

    @Test
    void testScheduleAlreadyScheduledTask() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;

        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("TestAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        // Schedule the first time
        ScheduleAgentTask task1 = scheduler.schedule(agentConfig, scheduleConfig);
        assertNotNull(task1);

        // Schedule the same agent again
        ScheduleAgentTask task2 = scheduler.schedule(agentConfig, scheduleConfig);
        assertNotNull(task2);

        // Should return the same instance (based on implementation logic)
        assertEquals(task1, task2);
    }

    @Test
    void testScheduleWithAgentConfigConversion() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;

        // Create a non-RuntimeAgentConfig instance using builder
        AgentConfig agentConfig =
                AgentConfig.builder()
                        .name("TestConversionAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test conversion")
                        .build();

        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        ScheduleAgentTask task = scheduler.schedule(agentConfig, scheduleConfig);

        assertNotNull(task);
        assertEquals("TestConversionAgent", task.getName());
    }

    @Test
    void testScheduleWithWhitespaceOnlyName() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;

        // Should throw exception for whitespace-only names
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        RuntimeAgentConfig.builder()
                                .name("   ")
                                .modelConfig(modelConfig)
                                .sysPrompt("Test prompt")
                                .build());
    }

    @Test
    void testPauseAndResume() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;

        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("TestAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        scheduler.schedule(agentConfig, scheduleConfig);

        boolean pauseResult = scheduler.pause("TestAgent");
        assertTrue(pauseResult);

        TriggerState statePaused = scheduler.getStatus("TestAgent");
        assertEquals(TriggerState.PAUSED, statePaused);

        boolean resumeResult = scheduler.resume("TestAgent");
        assertTrue(resumeResult);

        TriggerState stateNormal = scheduler.getStatus("TestAgent");
        // Depending on timing, it could be NORMAL or other states, but usually NORMAL for cron
        assertEquals(TriggerState.NORMAL, stateNormal);
    }

    @Test
    void testPauseNonExistent() {
        assertFalse(scheduler.pause("NonExistent"));
    }

    @Test
    void testResumeNonExistent() {
        assertFalse(scheduler.resume("NonExistent"));
    }

    @Test
    void testGetStatusNonExistent() {
        assertNull(scheduler.getStatus("NonExistent"));
    }

    @Test
    void runsWithoutSystemPrompt() {
        AgentConfig config =
                AgentConfig.builder().name("NoPrompt").modelConfig(STUB_MODEL_CONFIG).build();

        ScheduleAgentTask task = scheduler.schedule(config, ScheduleConfig.builder().build());
        Msg reply = (Msg) task.run(new UserMessage("Hello")).block();

        assertEquals("ok", reply.getTextContent());
    }

    @Test
    void testScheduleWithNoneScheduleMode() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;

        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("TestAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        ScheduleConfig scheduleConfig = ScheduleConfig.builder().build(); // Default is NONE

        // NONE mode should work (task registered but not scheduled)
        ScheduleAgentTask task = scheduler.schedule(agentConfig, scheduleConfig);
        assertNotNull(task);
        assertNotNull(scheduler.getScheduledAgent("TestAgent"));
    }

    @Test
    void testScheduleWithSpecialCharactersInName() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;

        String specialName = "Test-Agent_123!@#";

        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name(specialName)
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        ScheduleAgentTask task = scheduler.schedule(agentConfig, scheduleConfig);

        assertNotNull(task);
        assertEquals(specialName, task.getName());
    }

    @Test
    void testScheduleWithLongAgentName() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;

        String longName = "A".repeat(200); // Very long name

        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name(longName)
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        ScheduleAgentTask task = scheduler.schedule(agentConfig, scheduleConfig);

        assertNotNull(task);
        assertEquals(longName, task.getName());
    }

    @Test
    void testScheduleWithDifferentModelConfigs() {
        ModelConfig modelConfig1 = STUB_MODEL_CONFIG;

        ModelConfig modelConfig2 = STUB_MODEL_CONFIG;

        RuntimeAgentConfig agentConfig1 =
                RuntimeAgentConfig.builder()
                        .name("TestAgent1")
                        .modelConfig(modelConfig1)
                        .sysPrompt("Test prompt 1")
                        .build();

        RuntimeAgentConfig agentConfig2 =
                RuntimeAgentConfig.builder()
                        .name("TestAgent2")
                        .modelConfig(modelConfig2)
                        .sysPrompt("Test prompt 2")
                        .build();

        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        ScheduleAgentTask task1 = scheduler.schedule(agentConfig1, scheduleConfig);
        ScheduleAgentTask task2 = scheduler.schedule(agentConfig2, scheduleConfig);

        assertNotNull(task1);
        assertNotNull(task2);
        assertEquals("TestAgent1", task1.getName());
        assertEquals("TestAgent2", task2.getName());
    }

    @Test
    void testGetSchedulerType() {
        assertEquals("quartz", scheduler.getSchedulerType());
    }

    @Test
    void testShutdown() {
        // Should not throw exception
        scheduler.shutdown();
        // Calling it again should be safe (idempotent or handled gracefully)
        scheduler.shutdown();
    }

    @Test
    void testBuilderWithAutoStartFalse() {
        QuartzAgentScheduler manualScheduler =
                QuartzAgentScheduler.builder().autoStart(false).build();
        assertNotNull(manualScheduler);
        manualScheduler.shutdown();
    }

    @Test
    void testBuilderWithCustomScheduler() throws SchedulerException {
        Scheduler mockScheduler = mock(Scheduler.class);

        QuartzAgentScheduler customScheduler =
                QuartzAgentScheduler.builder().scheduler(mockScheduler).build();
        assertNotNull(customScheduler);

        // Verify start() was called (default autoStart is true)
        verify(mockScheduler).start();

        customScheduler.shutdown();
    }

    @Test
    void testBuilderWithSchedulerStartThrowingException() throws SchedulerException {
        Scheduler mockScheduler = mock(Scheduler.class);
        doThrow(new SchedulerException("Start failed")).when(mockScheduler).start();

        QuartzAgentScheduler.Builder builder =
                QuartzAgentScheduler.builder().scheduler(mockScheduler);
        assertThrows(RuntimeException.class, builder::build);
    }

    @Test
    void testScheduleFixedRate() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;
        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("FixedRateAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        ScheduleConfig scheduleConfig =
                ScheduleConfig.builder().fixedRate(1000L).initialDelay(INITIAL_DELAY_MS).build();

        ScheduleAgentTask task = scheduler.schedule(agentConfig, scheduleConfig);
        assertNotNull(task);
        assertEquals("FixedRateAgent", task.getName());
    }

    @Test
    void testScheduleFixedDelay() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;
        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("FixedDelayAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        ScheduleConfig scheduleConfig =
                ScheduleConfig.builder().fixedDelay(1000L).initialDelay(INITIAL_DELAY_MS).build();

        ScheduleAgentTask task = scheduler.schedule(agentConfig, scheduleConfig);
        assertNotNull(task);
        assertEquals("FixedDelayAgent", task.getName());
    }

    @Test
    void testScheduleFixedRateWithInvalidValue() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;
        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("InvalidFixedRateAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        // Test with 0
        ScheduleConfig scheduleConfigZero = mock(ScheduleConfig.class);
        when(scheduleConfigZero.getScheduleMode()).thenReturn(ScheduleMode.FIXED_RATE);
        when(scheduleConfigZero.getFixedRate()).thenReturn(0L);
        assertThrows(
                IllegalArgumentException.class,
                () -> scheduler.schedule(agentConfig, scheduleConfigZero));

        // Test with negative
        ScheduleConfig scheduleConfigNegative = mock(ScheduleConfig.class);
        when(scheduleConfigNegative.getScheduleMode()).thenReturn(ScheduleMode.FIXED_RATE);
        when(scheduleConfigNegative.getFixedRate()).thenReturn(-100L);
        assertThrows(
                IllegalArgumentException.class,
                () -> scheduler.schedule(agentConfig, scheduleConfigNegative));
    }

    @Test
    void testScheduleFixedDelayWithInvalidValue() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;
        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("InvalidFixedDelayAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        // Test with 0
        ScheduleConfig scheduleConfigZero = mock(ScheduleConfig.class);
        when(scheduleConfigZero.getScheduleMode()).thenReturn(ScheduleMode.FIXED_DELAY);
        when(scheduleConfigZero.getFixedDelay()).thenReturn(0L);
        assertThrows(
                IllegalArgumentException.class,
                () -> scheduler.schedule(agentConfig, scheduleConfigZero));

        // Test with negative
        ScheduleConfig scheduleConfigNegative = mock(ScheduleConfig.class);
        when(scheduleConfigNegative.getScheduleMode()).thenReturn(ScheduleMode.FIXED_DELAY);
        when(scheduleConfigNegative.getFixedDelay()).thenReturn(-100L);
        assertThrows(
                IllegalArgumentException.class,
                () -> scheduler.schedule(agentConfig, scheduleConfigNegative));
    }

    @Test
    void testScheduleCronWithInvalidValue() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;
        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("InvalidCronAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        // Test with null
        ScheduleConfig scheduleConfigNull = mock(ScheduleConfig.class);
        when(scheduleConfigNull.getScheduleMode()).thenReturn(ScheduleMode.CRON);
        when(scheduleConfigNull.getCronExpression()).thenReturn(null);
        assertThrows(
                IllegalArgumentException.class,
                () -> scheduler.schedule(agentConfig, scheduleConfigNull));

        // Test with blank
        ScheduleConfig scheduleConfigBlank = mock(ScheduleConfig.class);
        when(scheduleConfigBlank.getScheduleMode()).thenReturn(ScheduleMode.CRON);
        when(scheduleConfigBlank.getCronExpression()).thenReturn("  ");
        assertThrows(
                IllegalArgumentException.class,
                () -> scheduler.schedule(agentConfig, scheduleConfigBlank));
    }

    @Test
    void testScheduleWithInitialDelay() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;
        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("InitialDelayAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        ScheduleConfig scheduleConfig =
                ScheduleConfig.builder().cron("0 0 8 * * ?").initialDelay(1000L).build();

        ScheduleAgentTask task = scheduler.schedule(agentConfig, scheduleConfig);
        assertNotNull(task);
    }

    @Test
    void testScheduleWithZoneId() {
        ModelConfig modelConfig = STUB_MODEL_CONFIG;
        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("ZoneIdAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();

        ScheduleConfig scheduleConfig =
                ScheduleConfig.builder().cron("0 0 8 * * ?").zoneId("UTC").build();

        ScheduleAgentTask task = scheduler.schedule(agentConfig, scheduleConfig);
        assertNotNull(task);
    }

    @Test
    void testScheduleThrowingSchedulerException() throws SchedulerException {
        // Mock infrastructure
        Scheduler mockScheduler = mock(Scheduler.class);

        QuartzAgentScheduler mockAgentScheduler =
                QuartzAgentScheduler.builder().scheduler(mockScheduler).build();

        // Setup exception
        doThrow(new SchedulerException("Schedule failed"))
                .when(mockScheduler)
                .scheduleJob(any(JobDetail.class), any(Trigger.class));

        ModelConfig modelConfig = STUB_MODEL_CONFIG;
        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("FailAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();
        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        assertThrows(
                RuntimeException.class,
                () -> mockAgentScheduler.schedule(agentConfig, scheduleConfig));

        mockAgentScheduler.shutdown();
    }

    @Test
    void testCancelThrowingSchedulerException() throws SchedulerException {
        Scheduler mockScheduler = mock(Scheduler.class);

        QuartzAgentScheduler mockAgentScheduler =
                QuartzAgentScheduler.builder().scheduler(mockScheduler).build();

        // We need to put a task in the map to reach the deleteJob call.
        // But the map is private. However, schedule() puts it in.
        // So we schedule successfully, then mock deleteJob failure.

        ModelConfig modelConfig = STUB_MODEL_CONFIG;
        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("CancelFailAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();
        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        mockAgentScheduler.schedule(agentConfig, scheduleConfig);

        doThrow(new SchedulerException("Cancel failed")).when(mockScheduler).deleteJob(any());

        boolean result = mockAgentScheduler.cancel("CancelFailAgent");
        assertFalse(result);

        mockAgentScheduler.shutdown();
    }

    @Test
    void testPauseThrowingSchedulerException() throws SchedulerException {
        Scheduler mockScheduler = mock(Scheduler.class);

        QuartzAgentScheduler mockAgentScheduler =
                QuartzAgentScheduler.builder().scheduler(mockScheduler).build();

        ModelConfig modelConfig = STUB_MODEL_CONFIG;
        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("PauseFailAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();
        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        mockAgentScheduler.schedule(agentConfig, scheduleConfig);

        doThrow(new SchedulerException("Pause failed")).when(mockScheduler).pauseJob(any());

        boolean result = mockAgentScheduler.pause("PauseFailAgent");
        assertFalse(result);

        mockAgentScheduler.shutdown();
    }

    @Test
    void testResumeThrowingSchedulerException() throws SchedulerException {
        Scheduler mockScheduler = mock(Scheduler.class);

        QuartzAgentScheduler mockAgentScheduler =
                QuartzAgentScheduler.builder().scheduler(mockScheduler).build();

        ModelConfig modelConfig = STUB_MODEL_CONFIG;
        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("ResumeFailAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();
        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        mockAgentScheduler.schedule(agentConfig, scheduleConfig);

        doThrow(new SchedulerException("Resume failed")).when(mockScheduler).resumeJob(any());

        boolean result = mockAgentScheduler.resume("ResumeFailAgent");
        assertFalse(result);

        mockAgentScheduler.shutdown();
    }

    @Test
    void testGetStatusThrowingSchedulerException() throws SchedulerException {
        Scheduler mockScheduler = mock(Scheduler.class);

        QuartzAgentScheduler mockAgentScheduler =
                QuartzAgentScheduler.builder().scheduler(mockScheduler).build();

        ModelConfig modelConfig = STUB_MODEL_CONFIG;
        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("StatusFailAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();
        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        mockAgentScheduler.schedule(agentConfig, scheduleConfig);

        doThrow(new SchedulerException("Status failed")).when(mockScheduler).getTriggerState(any());

        assertThrows(RuntimeException.class, () -> mockAgentScheduler.getStatus("StatusFailAgent"));

        mockAgentScheduler.shutdown();
    }

    @Test
    void testNonBlockingShutdown() throws SchedulerException {
        Scheduler mockScheduler = mock(Scheduler.class);

        QuartzAgentScheduler mockAgentScheduler =
                QuartzAgentScheduler.builder().scheduler(mockScheduler).build();

        mockAgentScheduler.shutdown(false);

        verify(mockScheduler).shutdown(false);
    }

    @Test
    void testShutdownThrowingSchedulerException() throws SchedulerException {
        Scheduler mockScheduler = mock(Scheduler.class);

        QuartzAgentScheduler mockAgentScheduler =
                QuartzAgentScheduler.builder().scheduler(mockScheduler).build();

        doThrow(new SchedulerException("Shutdown failed")).when(mockScheduler).shutdown(true);

        // Should catch and log error, not throw
        mockAgentScheduler.shutdown();

        verify(mockScheduler).shutdown(true);
    }

    @Test
    void testInterruptNonExistent() {
        assertFalse(scheduler.interrupt("NonExistent"));
    }

    @Test
    void testInterruptSuccess() throws SchedulerException {
        Scheduler mockScheduler = mock(Scheduler.class);

        QuartzAgentScheduler mockAgentScheduler =
                QuartzAgentScheduler.builder().scheduler(mockScheduler).build();

        ModelConfig modelConfig = STUB_MODEL_CONFIG;
        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("InterruptAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();
        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        mockAgentScheduler.schedule(agentConfig, scheduleConfig);

        assertTrue(mockAgentScheduler.interrupt("InterruptAgent"));
        verify(mockScheduler).interrupt(any(JobKey.class));

        mockAgentScheduler.shutdown();
    }

    @Test
    void testInterruptThrowingSchedulerException() throws SchedulerException {
        Scheduler mockScheduler = mock(Scheduler.class);

        QuartzAgentScheduler mockAgentScheduler =
                QuartzAgentScheduler.builder().scheduler(mockScheduler).build();

        ModelConfig modelConfig = STUB_MODEL_CONFIG;
        RuntimeAgentConfig agentConfig =
                RuntimeAgentConfig.builder()
                        .name("InterruptFailAgent")
                        .modelConfig(modelConfig)
                        .sysPrompt("Test prompt")
                        .build();
        ScheduleConfig scheduleConfig = ScheduleConfig.builder().cron("0 0 8 * * ?").build();

        mockAgentScheduler.schedule(agentConfig, scheduleConfig);

        doThrow(new UnableToInterruptJobException("Interrupt failed"))
                .when(mockScheduler)
                .interrupt(any(JobKey.class));

        assertFalse(mockAgentScheduler.interrupt("InterruptFailAgent"));

        mockAgentScheduler.shutdown();
    }

    @Test
    void testRescheduleNextFixedDelay() throws SchedulerException {
        Scheduler mockScheduler = mock(Scheduler.class);

        QuartzAgentScheduler mockAgentScheduler =
                QuartzAgentScheduler.builder().scheduler(mockScheduler).build();

        JobKey jobKey = new JobKey("testJob", "testGroup");
        long delay = 1000L;

        mockAgentScheduler.rescheduleNextFixedDelay(jobKey, delay);

        verify(mockScheduler).scheduleJob(any(Trigger.class));

        mockAgentScheduler.shutdown();
    }

    @Test
    void testRescheduleNextFixedDelayThrowingException() throws SchedulerException {
        Scheduler mockScheduler = mock(Scheduler.class);

        QuartzAgentScheduler mockAgentScheduler =
                QuartzAgentScheduler.builder().scheduler(mockScheduler).build();

        JobKey jobKey = new JobKey("testJob", "testGroup");

        doThrow(new SchedulerException("Reschedule failed"))
                .when(mockScheduler)
                .scheduleJob(any(Trigger.class));

        assertThrows(
                RuntimeException.class,
                () -> mockAgentScheduler.rescheduleNextFixedDelay(jobKey, 1000L));

        mockAgentScheduler.shutdown();
    }

    @Test
    void testBuilderWithCustomSchedulerId() {
        String customId = "custom-scheduler-id";
        QuartzAgentScheduler customScheduler =
                QuartzAgentScheduler.builder().schedulerId(customId).build();

        assertNotNull(customScheduler);
        // Verify registered in registry
        assertEquals(customScheduler, QuartzAgentSchedulerRegistry.get(customId));

        customScheduler.shutdown();
        // Verify unregistered
        assertNull(QuartzAgentSchedulerRegistry.get(customId));
    }
}
