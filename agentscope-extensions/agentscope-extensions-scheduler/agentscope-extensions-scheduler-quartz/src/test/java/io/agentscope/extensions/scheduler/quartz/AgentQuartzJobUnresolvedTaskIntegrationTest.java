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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.Trigger;
import org.quartz.TriggerBuilder;
import org.quartz.impl.StdSchedulerFactory;
import org.quartz.impl.matchers.KeyMatcher;
import org.quartz.listeners.JobListenerSupport;

/**
 * Verifies that Quartz observes a failed run, not a successful one, when a trigger fires in a JVM
 * that cannot resolve the job's scheduler.
 *
 * <p>This mirrors a persistent job store after a restart: the job and trigger survive and fire on
 * time, but the agent task only existed in the memory of the process that scheduled it.
 */
@Timeout(30)
class AgentQuartzJobUnresolvedTaskIntegrationTest {

    private Scheduler quartz;

    @BeforeEach
    void setUp() throws SchedulerException {
        Properties properties = new Properties();
        // A uniquely named instance keeps this test off the JVM-wide default scheduler
        properties.setProperty(
                "org.quartz.scheduler.instanceName", "unresolved-task-" + UUID.randomUUID());
        properties.setProperty("org.quartz.threadPool.threadCount", "1");
        quartz = new StdSchedulerFactory(properties).getScheduler();
    }

    @AfterEach
    void tearDown() throws SchedulerException {
        quartz.shutdown(true);
    }

    @Test
    void jobFiredWithoutRegisteredSchedulerIsReportedAsFailure() throws Exception {
        String schedulerId = "scheduler-of-previous-process-" + UUID.randomUUID();
        String taskName = "DailyReportAgent";
        JobKey jobKey = new JobKey(taskName, "agentscope-quartz");
        JobDetail job =
                JobBuilder.newJob(AgentQuartzJob.class)
                        .withIdentity(jobKey)
                        .storeDurably(true)
                        .usingJobData("schedulerId", schedulerId)
                        .usingJobData("taskName", taskName)
                        .usingJobData("inputMsg", "secret-input-payload")
                        .build();
        Trigger trigger =
                TriggerBuilder.newTrigger()
                        .withIdentity(taskName, "agentscope-quartz")
                        .forJob(jobKey)
                        .startNow()
                        .build();

        CompletableFuture<JobExecutionException> outcome = new CompletableFuture<>();
        quartz.getListenerManager()
                .addJobListener(
                        new JobListenerSupport() {
                            @Override
                            public String getName() {
                                return "unresolved-task-outcome";
                            }

                            @Override
                            public void jobWasExecuted(
                                    JobExecutionContext context,
                                    JobExecutionException jobException) {
                                outcome.complete(jobException);
                            }
                        },
                        KeyMatcher.keyEquals(jobKey));
        quartz.scheduleJob(job, trigger);
        quartz.start();

        JobExecutionException failure = outcome.get(10, TimeUnit.SECONDS);

        assertNotNull(failure, "An agent task that never ran must not be recorded as successful");
        String message = failure.getMessage();
        assertTrue(message.contains("schedulerId=" + schedulerId), message);
        assertTrue(message.contains("taskName=" + taskName), message);
        assertFalse(message.contains("secret-input-payload"), message);
        assertFalse(failure.refireImmediately());
        assertFalse(failure.unscheduleFiringTrigger());
        assertFalse(failure.unscheduleAllTriggers());
    }
}
