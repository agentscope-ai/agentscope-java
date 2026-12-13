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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.extensions.scheduler.ScheduleAgentTask;
import io.agentscope.extensions.scheduler.config.RuntimeAgentConfig;
import io.agentscope.extensions.scheduler.config.ScheduleConfig;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.quartz.CronTrigger;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.Scheduler;
import org.quartz.Trigger.TriggerState;
import org.quartz.TriggerKey;
import org.quartz.impl.StdSchedulerFactory;
import org.quartz.listeners.JobListenerSupport;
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
        ScheduleAgentTask task = scheduleFixedDelay(new StubModelConfig(), "test");
        try {
            quartz.start();
            assertNull(nextOutcome().error());
            assertNull(nextOutcome().error());
        } finally {
            task.cancel();
        }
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
        var task = scheduleFixedDelay(new StubModelConfig(), "");
        try {
            quartz.start();
            assertInstanceOf(IllegalArgumentException.class, nextOutcome().error().getCause());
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

    private QuartzScheduleAgentTask scheduleFixedDelay(StubModelConfig model, String prompt) {
        return (QuartzScheduleAgentTask)
                scheduler.schedule(
                        config(model, prompt),
                        ScheduleConfig.builder().fixedDelay(DELAY_MS).build());
    }

    private RuntimeAgentConfig config(StubModelConfig model, String prompt) {
        return RuntimeAgentConfig.builder().name(TASK).modelConfig(model).sysPrompt(prompt).build();
    }

    private Outcome nextOutcome() throws InterruptedException {
        var outcome = outcomes.poll(5, TimeUnit.SECONDS);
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
