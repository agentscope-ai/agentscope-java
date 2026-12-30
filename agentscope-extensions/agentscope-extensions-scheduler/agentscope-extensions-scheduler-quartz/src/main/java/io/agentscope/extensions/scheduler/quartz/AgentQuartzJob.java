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

import io.agentscope.core.message.Msg;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.scheduler.config.ScheduleMode;
import java.util.concurrent.atomic.AtomicBoolean;
import org.quartz.InterruptableJob;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.quartz.JobKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Quartz Job implementation that executes an AgentScope agent task.
 *
 * <p>This job retrieves the corresponding {@link QuartzAgentScheduler} and
 * {@link QuartzScheduleAgentTask} using job data, and then executes the agent's run logic.
 * It also handles the rescheduling for {@code FIXED_DELAY} tasks.
 */
public class AgentQuartzJob implements InterruptableJob {

    private static final Logger logger = LoggerFactory.getLogger(AgentQuartzJob.class);

    private volatile boolean interrupted;

    /**
     * Executes the agent task.
     *
     * @param context The Quartz JobExecutionContext
     * @throws JobExecutionException if the scheduler or task of this job cannot be resolved in the
     *     current JVM, or if the job execution fails
     */
    @Override
    public void execute(JobExecutionContext context) throws JobExecutionException {
        if (interrupted) {
            return;
        }
        String schedulerId = context.getJobDetail().getJobDataMap().getString("schedulerId");
        if (schedulerId == null || schedulerId.trim().isEmpty()) {
            schedulerId = "default-scheduler";
        }
        String taskName = context.getJobDetail().getJobDataMap().getString("taskName");
        QuartzAgentScheduler scheduler = QuartzAgentSchedulerRegistry.get(schedulerId);
        if (scheduler == null) {
            throw unresolvedTask(
                    context, schedulerId, taskName, "its scheduler is not registered in this JVM");
        }
        QuartzScheduleAgentTask task = scheduler.getLocalTask(taskName);
        if (task == null) {
            throw unresolvedTask(
                    context,
                    schedulerId,
                    taskName,
                    "its task is not registered with the scheduler");
        }
        String triggerGroup =
                context.getJobDetail().getJobDataMap().getString("fixedDelayTriggerGroup");
        // A queued firing can outlive its registration, even when the trigger key is reused.
        String registrationId = context.getJobDetail().getJobDataMap().getString("registrationId");
        if (!task.matchesRegistration(triggerGroup) || !task.getId().equals(registrationId)) {
            return;
        }

        Msg inputMsg = null;
        String msgJson = context.getJobDetail().getJobDataMap().getString("inputMsg");

        if (msgJson != null && !msgJson.trim().isEmpty()) {
            try {
                inputMsg = JsonUtils.getJsonCodec().fromJson(msgJson, Msg.class);
            } catch (Exception ex) {
                logger.error(
                        "Failed to deserialize inputMsg. schedulerId={}, taskName={}, jobKey={},"
                                + " triggerKey={}, msgLen={}",
                        schedulerId,
                        taskName,
                        context.getJobDetail().getKey(),
                        context.getTrigger().getKey(),
                        msgJson.length(),
                        ex);

                JobExecutionException jee =
                        new JobExecutionException(
                                "Invalid inputMsg JSON for scheduled task: " + taskName, ex, false);
                jee.setUnscheduleFiringTrigger(true);
                throw jee;
            }
        }

        var agentCreated = new AtomicBoolean();
        Runnable markAgentCreated = () -> agentCreated.set(true);
        JobExecutionException executionFailure = null;
        try {
            // Quartz jobs run synchronously on a dedicated thread pool.
            if (inputMsg == null) {
                task.runForQuartz(markAgentCreated).block();
            } else {
                task.runForQuartz(markAgentCreated, inputMsg).block();
            }
        } catch (Exception e) {
            executionFailure = executionFailed(taskName, e);
        }

        try {
            // A fixed-delay trigger fires once. A run that reached execution still needs a
            // successor even if it failed, unless the task was stopped.
            if (agentCreated.get()
                    && !interrupted
                    && !Thread.currentThread().isInterrupted()
                    && !task.isCancelled()
                    && task.getScheduleConfig().getScheduleMode() == ScheduleMode.FIXED_DELAY) {
                long delay = context.getJobDetail().getJobDataMap().getLongValue("fixedDelay");
                scheduler.rescheduleNextFixedDelay(task, context.getTrigger().getKey(), delay);
            }
        } catch (RuntimeException e) {
            if (executionFailure == null) {
                throw new JobExecutionException(e);
            }
            executionFailure.addSuppressed(e);
        }
        if (executionFailure != null) {
            throw executionFailure;
        }
    }

    private static JobExecutionException executionFailed(String taskName, Exception cause) {
        logger.error("Error executing scheduled agent task: {}", taskName, cause);
        return new JobExecutionException(cause);
    }

    /**
     * Builds the failure reported when a trigger fires but this JVM cannot resolve its agent task.
     *
     * <p>Agent tasks live in the memory of the process that scheduled them, while Quartz persists
     * only the job and its triggers. With a persistent job store, a trigger can therefore fire
     * after a restart before the scheduler or task is registered again. Reporting a failure keeps
     * Quartz and its listeners from recording a run that never happened as successful. The trigger
     * is neither refired immediately nor unscheduled, and the message carries identifiers only,
     * never the input message.
     */
    private static JobExecutionException unresolvedTask(
            JobExecutionContext context, String schedulerId, String taskName, String reason) {
        JobKey jobKey = context.getJobDetail().getKey();
        logger.error(
                "Scheduled agent task was not executed because {}. schedulerId={}, taskName={},"
                        + " jobKey={}",
                reason,
                schedulerId,
                taskName,
                jobKey);
        return new JobExecutionException(
                "Scheduled agent task was not executed because "
                        + reason
                        + " (schedulerId="
                        + schedulerId
                        + ", taskName="
                        + taskName
                        + ", jobKey="
                        + jobKey
                        + ")",
                false);
    }

    /**
     * Interrupts the currently running job.
     */
    @Override
    public void interrupt() {
        interrupted = true;
    }
}
