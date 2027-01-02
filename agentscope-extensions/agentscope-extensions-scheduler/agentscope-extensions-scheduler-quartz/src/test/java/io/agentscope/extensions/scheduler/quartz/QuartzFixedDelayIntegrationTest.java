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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.extensions.scheduler.ScheduleAgentTask;
import io.agentscope.extensions.scheduler.config.ModelConfig;
import io.agentscope.extensions.scheduler.config.RuntimeAgentConfig;
import io.agentscope.extensions.scheduler.config.ScheduleConfig;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.quartz.CronTrigger;
import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.SimpleTrigger;
import org.quartz.Trigger;
import org.quartz.Trigger.TriggerState;
import org.quartz.TriggerBuilder;
import org.quartz.TriggerKey;
import org.quartz.impl.StdSchedulerFactory;
import org.quartz.listeners.JobListenerSupport;
import org.quartz.listeners.SchedulerListenerSupport;
import reactor.core.publisher.Mono;

@Timeout(20)
class QuartzFixedDelayIntegrationTest {

    private static final String TASK = "FixedDelayAgent";
    private static final String CRON = "0/1 * * * * ?";
    private static final long DELAY_MS = 200;

    private final LinkedBlockingQueue<Outcome> outcomes = new LinkedBlockingQueue<>();
    private Scheduler quartz;
    private QuartzAgentScheduler scheduler;

    @BeforeEach
    void setUp() throws Exception {
        String schedulerId = "fixed-delay-" + UUID.randomUUID();
        Properties props = new Properties();
        props.setProperty("org.quartz.scheduler.instanceName", schedulerId);
        props.setProperty("org.quartz.threadPool.threadCount", "2");
        quartz = new StdSchedulerFactory(props).getScheduler();
        scheduler =
                QuartzAgentScheduler.builder()
                        .scheduler(quartz)
                        .schedulerId(schedulerId)
                        .autoStart(false)
                        .build();
        quartz.getListenerManager()
                .addJobListener(
                        new JobListenerSupport() {
                            @Override
                            public String getName() {
                                return "fixed-delay-outcomes";
                            }

                            @Override
                            public void jobWasExecuted(
                                    JobExecutionContext context, JobExecutionException error) {
                                outcomes.add(
                                        new Outcome(
                                                context.getFireInstanceId(),
                                                context.getTrigger().getKey(),
                                                context.getRefireCount(),
                                                error));
                            }
                        });
    }

    @AfterEach
    void tearDown() {
        if (scheduler != null) {
            // This test verifies fixed-delay rescheduling, not graceful draining. Waiting for a
            // job that raced cancellation can pin the Windows Surefire fork indefinitely.
            scheduler.shutdown(false);
        }
    }

    @Test
    void testFixedDelayReschedulesAndRunsMultipleTimes() throws Exception {
        ScheduleAgentTask task = scheduleFixedDelay(new StubModelConfig(), "");
        try {
            quartz.start();
            assertNull(nextOutcome().error());
            assertNull(nextOutcome().error());
        } finally {
            task.cancel();
        }
    }

    @Test
    void firstFiringCanRunBeforeScheduleJobReturns() throws Exception {
        var shared = mock(Scheduler.class, delegatesTo(quartz));
        var owner = newController(shared);
        doAnswer(
                        call -> {
                            quartz.scheduleJob(
                                    call.<JobDetail>getArgument(0),
                                    call.<Set<Trigger>>getArgument(1),
                                    false);
                            assertNull(nextOutcome().error());
                            return null;
                        })
                .when(shared)
                .scheduleJob(any(JobDetail.class), anySet(), eq(false));
        try {
            quartz.start();
            var runs = new AtomicInteger();
            var model =
                    new StubModelConfig(
                            () -> {
                                if (runs.getAndIncrement() == 0) {
                                    assertNull(owner.getScheduledAgent(TASK));
                                    assertNull(scheduler.getScheduledAgent(TASK));
                                }
                            });
            var task =
                    owner.schedule(
                            config(model, "test"),
                            ScheduleConfig.builder().fixedDelay(DELAY_MS).build());
            assertSame(task, owner.getScheduledAgent(TASK));
            assertNull(nextOutcome().error());
            assertTrue(runs.get() >= 2);
        } finally {
            owner.cancel(TASK);
            owner.shutdown(false);
        }
    }

    @Test
    void manualFiringDoesNotStartAnotherFixedDelayWhilePaused() throws Exception {
        var runs = new AtomicInteger();
        var task = scheduleFixedDelay(new StubModelConfig(runs::incrementAndGet), "test");
        try {
            var scheduled = quartz.getTriggersOfJob(task.getJobKey()).get(0).getKey();
            assertTrue(scheduler.pause(TASK));
            quartz.triggerJob(task.getJobKey());
            quartz.start();
            var manual = nextOutcome();
            assertNull(manual.error());
            assertNotEquals(scheduled, manual.trigger());
            assertEquals(1, runs.get());
            assertNull(outcomes.poll(DELAY_MS * 2, TimeUnit.MILLISECONDS));
            assertEquals(TriggerState.PAUSED, scheduler.getStatus(TASK));

            assertTrue(scheduler.resume(TASK));
            assertEquals(scheduled, nextOutcome().trigger());
        } finally {
            task.cancel();
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void namedControlsWithQueuedOneShot(boolean cron, boolean keepRecurring) throws Exception {
        var config =
                cron
                        ? ScheduleConfig.builder().cron(CRON).build()
                        : ScheduleConfig.builder().fixedRate(DELAY_MS).build();
        var task =
                (QuartzScheduleAgentTask)
                        scheduler.schedule(config(new StubModelConfig(), "test"), config);
        var jobKey = task.getJobKey();
        var recurringKey = TriggerKey.triggerKey(jobKey.getName(), jobKey.getGroup());
        if (!keepRecurring) {
            assertTrue(quartz.unscheduleJob(recurringKey));
            assertTrue(quartz.getJobDetail(jobKey).isDurable());
        }
        quartz.triggerJob(jobKey);
        var triggers = quartz.getTriggersOfJob(jobKey);
        assertEquals(keepRecurring ? 2 : 1, triggers.size());
        var manual =
                triggers.stream()
                        .map(Trigger::getKey)
                        .filter(key -> !recurringKey.equals(key))
                        .findFirst()
                        .orElseThrow();
        assertEquals(
                0,
                assertInstanceOf(SimpleTrigger.class, quartz.getTrigger(manual))
                        .getRepeatInterval());

        var normal = keepRecurring ? TriggerState.NORMAL : TriggerState.NONE;
        var paused = keepRecurring ? TriggerState.PAUSED : TriggerState.NONE;
        assertAll(
                () -> assertEquals(normal, scheduler.getStatus(TASK)),
                () -> {
                    assertTrue(scheduler.pause(TASK));
                    assertEquals(TriggerState.NORMAL, quartz.getTriggerState(manual));
                    assertEquals(paused, scheduler.getStatus(TASK));
                },
                () -> {
                    assertTrue(scheduler.resume(TASK));
                    assertEquals(TriggerState.NORMAL, quartz.getTriggerState(manual));
                    assertEquals(normal, scheduler.getStatus(TASK));
                });
        var controller = newController(quartz);
        try {
            var restored = controller.getScheduledAgent(TASK).getScheduleConfig();
            if (keepRecurring && cron) {
                assertEquals(CRON, restored.getCronExpression());
            } else if (keepRecurring) {
                assertEquals(DELAY_MS, restored.getFixedRate());
            }
        } finally {
            controller.shutdown(false);
        }
    }

    @Test
    void namedControlsFindLegacyFixedDelaySuccessor() throws Exception {
        var jobKey = JobKey.jobKey(TASK, "agentscope-quartz");
        var successor = TriggerKey.triggerKey("legacy-successor", jobKey.getGroup());
        quartz.scheduleJob(
                JobBuilder.newJob(AgentQuartzJob.class)
                        .withIdentity(jobKey)
                        .storeDurably(true)
                        .usingJobData("fixedDelay", DELAY_MS)
                        .build(),
                TriggerBuilder.newTrigger().withIdentity(successor).build());

        assertEquals(TriggerState.NORMAL, scheduler.getStatus(TASK));
        assertTrue(scheduler.pause(TASK));
        assertEquals(TriggerState.PAUSED, scheduler.getStatus(TASK));
        assertTrue(scheduler.resume(TASK));
        assertEquals(TriggerState.NORMAL, scheduler.getStatus(TASK));
    }

    @Test
    void testFixedDelayContinuesAfterFailedExecution() throws Exception {
        var attempts = new AtomicInteger();
        var model =
                new StubModelConfig(
                        () -> {
                            if (attempts.incrementAndGet() == 1) {
                                throw new IllegalArgumentException("Model unavailable");
                            }
                        });
        var task = scheduleFixedDelay(model, "test");
        try {
            quartz.start();
            var first = nextOutcome();
            assertNotNull(first.error());
            assertInstanceOf(IllegalArgumentException.class, first.error().getCause());
            assertFalse(first.error().refireImmediately());
            var second = nextOutcome();
            assertNull(second.error());
            assertEquals(0, second.refireCount());
            assertNotEquals(first.fireId(), second.fireId());
            assertNotEquals(first.trigger(), second.trigger());
        } finally {
            task.cancel();
        }
    }

    @Test
    void failedRunDoesNotReplaceNewScheduleAfterCancellation() throws Exception {
        var model = new BlockedFailure();
        var replacementRan = new CountDownLatch(1);
        var oldTask = scheduleFixedDelay(model.config(), "test");
        try {
            quartz.start();
            assertTrue(model.started.await(5, TimeUnit.SECONDS));
            assertTrue(scheduler.cancel(TASK));
            scheduler.schedule(
                    config(new StubModelConfig(replacementRan::countDown), "test"),
                    ScheduleConfig.builder().cron(CRON).build());
            model.finish.countDown();

            var key = oldTask.getJobKey();
            var trigger = quartz.getTrigger(TriggerKey.triggerKey(key.getName(), key.getGroup()));
            assertEquals(CRON, assertInstanceOf(CronTrigger.class, trigger).getCronExpression());
            assertTrue(replacementRan.await(5, TimeUnit.SECONDS), "replacement cron must fire");
        } finally {
            model.finish.countDown();
            scheduler.cancel(TASK);
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true"})
    void namedControlsFollowReplacementInSharedQuartzStore(
            boolean oldFixedDelay, boolean newFixedDelay) throws Exception {
        var oldTask =
                (QuartzScheduleAgentTask)
                        scheduler.schedule(
                                config(new StubModelConfig(), "old"),
                                oldFixedDelay
                                        ? ScheduleConfig.builder().fixedDelay(DELAY_MS).build()
                                        : ScheduleConfig.builder().fixedRate(DELAY_MS).build());
        var oldKey = quartz.getTriggersOfJob(oldTask.getJobKey()).get(0).getKey();
        var controller =
                QuartzAgentScheduler.builder()
                        .scheduler(quartz)
                        .schedulerId("replacement-" + UUID.randomUUID())
                        .autoStart(false)
                        .build();
        try {
            assertTrue(controller.cancel(TASK));
            assertNull(scheduler.getScheduledAgent(TASK));
            var runs = new AtomicInteger();
            var replacement =
                    controller.schedule(
                            config(new StubModelConfig(runs::incrementAndGet), "replacement"),
                            newFixedDelay
                                    ? ScheduleConfig.builder().fixedDelay(DELAY_MS).build()
                                    : ScheduleConfig.builder().fixedRate(DELAY_MS).build());
            var key = quartz.getTriggersOfJob(oldTask.getJobKey()).get(0).getKey();
            assertNotEquals(oldKey.getGroup(), key.getGroup());
            assertEquals(replacement.getId(), scheduler.getScheduledAgent(TASK).getId());
            assertEquals(List.of(replacement), scheduler.getAllScheduleAgentTasks());
            assertEquals(TriggerState.NORMAL, scheduler.getStatus(TASK));
            assertTrue(scheduler.pause(TASK));
            assertEquals(TriggerState.PAUSED, quartz.getTriggerState(key));
            assertEquals(TriggerState.PAUSED, scheduler.getStatus(TASK));
            assertTrue(scheduler.resume(TASK));
            assertEquals(TriggerState.NORMAL, quartz.getTriggerState(key));
            assertEquals(TriggerState.NORMAL, scheduler.getStatus(TASK));
            assertFalse(quartz.getPausedTriggerGroups().contains(oldKey.getGroup()));
            assertEquals(replacement.getId(), scheduler.getScheduledAgent(TASK).getId());
            assertSame(replacement, controller.getScheduledAgent(TASK));
            scheduler.rescheduleNextFixedDelay(oldTask, oldKey, DELAY_MS);
            assertEquals(
                    List.of(key),
                    quartz.getTriggersOfJob(oldTask.getJobKey()).stream()
                            .map(trigger -> trigger.getKey())
                            .toList());
            oldTask.cancel();
            assertNull(scheduler.getLocalTask(TASK));
            assertTrue(quartz.checkExists(key));
            quartz.start();
            var first = nextOutcome();
            assertEquals(key, first.trigger());
            assertNull(first.error());
            assertNull(nextOutcome().error());
            assertTrue(runs.get() > 0);
            assertTrue(scheduler.pause(TASK));
            assertTrue(scheduler.cancel(TASK));
            assertFalse(quartz.checkExists(oldTask.getJobKey()));
            assertFalse(quartz.getPausedTriggerGroups().contains(key.getGroup()));
            assertFalse(scheduler.cancel(TASK));
        } finally {
            controller.cancel(TASK);
            controller.shutdown(false);
        }
    }

    @Test
    void ownerCanRescheduleAfterAnotherControllerDeletesItsJob() throws Exception {
        var oldTask = scheduleFixedDelay(new StubModelConfig(), "old");
        var controller =
                QuartzAgentScheduler.builder()
                        .scheduler(quartz)
                        .schedulerId("replacement-" + UUID.randomUUID())
                        .autoStart(false)
                        .build();
        try {
            assertTrue(controller.cancel(TASK));
            var replacement = scheduleFixedDelay(new StubModelConfig(), "replacement");
            assertNotSame(oldTask, replacement);
            assertTrue(quartz.checkExists(replacement.getJobKey()));
            assertEquals(
                    replacement.getId(),
                    quartz.getJobDetail(replacement.getJobKey())
                            .getJobDataMap()
                            .getString("registrationId"));
            quartz.start();
            assertNull(nextOutcome().error());
        } finally {
            scheduler.cancel(TASK);
            controller.shutdown(false);
        }
    }

    @Test
    void cancellingLocalManualHandlePreservesOtherControllersScheduledJob() throws Exception {
        var manual =
                scheduler.schedule(
                        config(new StubModelConfig(), "manual"), ScheduleConfig.builder().build());
        var controller = newController(quartz);
        try {
            var scheduled =
                    controller.schedule(
                            config(new StubModelConfig(), "scheduled"),
                            ScheduleConfig.builder().fixedRate(DELAY_MS).build());
            var key = JobKey.jobKey(TASK, "agentscope-quartz");
            var trigger = quartz.getTriggersOfJob(key).get(0).getKey();

            manual.cancel();
            assertNull(scheduler.getLocalTask(TASK));
            assertTrue(quartz.checkExists(trigger));
            assertEquals(scheduled.getId(), scheduler.getScheduledAgent(TASK).getId());

            assertTrue(scheduler.cancel(TASK));
            assertFalse(quartz.checkExists(key));
        } finally {
            controller.shutdown(false);
        }
    }

    @Test
    void triggerCollisionLeavesNoDurableJobAndAllowsRetry() throws Exception {
        var key = JobKey.jobKey(TASK, "agentscope-quartz");
        var other = JobBuilder.newJob(AgentQuartzJob.class).storeDurably().build();
        var trigger = TriggerBuilder.newTrigger().withIdentity(TASK, key.getGroup()).build();
        quartz.scheduleJob(other, trigger);
        var recurring = ScheduleConfig.builder().fixedRate(DELAY_MS).build();
        assertThrows(
                RuntimeException.class,
                () -> scheduler.schedule(config(new StubModelConfig(), "collision"), recurring));
        assertFalse(quartz.checkExists(key), "rejected trigger must not leave a durable job");
        assertNull(scheduler.getLocalTask(TASK));
        assertEquals(other.getKey(), quartz.getTrigger(trigger.getKey()).getJobKey());
        assertTrue(quartz.unscheduleJob(trigger.getKey()));
        var retry = scheduler.schedule(config(new StubModelConfig(), "retry"), recurring);
        assertSame(retry, scheduler.getScheduledAgent(TASK));
    }

    @Test
    void restoredHandleDoesNotEvictUnrelatedManualRegistration() throws Exception {
        var key = JobKey.jobKey(TASK, "agentscope-quartz");
        quartz.addJob(
                JobBuilder.newJob(AgentQuartzJob.class)
                        .withIdentity(key)
                        .storeDurably()
                        .usingJobData("registrationId", "restored")
                        .build(),
                false);
        var restored = scheduler.getScheduledAgent(TASK);
        var manual =
                scheduler.schedule(
                        config(new StubModelConfig(), "manual"), ScheduleConfig.builder().build());
        restored.cancel();
        assertFalse(quartz.checkExists(key));
        assertSame(manual, scheduler.getScheduledAgent(TASK));
    }

    @Test
    void oldHandleClearsOnlyItsStaleRuntimeAfterExternalReplacement() throws Exception {
        var old = scheduleFixedDelay(new StubModelConfig(), "old");
        assertTrue(quartz.deleteJob(old.getJobKey()));
        var peer = newController(quartz);
        try {
            var next =
                    peer.schedule(
                            config(new StubModelConfig(), "new"),
                            ScheduleConfig.builder().fixedDelay(DELAY_MS).build());
            assertSame(old, scheduler.getLocalTask(TASK));
            old.cancel();
            assertNull(scheduler.getLocalTask(TASK));
            assertSame(next, scheduler.getScheduledAgent(TASK));
        } finally {
            peer.shutdown(false);
        }
    }

    @Test
    void legacyHandleCannotAuthorizeDeletingAnUnidentifiedGeneration() throws Exception {
        var key = JobKey.jobKey(TASK, "agentscope-quartz");
        quartz.addJob(
                JobBuilder.newJob(AgentQuartzJob.class).withIdentity(key).storeDurably().build(),
                false);
        var handle = scheduler.getScheduledAgent(TASK);
        assertTrue(quartz.deleteJob(key));
        quartz.addJob(
                JobBuilder.newJob(AgentQuartzJob.class).withIdentity(key).storeDurably().build(),
                false);
        handle.cancel();
        assertTrue(quartz.checkExists(key));
        assertTrue(scheduler.cancel(TASK));
    }

    @Test
    void restoredHandleCancelsOnlyItsStoredRegistration() throws Exception {
        var key = JobKey.jobKey(TASK, "agentscope-quartz");
        quartz.addJob(
                JobBuilder.newJob(AgentQuartzJob.class)
                        .withIdentity(key)
                        .storeDurably()
                        .usingJobData("registrationId", "persisted")
                        .build(),
                false);
        var restored = scheduler.getScheduledAgent(TASK);
        assertEquals("persisted", restored.getId());
        restored.cancel();
        assertFalse(quartz.checkExists(key));

        var replacement = scheduleFixedDelay(new StubModelConfig(), "replacement");
        restored.cancel();
        assertSame(replacement, scheduler.getScheduledAgent(TASK));
    }

    @Test
    void handleRemainsExecutableWhenDeleteFailsAndReadbackIsUnavailable() throws Exception {
        var facade = mock(Scheduler.class, delegatesTo(quartz));
        var owner = newController(facade);
        try {
            var task =
                    (QuartzScheduleAgentTask)
                            owner.schedule(
                                    config(new StubModelConfig(), "original"),
                                    ScheduleConfig.builder().fixedDelay(DELAY_MS).build());
            var key = task.getJobKey();
            var stored = quartz.getJobDetail(key);
            doReturn(stored)
                    .doThrow(new SchedulerException("readback failed"))
                    .doReturn(stored)
                    .when(facade)
                    .getJobDetail(key);
            doThrow(new SchedulerException("delete failed"))
                    .doReturn(false)
                    .doAnswer(call -> quartz.deleteJob(key))
                    .when(facade)
                    .deleteJob(key);
            for (int attempt = 0; attempt < 2; attempt++) {
                assertThrows(IllegalStateException.class, task::cancel);
                assertFalse(task.isCancelled());
                assertSame(task, owner.getScheduledAgent(TASK));
                assertNotNull(task.run().block());
            }
            task.cancel();
            assertTrue(task.isCancelled());
            assertFalse(quartz.checkExists(key));
            assertThrows(IllegalStateException.class, task::run);
        } finally {
            owner.shutdown(false);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deleteFailureAfterCommitRetiresOnlyOriginalRegistration(boolean replace) throws Exception {
        var task = scheduleFixedDelay(new StubModelConfig(), "original");
        var key = task.getJobKey();
        assertTrue(scheduler.pause(TASK));
        var facade = mock(Scheduler.class, delegatesTo(quartz));
        var controller = newController(facade);
        var error = new AssertionError("listener failed after delete");
        quartz.getListenerManager()
                .addSchedulerListener(
                        new SchedulerListenerSupport() {
                            @Override
                            public void jobDeleted(JobKey deleted) {
                                assertEquals(key, deleted);
                                if (replace) {
                                    scheduleFixedDelay(new StubModelConfig(), "replacement");
                                    assertTrue(scheduler.pause(TASK));
                                }
                                throw error;
                            }
                        });
        try {
            assertSame(
                    error,
                    assertThrows(
                            AssertionError.class,
                            () -> {
                                if (replace) controller.cancel(TASK);
                                else task.cancel();
                            }));
            assertTrue(task.isCancelled());
            assertFalse(quartz.getPausedTriggerGroups().contains(task.fixedDelayGroup()));
            task.cancel();
            if (replace) {
                var replacement = scheduler.getLocalTask(TASK);
                assertNotEquals(task.getId(), replacement.getId());
                assertFalse(replacement.isCancelled());
                assertEquals(TriggerState.PAUSED, scheduler.getStatus(TASK));
            } else {
                assertNull(scheduler.getLocalTask(TASK));
                assertFalse(quartz.checkExists(key));
            }
        } finally {
            controller.shutdown(false);
        }
    }

    @Test
    void overlappingMutationIsRejectedUntilPausedGroupCleanupFinishes() throws Exception {
        var oldTask = scheduleFixedDelay(new StubModelConfig(), "old");
        var jobKey = oldTask.getJobKey();
        assertTrue(scheduler.pause(TASK));

        var detailRead = new CountDownLatch(1);
        var allowDelete = new CountDownLatch(1);
        var shared = blockFirstDetailRead(jobKey, detailRead, allowDelete);
        var canceller = newController(shared);
        var replacer = newController(shared);
        var cancel = new FutureTask<>(() -> canceller.cancel(TASK));
        try {
            new Thread(cancel).start();
            assertTrue(detailRead.await(5, TimeUnit.SECONDS));
            assertFalse(replacer.cancel(TASK));
            var config = config(new StubModelConfig(), "replacement");
            var schedule = ScheduleConfig.builder().fixedDelay(DELAY_MS).build();
            assertThrows(IllegalStateException.class, () -> replacer.schedule(config, schedule));
            allowDelete.countDown();
            assertTrue(cancel.get(5, TimeUnit.SECONDS));
            assertFalse(quartz.getPausedTriggerGroups().contains(oldTask.fixedDelayGroup()));
            assertSame(replacer.schedule(config, schedule), replacer.getScheduledAgent(TASK));
        } finally {
            allowDelete.countDown();
            replacer.cancel(TASK);
            replacer.shutdown(false);
            canceller.shutdown(false);
        }
    }

    @Test
    void missingJobCancelReleasesNameForRetry() throws Exception {
        var key = JobKey.jobKey(TASK, "agentscope-quartz");
        var read = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var controller = newController(blockFirstDetailRead(key, read, release));
        var cancel = new FutureTask<>(() -> controller.cancel(TASK));
        try {
            new Thread(cancel).start();
            assertTrue(read.await(5, TimeUnit.SECONDS));
            var config = config(new StubModelConfig(), "retry");
            var schedule = ScheduleConfig.builder().fixedDelay(DELAY_MS).build();
            assertThrows(IllegalStateException.class, () -> controller.schedule(config, schedule));
            release.countDown();
            assertFalse(cancel.get(5, TimeUnit.SECONDS));
            var task = controller.schedule(config, schedule);
            quartz.start();
            assertNull(nextOutcome().error());
            assertSame(task, controller.getScheduledAgent(TASK));
        } finally {
            release.countDown();
            controller.shutdown(false);
        }
    }

    @Test
    void separateFacadesCannotCompareAndDeleteAtomically() throws Exception {
        var jobKey = JobKey.jobKey(TASK, "agentscope-quartz");
        var detailRead = new CountDownLatch(1);
        var allowDelete = new CountDownLatch(1);
        quartz.addJob(
                JobBuilder.newJob(AgentQuartzJob.class)
                        .withIdentity(jobKey)
                        .storeDurably()
                        .usingJobData("registrationId", "persisted")
                        .build(),
                false);
        var facade = mock(Scheduler.class, delegatesTo(quartz));
        var controller = newController(facade);
        var handle = controller.getScheduledAgent(TASK);
        blockFirstDetailRead(facade, jobKey, detailRead, allowDelete);
        var cancel = new FutureTask<>(handle::cancel, null);
        try {
            new Thread(cancel).start();
            assertTrue(detailRead.await(5, TimeUnit.SECONDS));
            assertTrue(scheduler.cancel(TASK));
            scheduleFixedDelay(new StubModelConfig(), "new registration");
            assertTrue(quartz.checkExists(jobKey));
            allowDelete.countDown();
            cancel.get(5, TimeUnit.SECONDS);
            assertFalse(
                    quartz.checkExists(jobKey),
                    "Quartz deleteJob accepts a key, not an expected generation");
        } finally {
            allowDelete.countDown();
            controller.shutdown(false);
        }
    }

    private Scheduler blockFirstDetailRead(
            JobKey jobKey, CountDownLatch detailRead, CountDownLatch allowDelete) throws Exception {
        // Coordinate just the interleaving; all JobDetail, trigger and pause state is real Quartz.
        var shared = mock(Scheduler.class, delegatesTo(quartz));
        blockFirstDetailRead(shared, jobKey, detailRead, allowDelete);
        return shared;
    }

    private void blockFirstDetailRead(
            Scheduler shared, JobKey jobKey, CountDownLatch detailRead, CountDownLatch allowDelete)
            throws Exception {
        doAnswer(
                        call -> {
                            var detail = quartz.getJobDetail(jobKey);
                            if (detailRead.getCount() != 0) {
                                detailRead.countDown();
                                assertTrue(allowDelete.await(10, TimeUnit.SECONDS));
                            }
                            return detail;
                        })
                .when(shared)
                .getJobDetail(jobKey);
    }

    private QuartzAgentScheduler newController(Scheduler shared) {
        return QuartzAgentScheduler.builder()
                .scheduler(shared)
                .schedulerId("controller-" + UUID.randomUUID())
                .autoStart(false)
                .build();
    }

    @Test
    void failedRunWhilePausedContinuesOnlyAfterResume() throws Exception {
        var model = new BlockedFailure();
        var task = scheduleFixedDelay(model.config(), "test");
        // A controller for the same Quartz store has no copy of the runtime task.
        var controller =
                QuartzAgentScheduler.builder()
                        .scheduler(quartz)
                        .schedulerId("controller-" + UUID.randomUUID())
                        .autoStart(false)
                        .build();
        try {
            quartz.start();
            assertTrue(model.started.await(5, TimeUnit.SECONDS));
            assertTrue(controller.pause(TASK));
            model.finish.countDown();
            assertNotNull(nextOutcome().error());
            assertEquals(TriggerState.PAUSED, controller.getStatus(TASK));
            assertNull(outcomes.poll(DELAY_MS * 2, TimeUnit.MILLISECONDS));

            assertTrue(controller.resume(TASK));
            assertNull(nextOutcome().error());
        } finally {
            model.finish.countDown();
            task.cancel();
            controller.shutdown(false);
        }
    }

    @Test
    void invalidAgentConfigurationDoesNotKeepFiring() throws Exception {
        // A missing runtime model fails during construction; an empty prompt is valid.
        var task = scheduleFixedDelay(mock(ModelConfig.class), "test");
        try {
            quartz.start();
            var failure = nextOutcome().error();
            assertNotNull(failure);
            assertEquals(
                    "Model cannot be null.",
                    assertInstanceOf(IllegalArgumentException.class, failure.getCause())
                            .getMessage());
            assertNull(outcomes.poll(DELAY_MS * 2, TimeUnit.MILLISECONDS));
        } finally {
            task.cancel();
        }
    }

    @Test
    void agentBuilderFailurePreservesOriginalCauseAndDoesNotKeepFiring() throws Exception {
        var failure = new IllegalStateException("Cannot install hook tools");
        var hook =
                new Hook() {
                    @Override
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        return Mono.just(event);
                    }

                    @Override
                    public List<Object> tools() {
                        throw failure;
                    }
                };
        var config =
                RuntimeAgentConfig.builder()
                        .name(TASK)
                        .modelConfig(new StubModelConfig())
                        .sysPrompt("test")
                        .hooks(List.of(hook))
                        .build();
        var task =
                scheduler.schedule(config, ScheduleConfig.builder().fixedDelay(DELAY_MS).build());
        try {
            // Calling block here allows this check to run with eager or deferred construction.
            assertSame(
                    failure, assertThrows(IllegalStateException.class, () -> task.run().block()));
            quartz.start();
            assertSame(failure, nextOutcome().error().getCause());
            assertNull(outcomes.poll(DELAY_MS * 2, TimeUnit.MILLISECONDS));
        } finally {
            task.cancel();
        }
    }

    @Test
    void slowCompletionListenerCannotConsumeTheSuccessorsTrigger() throws Exception {
        var completing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var completions = new AtomicInteger();
        quartz.getListenerManager()
                .addJobListener(
                        new JobListenerSupport() {
                            @Override
                            public String getName() {
                                return "slow-completion";
                            }

                            @Override
                            public void jobWasExecuted(
                                    JobExecutionContext context, JobExecutionException error) {
                                if (completions.incrementAndGet() == 1) {
                                    completing.countDown();
                                    awaitRelease(release);
                                }
                            }
                        });
        var task = scheduleFixedDelay(new StubModelConfig(), "test");
        try {
            quartz.start();
            var first = nextOutcome();
            assertNull(first.error());
            assertTrue(completing.await(5, TimeUnit.SECONDS));
            var second = nextOutcome();
            assertNull(second.error());
            assertNotEquals(first.trigger(), second.trigger());
            release.countDown();
            assertNull(nextOutcome().error());
        } finally {
            release.countDown();
            task.cancel();
        }
    }

    private QuartzScheduleAgentTask scheduleFixedDelay(ModelConfig model, String prompt) {
        return (QuartzScheduleAgentTask)
                scheduler.schedule(
                        config(model, prompt),
                        ScheduleConfig.builder().fixedDelay(DELAY_MS).build());
    }

    private RuntimeAgentConfig config(ModelConfig model, String prompt) {
        return RuntimeAgentConfig.builder().name(TASK).modelConfig(model).sysPrompt(prompt).build();
    }

    private Outcome nextOutcome() throws InterruptedException {
        // Allow for contended CI runners where the Quartz scheduler starts slowly.
        var outcome = outcomes.poll(15, TimeUnit.SECONDS);
        assertNotNull(outcome, "expected another Quartz firing");
        return outcome;
    }

    private record Outcome(
            String fireId, TriggerKey trigger, int refireCount, JobExecutionException error) {}

    private static void awaitRelease(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "test did not release the first run");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static final class BlockedFailure {
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch finish = new CountDownLatch(1);
        private final AtomicInteger attempts = new AtomicInteger();

        private StubModelConfig config() {
            return new StubModelConfig(
                    () -> {
                        if (attempts.incrementAndGet() != 1) {
                            return;
                        }
                        started.countDown();
                        awaitRelease(finish);
                        throw new IllegalStateException("Model unavailable");
                    });
        }
    }
}
