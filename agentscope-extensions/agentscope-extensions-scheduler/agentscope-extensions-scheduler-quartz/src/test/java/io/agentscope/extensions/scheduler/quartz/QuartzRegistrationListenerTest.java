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

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.extensions.scheduler.ScheduleAgentTask;
import io.agentscope.extensions.scheduler.config.RuntimeAgentConfig;
import io.agentscope.extensions.scheduler.config.ScheduleConfig;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.Trigger.TriggerState;
import org.quartz.impl.SchedulerRepository;
import org.quartz.impl.StdSchedulerFactory;
import org.quartz.listeners.SchedulerListenerSupport;

@Timeout(30)
class QuartzRegistrationListenerTest {

    private static final String NAME = "registering";
    private static final ScheduleConfig SCHEDULE =
            ScheduleConfig.builder().fixedDelay(60_000L).build();

    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final ExecutorService caller = Executors.newSingleThreadExecutor();
    private Scheduler quartz;
    private QuartzAgentScheduler owner;
    private QuartzAgentScheduler peer;

    @BeforeEach
    void setUp() throws Exception {
        Properties props = new Properties();
        props.setProperty("org.quartz.scheduler.instanceName", "listener-" + UUID.randomUUID());
        props.setProperty("org.quartz.threadPool.threadCount", "2");
        quartz = new StdSchedulerFactory(props).getScheduler();
        owner = QuartzAgentScheduler.builder().scheduler(quartz).autoStart(false).build();
        peer =
                QuartzAgentScheduler.builder()
                        .scheduler(quartz)
                        .schedulerId(UUID.randomUUID().toString())
                        .autoStart(false)
                        .build();
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        caller.shutdownNow();
        peer.shutdown(false);
        owner.shutdown(false);
    }

    private RuntimeAgentConfig config(String name, StubModelConfig model) {
        return RuntimeAgentConfig.builder().name(name).modelConfig(model).sysPrompt("test").build();
    }

    // The test thread performs its operation while Quartz is inside a synchronous callback on
    // the caller thread. The deadline only breaks a lock cycle; no sleep determines ordering.
    private void holdListener() {
        entered.countDown();
        try {
            assertTrue(release.await(15, SECONDS), "controller call blocked on Quartz listener");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private Future<ScheduleAgentTask> registerInListener(StubModelConfig model) throws Exception {
        quartz.getListenerManager()
                .addSchedulerListener(
                        new SchedulerListenerSupport() {
                            @Override
                            public void jobAdded(JobDetail detail) {
                                if (NAME.equals(detail.getKey().getName())) {
                                    holdListener();
                                }
                            }
                        });
        var result = caller.submit(() -> owner.schedule(config(NAME, model), SCHEDULE));
        assertTrue(entered.await(5, SECONDS), "expected jobAdded");
        return result;
    }

    @Test
    void duplicateDefaultIdDoesNotStartQuartzOrDisplacePendingOwner() throws Exception {
        var registration = registerInListener(new StubModelConfig());
        try {
            assertThrows(
                    IllegalStateException.class,
                    () -> QuartzAgentScheduler.builder().scheduler(quartz).build());
            var schedulers = List.copyOf(SchedulerRepository.getInstance().lookupAll());
            assertThrows(IllegalStateException.class, () -> QuartzAgentScheduler.builder().build());
            assertEquals(schedulers, List.copyOf(SchedulerRepository.getInstance().lookupAll()));
            assertFalse(quartz.isStarted());
            assertSame(owner, QuartzAgentSchedulerRegistry.get("default-scheduler"));
            assertNull(peer.getScheduledAgent(NAME));
            assertTrue(peer.getAllScheduleAgentTasks().isEmpty());
            assertNull(peer.getStatus(NAME));
        } finally {
            release.countDown();
        }
        assertSame(registration.get(5, SECONDS), peer.getScheduledAgent(NAME));
    }

    @Test
    void jobAddedErrorAfterCommitPreservesTheExecutableRegistration() throws Exception {
        var error = new AssertionError("jobAdded failed after commit");
        quartz.getListenerManager()
                .addSchedulerListener(
                        new SchedulerListenerSupport() {
                            @Override
                            public void jobAdded(JobDetail detail) {
                                throw error;
                            }
                        });
        var ran = new CountDownLatch(1);
        var config = config(NAME, new StubModelConfig(ran::countDown));
        assertSame(
                error, assertThrows(AssertionError.class, () -> owner.schedule(config, SCHEDULE)));
        var stored = quartz.getJobDetail(JobKey.jobKey(NAME, "agentscope-quartz"));
        var task = owner.schedule(config, SCHEDULE);
        assertEquals(stored.getJobDataMap().getString("registrationId"), task.getId());
        assertSame(task, peer.getScheduledAgent(NAME));
        assertEquals(1, quartz.getTriggersOfJob(stored.getKey()).size());
        quartz.start();
        assertTrue(ran.await(10, SECONDS));
    }

    @Test
    void failureAfterReplacementLeavesTheOtherRegistrationUntouched() throws Exception {
        var error = new AssertionError("listener replaced the stored job");
        quartz.getListenerManager()
                .addSchedulerListener(
                        new SchedulerListenerSupport() {
                            @Override
                            public void jobAdded(JobDetail detail) {
                                if ("replacement"
                                        .equals(detail.getJobDataMap().getString("registrationId")))
                                    return;
                                var replacement =
                                        detail.getJobBuilder()
                                                .usingJobData("registrationId", "replacement")
                                                .build();
                                try {
                                    quartz.addJob(replacement, true);
                                } catch (SchedulerException e) {
                                    throw new AssertionError(e);
                                }
                                throw error;
                            }
                        });
        var config = config(NAME, new StubModelConfig());
        assertSame(
                error, assertThrows(AssertionError.class, () -> owner.schedule(config, SCHEDULE)));
        assertNull(owner.getLocalTask(NAME));
        assertEquals("replacement", peer.getScheduledAgent(NAME).getId());
        assertEquals(TriggerState.NORMAL, peer.getStatus(NAME));
    }

    @Test
    void pendingJobCanExecuteButIsNotPublicUntilJobAddedReturns() throws Exception {
        var ran = new CountDownLatch(1);
        var registration = registerInListener(new StubModelConfig(ran::countDown));
        try {
            quartz.start();
            assertTrue(ran.await(10, SECONDS), "first firing needs the pending runtime config");
            for (var controller : List.of(owner, peer)) {
                assertNull(controller.getScheduledAgent(NAME));
                assertTrue(controller.getAllScheduleAgentTasks().isEmpty());
                assertNull(controller.getStatus(NAME));
            }
        } finally {
            release.countDown();
        }
        var published = registration.get(5, SECONDS);
        assertSame(published, owner.getScheduledAgent(NAME));
        assertEquals(published.getId(), peer.getScheduledAgent(NAME).getId());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sameNameFailsFastDuringJobAdded(boolean otherController) throws Exception {
        var registration = registerInListener(new StubModelConfig());
        var controller = otherController ? peer : owner;
        try {
            assertThrows(
                    IllegalStateException.class,
                    () -> controller.schedule(config(NAME, new StubModelConfig()), SCHEDULE));
            assertFalse(controller.pause(NAME));
            assertFalse(controller.resume(NAME));
            assertFalse(controller.interrupt(NAME));
            assertFalse(controller.cancel(NAME));
        } finally {
            release.countDown();
        }
        var published = registration.get(5, SECONDS);
        assertSame(published, owner.getScheduledAgent(NAME));
        assertEquals(TriggerState.NORMAL, owner.getStatus(NAME));
    }

    @Test
    void reentrantScheduleInJobAddedCannotReturnPendingTask() throws Exception {
        var observed = new CountDownLatch(1);
        var config = config(NAME, new StubModelConfig());
        quartz.getListenerManager()
                .addSchedulerListener(
                        new SchedulerListenerSupport() {
                            @Override
                            public void jobAdded(JobDetail detail) {
                                assertThrows(
                                        IllegalStateException.class,
                                        () -> owner.schedule(config, SCHEDULE));
                                observed.countDown();
                            }
                        });
        var task = owner.schedule(config, SCHEDULE);
        assertEquals(0, observed.getCount());
        assertSame(task, owner.getScheduledAgent(NAME));
    }

    @Test
    void independentRegistrationCanCompleteDuringJobAdded() throws Exception {
        var registration = registerInListener(new StubModelConfig());
        try {
            var other = peer.schedule(config("other", new StubModelConfig()), SCHEDULE);
            assertEquals(List.of(other), peer.getAllScheduleAgentTasks());
        } finally {
            release.countDown();
        }
        assertSame(registration.get(5, SECONDS), owner.getScheduledAgent(NAME));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void independentRegistrationCanCompleteDuringControlCallback(boolean cancel) throws Exception {
        var task =
                (QuartzScheduleAgentTask)
                        owner.schedule(config(NAME, new StubModelConfig()), SCHEDULE);
        quartz.getListenerManager()
                .addSchedulerListener(
                        new SchedulerListenerSupport() {
                            @Override
                            public void jobDeleted(JobKey key) {
                                if (cancel && task.getJobKey().equals(key)) holdListener();
                            }

                            @Override
                            public void triggersPaused(String group) {
                                if (!cancel && task.fixedDelayGroup().equals(group)) holdListener();
                            }
                        });
        var control = caller.submit(() -> cancel ? owner.cancel(NAME) : owner.pause(NAME));
        try {
            assertTrue(entered.await(5, SECONDS), "expected Quartz control callback");
            var other = peer.schedule(config("other", new StubModelConfig()), SCHEDULE);
            assertSame(other, peer.getScheduledAgent("other"));
        } finally {
            release.countDown();
        }
        assertTrue(control.get(5, SECONDS));
        assertEquals(cancel ? null : TriggerState.PAUSED, owner.getStatus(NAME));
    }
}
