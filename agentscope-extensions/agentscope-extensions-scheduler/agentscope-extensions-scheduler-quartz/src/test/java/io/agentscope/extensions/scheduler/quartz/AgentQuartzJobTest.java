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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.extensions.scheduler.config.ScheduleConfig;
import io.agentscope.extensions.scheduler.config.ScheduleMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.JobKey;
import org.quartz.Trigger;
import org.quartz.TriggerKey;
import reactor.core.publisher.Mono;

/** Unit tests for {@link AgentQuartzJob}. */
class AgentQuartzJobTest {

    private AgentQuartzJob agentQuartzJob;
    private QuartzAgentScheduler mockScheduler;
    private JobExecutionContext mockContext;
    private JobDetail mockJobDetail;
    private JobDataMap mockJobDataMap;
    private QuartzScheduleAgentTask mockTask;
    private final TriggerKey triggerKey = new TriggerKey("test-trigger");
    private final String schedulerId = "test-scheduler-id";
    private final String taskName = "test-task-name";

    @BeforeEach
    void setUp() {
        agentQuartzJob = new AgentQuartzJob();
        mockScheduler = mock(QuartzAgentScheduler.class);
        mockContext = mock(JobExecutionContext.class);
        mockJobDetail = mock(JobDetail.class);
        mockJobDataMap = mock(JobDataMap.class);
        mockTask = mock(QuartzScheduleAgentTask.class);

        // Setup common mock behavior
        when(mockContext.getJobDetail()).thenReturn(mockJobDetail);
        when(mockJobDetail.getJobDataMap()).thenReturn(mockJobDataMap);
        when(mockJobDataMap.getString("schedulerId")).thenReturn(schedulerId);
        when(mockJobDataMap.getString("taskName")).thenReturn(taskName);
        when(mockTask.matchesRegistration(null)).thenReturn(true);
        Trigger trigger = mock(Trigger.class);
        when(trigger.getKey()).thenReturn(triggerKey);
        when(mockContext.getTrigger()).thenReturn(trigger);

        // Register mock scheduler
        QuartzAgentSchedulerRegistry.register(schedulerId, mockScheduler);
    }

    @AfterEach
    void tearDown() {
        QuartzAgentSchedulerRegistry.unregister(schedulerId);
    }

    @Test
    void testExecuteSuccess() throws JobExecutionException {
        // Setup task
        when(mockScheduler.getScheduledAgent(taskName)).thenReturn(mockTask);
        when(mockTask.runForQuartz(any(Runnable.class)))
                .thenReturn(
                        Mono.just(
                                Msg.builder()
                                        .content(TextBlock.builder().text("test").build())
                                        .build()));

        // Setup ScheduleConfig (default NONE or CRON)
        ScheduleConfig scheduleConfig = mock(ScheduleConfig.class);
        when(scheduleConfig.getScheduleMode()).thenReturn(ScheduleMode.CRON);
        when(mockTask.getScheduleConfig()).thenReturn(scheduleConfig);

        // Execute
        agentQuartzJob.execute(mockContext);

        // Verify
        verify(mockTask, times(1)).runForQuartz(any(Runnable.class));
        verify(mockScheduler, never()).rescheduleNextFixedDelay(any(), any(), anyLong());
    }

    @Test
    void testExecuteWithMissingSchedulerIdFallback() throws JobExecutionException {
        // Setup missing schedulerId
        when(mockJobDataMap.getString("schedulerId")).thenReturn(null);

        // Register default scheduler
        QuartzAgentScheduler defaultScheduler = mock(QuartzAgentScheduler.class);
        QuartzAgentSchedulerRegistry.register("default-scheduler", defaultScheduler);

        // Setup task on default scheduler
        QuartzScheduleAgentTask defaultTask = mock(QuartzScheduleAgentTask.class);
        when(defaultTask.matchesRegistration(null)).thenReturn(true);
        when(defaultScheduler.getScheduledAgent(taskName)).thenReturn(defaultTask);
        when(defaultTask.runForQuartz(any(Runnable.class)))
                .thenReturn(
                        Mono.just(
                                Msg.builder()
                                        .content(TextBlock.builder().text("test").build())
                                        .build()));

        ScheduleConfig scheduleConfig = mock(ScheduleConfig.class);
        when(scheduleConfig.getScheduleMode()).thenReturn(ScheduleMode.CRON);
        when(defaultTask.getScheduleConfig()).thenReturn(scheduleConfig);

        try {
            // Execute
            agentQuartzJob.execute(mockContext);

            // Verify
            verify(defaultTask, times(1)).runForQuartz(any(Runnable.class));
        } finally {
            QuartzAgentSchedulerRegistry.unregister("default-scheduler");
        }
    }

    @Test
    void testExecuteSchedulerNotFound() {
        // A persisted trigger fires in a JVM where its scheduler is not registered (e.g. restart)
        QuartzAgentSchedulerRegistry.unregister(schedulerId);
        when(mockJobDetail.getKey()).thenReturn(new JobKey(taskName, "agentscope-quartz"));

        JobExecutionException exception =
                assertThrows(
                        JobExecutionException.class, () -> agentQuartzJob.execute(mockContext));

        assertUnresolvedTaskFailure(exception);
        verify(mockScheduler, never()).getScheduledAgent(any());
    }

    @Test
    void testExecuteTaskNotFound() {
        when(mockScheduler.getScheduledAgent(taskName)).thenReturn(null);
        when(mockJobDetail.getKey()).thenReturn(new JobKey(taskName, "agentscope-quartz"));

        JobExecutionException exception =
                assertThrows(
                        JobExecutionException.class, () -> agentQuartzJob.execute(mockContext));

        assertUnresolvedTaskFailure(exception);
        verify(mockTask, never()).runForQuartz(any(Runnable.class));
    }

    /** An unresolved task must fail the job without refiring it or removing its schedule. */
    private void assertUnresolvedTaskFailure(JobExecutionException exception) {
        String message = exception.getMessage();
        assertTrue(message.contains("schedulerId=" + schedulerId), message);
        assertTrue(message.contains("taskName=" + taskName), message);
        assertTrue(message.contains("jobKey=agentscope-quartz." + taskName), message);
        assertFalse(exception.refireImmediately());
        assertFalse(exception.unscheduleFiringTrigger());
        assertFalse(exception.unscheduleAllTriggers());
    }

    @Test
    void staleFixedDelayFiringDoesNotDispatchToReplacementTask() throws JobExecutionException {
        when(mockScheduler.getScheduledAgent(taskName)).thenReturn(mockTask);
        when(mockJobDataMap.getString("fixedDelayTriggerGroup")).thenReturn("old-registration");

        agentQuartzJob.execute(mockContext);

        verify(mockTask, never()).runForQuartz(any(Runnable.class));
        verify(mockScheduler, never()).rescheduleNextFixedDelay(any(), any(), anyLong());
    }

    @Test
    void testExecuteWithException() {
        // Setup task to throw exception
        when(mockScheduler.getScheduledAgent(taskName)).thenReturn(mockTask);
        when(mockTask.runForQuartz(any(Runnable.class)))
                .thenThrow(new RuntimeException("Execution failed"));
        when(mockTask.getScheduleConfig()).thenReturn(ScheduleConfig.builder().build());

        // Verify JobExecutionException is thrown
        assertThrows(JobExecutionException.class, () -> agentQuartzJob.execute(mockContext));
    }

    @Test
    void testDeferredStartupFailureDoesNotRescheduleAfterErrorIsWrapped() {
        var constructionFailure = new IllegalArgumentException("invalid configuration");
        var reportedFailure = new IllegalStateException("operator error", constructionFailure);
        when(mockScheduler.getScheduledAgent(taskName)).thenReturn(mockTask);
        when(mockTask.getScheduleConfig())
                .thenReturn(ScheduleConfig.builder().fixedDelay(1000L).build());
        when(mockTask.runForQuartz(any(Runnable.class))).thenReturn(Mono.error(reportedFailure));

        var error =
                assertThrows(
                        JobExecutionException.class, () -> agentQuartzJob.execute(mockContext));

        assertSame(reportedFailure, error.getCause());
        verify(mockScheduler, never()).rescheduleNextFixedDelay(any(), any(), anyLong());
    }

    @Test
    void testExecuteFixedDelay() throws JobExecutionException {
        // Setup task
        when(mockScheduler.getScheduledAgent(taskName)).thenReturn(mockTask);
        when(mockTask.runForQuartz(any(Runnable.class)))
                .thenAnswer(
                        invocation -> {
                            invocation.<Runnable>getArgument(0).run();
                            return Mono.just(
                                    Msg.builder()
                                            .content(TextBlock.builder().text("test").build())
                                            .build());
                        });

        // Setup ScheduleConfig for FIXED_DELAY
        ScheduleConfig scheduleConfig = mock(ScheduleConfig.class);
        when(scheduleConfig.getScheduleMode()).thenReturn(ScheduleMode.FIXED_DELAY);
        when(mockTask.getScheduleConfig()).thenReturn(scheduleConfig);

        // Setup fixed delay value in JobDataMap
        long delay = 1000L;
        when(mockJobDataMap.getLongValue("fixedDelay")).thenReturn(delay);

        // Execute
        agentQuartzJob.execute(mockContext);

        // Verify run called and reschedule called
        verify(mockTask, times(1)).runForQuartz(any(Runnable.class));
        verify(mockScheduler, times(1)).rescheduleNextFixedDelay(mockTask, triggerKey, delay);
    }

    @Test
    void testFailedFixedDelayPreservesExecutionErrorIfReschedulingAlsoFails() {
        var executionFailure = new IllegalStateException("model failed");
        var rescheduleFailure = new IllegalStateException("Quartz store failed");
        configureFailedFixedDelay(executionFailure);
        doThrow(rescheduleFailure)
                .when(mockScheduler)
                .rescheduleNextFixedDelay(mockTask, triggerKey, 1000L);

        JobExecutionException error =
                assertThrows(
                        JobExecutionException.class, () -> agentQuartzJob.execute(mockContext));

        assertSame(executionFailure, error.getCause());
        assertSame(
                rescheduleFailure,
                java.util.Arrays.stream(error.getSuppressed()).findFirst().orElse(null));
    }

    @Test
    void testCancelledFixedDelayFailureDoesNotReschedule() {
        var executionFailure = new IllegalStateException("model failed");
        configureFailedFixedDelay(executionFailure);
        when(mockTask.isCancelled()).thenReturn(true);

        JobExecutionException error =
                assertThrows(
                        JobExecutionException.class, () -> agentQuartzJob.execute(mockContext));

        assertSame(executionFailure, error.getCause());
        verify(mockScheduler, never()).rescheduleNextFixedDelay(any(), any(), anyLong());
    }

    private void configureFailedFixedDelay(RuntimeException failure) {
        when(mockScheduler.getScheduledAgent(taskName)).thenReturn(mockTask);
        when(mockTask.getScheduleConfig())
                .thenReturn(ScheduleConfig.builder().fixedDelay(1000L).build());
        when(mockTask.runForQuartz(any(Runnable.class)))
                .thenAnswer(
                        invocation -> {
                            invocation.<Runnable>getArgument(0).run();
                            return Mono.error(failure);
                        });
        when(mockJobDataMap.getLongValue("fixedDelay")).thenReturn(1000L);
    }

    @Test
    void testInterrupt() {
        assertDoesNotThrow(() -> agentQuartzJob.interrupt());
        // Since interrupted field is private and used internally (not exposed or used in logic much
        // yet),
        // we just verify it doesn't throw.
    }

    @Test
    void testExecuteInterruptedSkipsRun() throws JobExecutionException {
        when(mockScheduler.getScheduledAgent(taskName)).thenReturn(mockTask);
        agentQuartzJob.interrupt();
        agentQuartzJob.execute(mockContext);
        verify(mockTask, never()).runForQuartz(any(Runnable.class));
        verify(mockScheduler, never()).rescheduleNextFixedDelay(any(), any(), anyLong());
    }

    @Test
    void testInterruptDuringFailedRunSkipsReschedule() {
        var failure = new IllegalStateException("model failed");
        configureFailedFixedDelay(failure);
        when(mockTask.runForQuartz(any(Runnable.class)))
                .thenAnswer(
                        invocation ->
                                Mono.defer(
                                        () -> {
                                            invocation.<Runnable>getArgument(0).run();
                                            agentQuartzJob.interrupt();
                                            return Mono.error(failure);
                                        }));

        JobExecutionException error =
                assertThrows(
                        JobExecutionException.class, () -> agentQuartzJob.execute(mockContext));

        assertSame(failure, error.getCause());
        verify(mockScheduler, never()).rescheduleNextFixedDelay(any(), any(), anyLong());
    }

    @Test
    void testExecuteWithInputMsgSuccess() throws JobExecutionException {
        when(mockScheduler.getScheduledAgent(taskName)).thenReturn(mockTask);
        when(mockTask.runForQuartz(any(Runnable.class), any(Msg.class)))
                .thenReturn(
                        Mono.just(
                                Msg.builder()
                                        .content(
                                                TextBlock.builder().text("test with input").build())
                                        .build()));

        ScheduleConfig scheduleConfig = mock(ScheduleConfig.class);
        when(scheduleConfig.getScheduleMode()).thenReturn(ScheduleMode.CRON);
        when(mockTask.getScheduleConfig()).thenReturn(scheduleConfig);
        when(mockJobDataMap.getString("inputMsg")).thenReturn("{\"name\":\"test_input\"}");

        assertDoesNotThrow(() -> agentQuartzJob.execute(mockContext));

        verify(mockTask, times(1)).runForQuartz(any(Runnable.class), any(Msg.class));
        verify(mockTask, never()).runForQuartz(any(Runnable.class));
    }

    @Test
    void testExecuteWithInputMsgDeserializationFailure() {
        when(mockScheduler.getScheduledAgent(taskName)).thenReturn(mockTask);

        Trigger mockTrigger = mock(Trigger.class);
        when(mockContext.getTrigger()).thenReturn(mockTrigger);
        when(mockTrigger.getKey()).thenReturn(new TriggerKey("test-trigger"));
        when(mockJobDetail.getKey()).thenReturn(new JobKey(taskName));

        // Setup invalid JSON in JobDataMap to force a deserialization exception
        when(mockJobDataMap.getString("inputMsg")).thenReturn("{invalid-json-format}");

        // Execute and capture the thrown JobExecutionException
        JobExecutionException exception =
                assertThrows(
                        JobExecutionException.class, () -> agentQuartzJob.execute(mockContext));

        // Verify that the exception is marked to unschedule the firing trigger
        assertTrue(
                exception.unscheduleFiringTrigger(),
                "The exception should trigger unscheduling due to toxic data.");
        assertTrue(
                exception.getMessage().contains("Invalid inputMsg JSON"),
                "The exception message should indicate an invalid JSON format.");

        // Verify that neither run() nor run(Msg) was called because execution was aborted
        verify(mockTask, never()).runForQuartz(any(Runnable.class));
        verify(mockTask, never()).runForQuartz(any(Runnable.class), any(Msg.class));
    }
}
