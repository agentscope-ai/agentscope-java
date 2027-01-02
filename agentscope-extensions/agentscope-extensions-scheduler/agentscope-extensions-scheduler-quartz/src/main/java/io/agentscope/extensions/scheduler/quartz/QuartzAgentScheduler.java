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
import io.agentscope.core.model.Model;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.scheduler.AgentScheduler;
import io.agentscope.extensions.scheduler.ScheduleAgentTask;
import io.agentscope.extensions.scheduler.config.AgentConfig;
import io.agentscope.extensions.scheduler.config.ModelConfig;
import io.agentscope.extensions.scheduler.config.RuntimeAgentConfig;
import io.agentscope.extensions.scheduler.config.ScheduleConfig;
import io.agentscope.extensions.scheduler.config.ScheduleMode;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.quartz.CronScheduleBuilder;
import org.quartz.CronTrigger;
import org.quartz.JobBuilder;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.SimpleScheduleBuilder;
import org.quartz.SimpleTrigger;
import org.quartz.Trigger;
import org.quartz.Trigger.TriggerState;
import org.quartz.TriggerBuilder;
import org.quartz.TriggerKey;
import org.quartz.impl.StdSchedulerFactory;
import org.quartz.impl.matchers.GroupMatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * AgentScheduler implementation based on Quartz Scheduler.
 *
 * <p>This scheduler integrates with Quartz to provide robust task scheduling capabilities
 * for agents within the application. It supports various scheduling modes and lifecycle management.
 *
 * <p><b>Key Features:</b>
 * <ul>
 *   <li>In-memory or persistent scheduling (configurable via Quartz properties)</li>
 *   <li>Support for cron expressions, fixed rate, and fixed delay execution</li>
 *   <li>Full lifecycle management: schedule, pause, resume, cancel</li>
 *   <li>Thread-safe task management</li>
 * </ul>
 *
 * <p><b>Prerequisites:</b>
 * <ul>
 *   <li>Quartz dependencies must be on the classpath</li>
 *   <li>Proper configuration of Quartz properties if using persistence</li>
 * </ul>
 *
 * <p><b>Usage Example:</b>
 * <pre>{@code
 * // 1. Create scheduler
 * AgentScheduler scheduler = QuartzAgentScheduler.builder()
 *     .autoStart(true)
 *     .build();
 *
 * // 2. Create agent configuration
 * AgentConfig agentConfig = AgentConfig.builder()
 *     .name("MyAgent")
 *     .description("My scheduled agent")
 *     .agentFactory(() -> ReActAgent.builder()
 *         .name("MyAgent")
 *         .model(model)
 *         .toolkit(toolkit)
 *         .build())
 *     .build();
 *
 * // 3. Configure schedule
 * ScheduleConfig scheduleConfig = ScheduleConfig.builder()
 *     .scheduleMode(ScheduleMode.CRON)
 *     .cronExpression("0 0 8 * * ?") // Run at 8:00 AM every day
 *     .build();
 *
 * // 4. Schedule the agent
 * ScheduleAgentTask task = scheduler.schedule(agentConfig, scheduleConfig);
 *
 * // 5. Manage task
 * scheduler.pause("MyAgent");
 * scheduler.resume("MyAgent");
 * scheduler.cancel("MyAgent");
 * }</pre>
 *
 * <p><b>Important Notes:</b>
 * <ul>
 *   <li>Uses a {@code QuartzAgentSchedulerRegistry} to bridge Quartz Jobs with Scheduler instances</li>
 *   <li>Supports {@code FIXED_DELAY} mode by manually rescheduling triggers after job completion</li>
 *   <li>Each scheduler instance has a unique ID to support multiple schedulers in the same JVM</li>
 * </ul>
 *
 * @see AgentScheduler
 * @see ScheduleAgentTask
 */
public class QuartzAgentScheduler implements AgentScheduler {

    private static final Logger logger = LoggerFactory.getLogger(QuartzAgentScheduler.class);

    // Shared only while operations are in flight. Distinct Scheduler facades may share a store,
    // but Quartz exposes no conditional delete for that case. Never call Quartz under this lock.
    private static final Map<Scheduler, Set<String>> RESERVATIONS = new IdentityHashMap<>();

    private final Scheduler scheduler;
    private final Map<String, QuartzScheduleAgentTask> tasks = new ConcurrentHashMap<>();
    private final QuartzAgentSchedulerRegistry.Registration registration;

    private QuartzAgentScheduler(
            Scheduler scheduler, QuartzAgentSchedulerRegistry.Registration registration) {
        if (scheduler == null) {
            throw new IllegalArgumentException("Scheduler must not be null");
        }
        this.scheduler = scheduler;
        this.registration = registration;
    }

    boolean reserve(String name) {
        synchronized (RESERVATIONS) {
            return RESERVATIONS.computeIfAbsent(scheduler, ignored -> new HashSet<>()).add(name);
        }
    }

    void release(String name) {
        synchronized (RESERVATIONS) {
            Set<String> names = RESERVATIONS.get(scheduler);
            names.remove(name);
            if (names.isEmpty()) RESERVATIONS.remove(scheduler);
        }
    }

    /**
     * Create a new Builder instance for QuartzAgentScheduler.
     *
     * @return A new Builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Schedule an agent execution based on the provided configuration with default schedule.
     *
     * @param agentConfig The configuration for the agent to be scheduled
     * @return A task handle for the scheduled agent
     */
    public ScheduleAgentTask schedule(AgentConfig agentConfig) {
        return this.schedule(agentConfig, ScheduleConfig.builder().build());
    }

    /**
     * Schedule an agent execution based on the provided configuration with no initial input.
     *
     * <p>This is a convenience method that delegates to {@link #schedule(AgentConfig, ScheduleConfig, Msg)},
     * passing {@code null} as the initial input message.
     *
     * @param agentConfig The configuration for the agent to be scheduled
     * @param scheduleConfig The scheduling configuration (time, mode, etc.)
     * @return A task handle for the scheduled agent
     * @throws RuntimeException if scheduling fails
     */
    @Override
    public ScheduleAgentTask schedule(AgentConfig agentConfig, ScheduleConfig scheduleConfig) {
        return this.schedule(agentConfig, scheduleConfig, null);
    }

    /**
     * Schedule an agent execution based on the provided configuration and initial input message.
     *
     * <p>This method creates a Quartz Job and Trigger based on the schedule mode:
     * <ul>
     *   <li>{@code CRON}: Uses CronTrigger</li>
     *   <li>{@code FIXED_RATE}: Uses SimpleTrigger with repeat forever</li>
     *   <li>{@code FIXED_DELAY}: Uses a one-time trigger and reschedules upon completion</li>
     * </ul>
     *
     * <p>If an initial {@code input} message is provided, it will be safely serialized into JSON
     * and stored within the Quartz JobDataMap. This ensures compatibility with persistent and
     * clustered Quartz environments (e.g., JDBCJobStore).
     *
     * @param agentConfig The configuration for the agent to be scheduled
     * @param scheduleConfig The scheduling configuration (time, mode, etc.)
     * @param input The initial message to pass to the agent when triggered (can be null)
     * @return A task handle for the scheduled agent
     * @throws RuntimeException if scheduling fails or if the input message serialization fails
     */
    @Override
    public ScheduleAgentTask schedule(
            AgentConfig agentConfig, ScheduleConfig scheduleConfig, Msg input) {
        if (agentConfig == null) {
            throw new IllegalArgumentException("AgentConfig must not be null");
        }
        if (scheduleConfig == null) {
            throw new IllegalArgumentException("ScheduleConfig must not be null");
        }

        RuntimeAgentConfig runtimeConfig =
                agentConfig instanceof RuntimeAgentConfig rc
                        ? rc
                        : RuntimeAgentConfig.builder()
                                .name(agentConfig.getName())
                                .modelConfig(agentConfig.getModelConfig())
                                .sysPrompt(agentConfig.getSysPrompt())
                                .build();

        String jobName = runtimeConfig.getName();
        if (jobName == null || jobName.trim().isEmpty()) {
            throw new IllegalArgumentException("Agent name must not be null or empty");
        }

        if (!reserve(jobName)) throw new IllegalStateException("Task name is busy: " + jobName);
        try {
            QuartzScheduleAgentTask existing = tasks.get(jobName);
            if (existing != null) {
                try {
                    if (isManualTask(existing)
                            || existing.matchesJob(scheduler.getJobDetail(existing.getJobKey()))) {
                        // A previous write may have failed with an unreadable store outcome.
                        existing.markRegistered();
                        logger.warn(
                                "Task '{}' is already scheduled, returning existing task", jobName);
                        return existing;
                    }
                } catch (SchedulerException e) {
                    throw new RuntimeException("Failed to check registration: " + jobName, e);
                }
                tasks.remove(jobName, existing);
                existing.retire();
            }
            return registerTask(jobName, runtimeConfig, scheduleConfig, input);
        } finally {
            release(jobName);
        }
    }

    private QuartzScheduleAgentTask registerTask(
            String jobName,
            RuntimeAgentConfig runtimeConfig,
            ScheduleConfig scheduleConfig,
            Msg input) {
        JobKey jobKey = new JobKey(jobName, "agentscope-quartz");
        ScheduleMode mode = scheduleConfig.getScheduleMode();
        JobDetail jobDetail =
                JobBuilder.newJob(AgentQuartzJob.class)
                        .withIdentity(jobKey)
                        .storeDurably(true)
                        .usingJobData("schedulerId", registration.id)
                        .usingJobData("taskName", jobName)
                        .build();

        if (input != null) {
            try {
                String msgJson = JsonUtils.getJsonCodec().toJson(input);
                jobDetail.getJobDataMap().put("inputMsg", msgJson);
            } catch (Exception e) {
                logger.error("Failed to serialize input message for task: {}", jobName, e);
                throw new RuntimeException("Serialization failed for input message", e);
            }
        }

        String fixedDelayTriggerGroup =
                mode == ScheduleMode.FIXED_DELAY
                        ? "agentscope-fixed-delay-" + UUID.randomUUID()
                        : null;
        QuartzScheduleAgentTask task =
                new QuartzScheduleAgentTask(
                        runtimeConfig, scheduleConfig, this, jobKey, fixedDelayTriggerGroup);
        if (mode == ScheduleMode.FIXED_RATE) {
            if (scheduleConfig.getFixedRate() == null || scheduleConfig.getFixedRate() <= 0) {
                throw new IllegalArgumentException(
                        "Fixed rate must be a positive value for FIXED_RATE mode");
            }
        } else if (mode == ScheduleMode.FIXED_DELAY) {
            if (scheduleConfig.getFixedDelay() == null || scheduleConfig.getFixedDelay() <= 0) {
                throw new IllegalArgumentException(
                        "Fixed delay must be a positive value for FIXED_DELAY mode");
            }
        } else if (mode == ScheduleMode.CRON) {
            if (scheduleConfig.getCronExpression() == null
                    || scheduleConfig.getCronExpression().trim().isEmpty()) {
                throw new IllegalArgumentException(
                        "Cron expression must not be null or blank for CRON mode");
            }
        }

        Long initialDelay = scheduleConfig.getInitialDelay();
        Date startAt =
                initialDelay != null
                        ? new Date(System.currentTimeMillis() + initialDelay)
                        : new Date();

        Trigger trigger = null;
        try {
            if (mode == ScheduleMode.CRON) {
                CronScheduleBuilder csb =
                        CronScheduleBuilder.cronSchedule(scheduleConfig.getCronExpression());
                if (scheduleConfig.getZoneId() != null) {
                    csb = csb.inTimeZone(TimeZone.getTimeZone(scheduleConfig.getZoneId()));
                }
                trigger =
                        TriggerBuilder.newTrigger()
                                .withIdentity(recurringTriggerKey(jobKey))
                                .startAt(startAt)
                                .withSchedule(csb)
                                .build();
            } else if (mode == ScheduleMode.FIXED_RATE) {
                SimpleScheduleBuilder ssb =
                        SimpleScheduleBuilder.simpleSchedule()
                                .withIntervalInMilliseconds(scheduleConfig.getFixedRate())
                                .repeatForever();
                trigger =
                        TriggerBuilder.newTrigger()
                                .withIdentity(recurringTriggerKey(jobKey))
                                .startAt(startAt)
                                .withSchedule(ssb)
                                .build();
            } else if (mode == ScheduleMode.FIXED_DELAY) {
                trigger =
                        TriggerBuilder.newTrigger()
                                .withIdentity(jobKey.getName(), fixedDelayTriggerGroup)
                                .startAt(startAt)
                                .build();
                jobDetail.getJobDataMap().put("fixedDelay", scheduleConfig.getFixedDelay());
                jobDetail.getJobDataMap().put("fixedDelayTriggerGroup", fixedDelayTriggerGroup);
            }

            // A start-now trigger may execute before scheduleJob returns.
            jobDetail.getJobDataMap().put("registrationId", task.getId());
            tasks.put(jobName, task);
            if (trigger != null) {
                // The single-trigger overload can leave a durable job on a RAMJobStore trigger
                // collision. The non-replacing bulk API checks both keys before storing either.
                try {
                    scheduler.scheduleJob(jobDetail, Set.of(trigger), false);
                } catch (SchedulerException | RuntimeException | Error failure) {
                    // A listener may throw after the store commits. Never delete by key here:
                    // another facade can replace the job between a read and a delete.
                    try {
                        if (task.matchesJob(scheduler.getJobDetail(jobKey))) {
                            task.markRegistered();
                        } else {
                            tasks.remove(jobName, task);
                        }
                    } catch (SchedulerException | RuntimeException readFailure) {
                        // Keep the runtime pending: a same-name retry will check again.
                        failure.addSuppressed(readFailure);
                    }
                    throw failure;
                }
            }
            task.markRegistered();
            logger.info("Successfully scheduled task '{}' with mode {}", jobName, mode);

        } catch (SchedulerException e) {
            logger.error("Failed to schedule task '{}'", jobName, e);
            throw new RuntimeException("Failed to schedule task: " + jobName, e);
        }

        return task;
    }

    /**
     * Cancel a scheduled agent task.
     *
     * <p>This removes the Job and Trigger from the Quartz scheduler.
     *
     * @param name The name of the agent/task to cancel
     * @return {@code true} if the task was found and cancelled, {@code false} otherwise
     */
    @Override
    public boolean cancel(String name) {
        if (name == null || name.trim().isEmpty()) {
            return false;
        }
        if (!reserve(name)) return false;
        try {
            return cancelRegistration(name, null);
        } finally {
            release(name);
        }
    }

    boolean cancelRegistration(String name, QuartzScheduleAgentTask expected) {
        JobKey jobKey = new JobKey(name, "agentscope-quartz");
        if (expected != null && expected.isManualRegistration()) {
            tasks.remove(name, expected);
            expected.retire();
            return true;
        }
        try {
            JobDetail current = scheduler.getJobDetail(jobKey);
            if (expected != null && !expected.matchesJob(current)) {
                tasks.remove(name, expected);
                expected.retire();
                return true;
            }
            if (current == null) {
                QuartzScheduleAgentTask local = tasks.get(name);
                if (local == null || !tasks.remove(name, local)) return false;
                local.retire();
                return isManualTask(local);
            }
            if (isPending(current)) return false;
            boolean deleted;
            try {
                deleted = scheduler.deleteJob(jobKey);
            } catch (SchedulerException | RuntimeException | Error failure) {
                try {
                    reconcileDelete(name, current, expected);
                } catch (SchedulerException | RuntimeException | Error readFailure) {
                    if (readFailure != failure) failure.addSuppressed(readFailure);
                }
                throw failure;
            }
            if (!deleted) {
                boolean gone = reconcileDelete(name, current, expected);
                return expected != null && gone;
            }
            finishCancellation(name, current, expected, null);
            logger.info("Successfully cancelled task '{}'", name);
            return true;
        } catch (SchedulerException e) {
            logger.error("Failed to cancel task '{}'", name, e);
            return false;
        }
    }

    private boolean reconcileDelete(
            String name, JobDetail current, QuartzScheduleAgentTask expected)
            throws SchedulerException {
        JobDetail remaining = scheduler.getJobDetail(current.getKey());
        String id = current.getJobDataMap().getString("registrationId");
        if (remaining != null
                && (id == null
                        || id.equals(remaining.getJobDataMap().getString("registrationId")))) {
            return false;
        }
        finishCancellation(name, current, expected, remaining);
        return true;
    }

    private void finishCancellation(
            String name, JobDetail current, QuartzScheduleAgentTask expected, JobDetail remaining) {
        if (expected != null) expected.retire();
        // Also clear the executable runtime on its owning wrapper (if it is in this JVM).
        String ownerId = current.getJobDataMap().getString("schedulerId");
        QuartzAgentScheduler owner =
                ownerId == null ? null : QuartzAgentSchedulerRegistry.get(ownerId);
        removeMatchingTask(name, current);
        if (owner != null && owner != this) owner.removeMatchingTask(name, current);
        String group = current.getJobDataMap().getString("fixedDelayTriggerGroup");
        String remainingGroup =
                remaining == null
                        ? null
                        : remaining.getJobDataMap().getString("fixedDelayTriggerGroup");
        if (group != null && !group.equals(remainingGroup)) {
            try {
                scheduler.resumeTriggers(GroupMatcher.triggerGroupEquals(group));
            } catch (SchedulerException e) {
                logger.warn("Failed to clear trigger group pause for cancelled task '{}'", name, e);
            }
        }
    }

    /**
     * Retrieve a scheduled agent task by name.
     *
     * @param name The name of the agent
     * @return The task handle, or {@code null} if not found
     */
    @Override
    public QuartzScheduleAgentTask getScheduledAgent(String name) {
        if (name == null || name.trim().isEmpty()) {
            return null;
        }
        QuartzScheduleAgentTask task = tasks.get(name);
        if (isManualTask(task)) {
            return task.isRegistered() ? task : null;
        }
        // A different controller may have deleted or replaced even a locally cached job.
        return loadTaskFromQuartz(name);
    }

    // Reconstructed handles are for named control operations and have no executable model.
    QuartzScheduleAgentTask getLocalTask(String name) {
        return name == null ? null : tasks.get(name);
    }

    private boolean isPending(JobDetail detail) {
        QuartzScheduleAgentTask local = findRuntimeTask(detail);
        return local != null && !local.isRegistered();
    }

    private void removeMatchingTask(String name, JobDetail detail) {
        QuartzScheduleAgentTask local = tasks.get(name);
        if (local != null && local.matchesJob(detail)) {
            local.retire();
            tasks.remove(name, local);
        }
    }

    private QuartzScheduleAgentTask findRuntimeTask(JobDetail detail) {
        String name = detail.getKey().getName();
        QuartzScheduleAgentTask local = tasks.get(name);
        if (local != null && local.matchesJob(detail)) return local;
        String ownerId = detail.getJobDataMap().getString("schedulerId");
        QuartzAgentScheduler owner =
                ownerId == null ? null : QuartzAgentSchedulerRegistry.get(ownerId);
        local = owner == null ? null : owner.getLocalTask(name);
        return local != null && local.matchesJob(detail) ? local : null;
    }

    /**
     * Retrieve all scheduled agent tasks.
     *
     * <p>This method retrieves all tasks from both the local cache and the Quartz scheduler.
     * Even if a task is not in the local memory (e.g., created by another node in a cluster),
     * it will be retrieved from Quartz.
     *
     * @return A list of all tasks managed by this scheduler
     */
    @Override
    public List<ScheduleAgentTask> getAllScheduleAgentTasks() {
        List<ScheduleAgentTask> allTasks = new ArrayList<>();
        try {
            // Get all job keys in the "agentscope-quartz" group
            Set<JobKey> jobKeys =
                    scheduler.getJobKeys(GroupMatcher.jobGroupEquals("agentscope-quartz"));

            for (JobKey jobKey : jobKeys) {
                String name = jobKey.getName();
                QuartzScheduleAgentTask task = getScheduledAgent(name);
                if (task != null) {
                    allTasks.add(task);
                }
            }
        } catch (SchedulerException e) {
            logger.error("Failed to retrieve all scheduled tasks from Quartz", e);
        }
        return allTasks;
    }

    /**
     * Shutdown the scheduler.
     *
     * <p>This stops the Quartz scheduler and releases resources.
     *
     * @see Scheduler#shutdown(boolean)
     */
    @Override
    public void shutdown() {
        shutdown(true);
    }

    void shutdown(boolean waitForJobsToComplete) {
        logger.info("Shutting down QuartzAgentScheduler...");
        try {
            scheduler.shutdown(waitForJobsToComplete);
            logger.info("QuartzAgentScheduler shutdown completed");
        } catch (SchedulerException e) {
            logger.error("Error occurred while shutting down QuartzAgentScheduler", e);
        } finally {
            registration.release();
        }
    }

    @Override
    public String getSchedulerType() {
        return "quartz";
    }

    /**
     * Pause a scheduled task.
     *
     * @param name The name of the agent/task to pause
     * @return {@code true} if successfully paused, {@code false} otherwise
     */
    public boolean pause(String name) {
        return setPaused(name, true);
    }

    /**
     * Resume a paused task.
     *
     * @param name The name of the agent/task to resume
     * @return {@code true} if successfully resumed, {@code false} otherwise
     */
    public boolean resume(String name) {
        return setPaused(name, false);
    }

    private boolean setPaused(String name, boolean paused) {
        if (name == null || name.trim().isEmpty()) {
            return false;
        }
        String action = paused ? "pause" : "resume";
        if (!reserve(name)) return false;
        try {
            JobDetail current = scheduler.getJobDetail(new JobKey(name, "agentscope-quartz"));
            if (current == null) {
                if (isManualTask(tasks.get(name))) return true;
                logger.warn("Attempt to {} non-existent task '{}'", action, name);
                return false;
            }
            JobKey jobKey = current.getKey();
            if (isPending(current)) return false;
            String group = current.getJobDataMap().getString("fixedDelayTriggerGroup");
            if (group == null && current.getJobDataMap().containsKey("fixedDelay")) {
                // Legacy fixed-delay jobs have no dedicated group and may have rotated keys.
                if (paused) {
                    scheduler.pauseJob(jobKey);
                } else {
                    scheduler.resumeJob(jobKey);
                }
            } else if (group == null) {
                TriggerKey key = recurringTriggerKey(jobKey);
                if (paused) {
                    scheduler.pauseTrigger(key);
                } else {
                    scheduler.resumeTrigger(key);
                }
            } else {
                var matcher = GroupMatcher.triggerGroupEquals(group);
                if (paused) {
                    // Quartz applies a paused group's state to each successor trigger.
                    scheduler.pauseTriggers(matcher);
                    // Trigger enumeration can be empty during JDBC key rotation.
                    JobDetail registered = scheduler.getJobDetail(jobKey);
                    if (registered == null
                            || !group.equals(
                                    registered.getJobDataMap().get("fixedDelayTriggerGroup"))) {
                        scheduler.resumeTriggers(matcher);
                    }
                } else {
                    scheduler.resumeTriggers(matcher);
                }
            }
            logger.info("Task '{}' {}", name, paused ? "paused" : "resumed");
            return true;
        } catch (SchedulerException e) {
            logger.error("Failed to {} task '{}'", action, name, e);
            return false;
        } finally {
            release(name);
        }
    }

    /**
     * Interrupt a running task.
     *
     * @param name The name of the agent/task to interrupt
     * @return {@code true} if the interrupt signal was sent, {@code false} otherwise
     */
    public boolean interrupt(String name) {
        if (name == null || name.trim().isEmpty()) {
            return false;
        }
        if (!reserve(name)) return false;
        try {
            JobDetail current = scheduler.getJobDetail(new JobKey(name, "agentscope-quartz"));
            if (current == null) {
                if (isManualTask(tasks.get(name))) return true;
                logger.warn("Attempt to interrupt non-existent task '{}'", name);
                return false;
            }
            if (isPending(current)) return false;
            scheduler.interrupt(current.getKey());
            logger.info("Interrupt signal sent for task '{}'", name);
            return true;
        } catch (SchedulerException e) {
            logger.error("Failed to interrupt task '{}'", name, e);
            return false;
        } finally {
            release(name);
        }
    }

    /**
     * Reschedules the task for the next execution based on the fixed delay.
     *
     * @param task The task that just finished executing
     * @param previousTrigger the trigger for the completed firing
     * @param delay  The delay in milliseconds
     */
    void rescheduleNextFixedDelay(
            QuartzScheduleAgentTask task, TriggerKey previousTrigger, long delay) {
        // Scheduler.triggerJob fires a separate one-shot trigger, even while the schedule is
        // paused.
        if (!task.fixedDelayGroup().equals(previousTrigger.getGroup())
                || task.isCancelled()
                || tasks.get(task.getName()) != task) {
            return;
        }
        Date next = new Date(System.currentTimeMillis() + delay);
        Trigger trigger =
                TriggerBuilder.newTrigger()
                        // Keep the registration's pause group, but give each firing a new key
                        // so completion cleanup for this firing cannot delete its successor.
                        .withIdentity(UUID.randomUUID().toString(), previousTrigger.getGroup())
                        .forJob(task.getJobKey())
                        .startAt(next)
                        .build();
        try {
            // Replace only this registration's trigger. A deleted trigger must not be recreated
            // against a job that may have been registered again with the same name.
            scheduler.rescheduleJob(previousTrigger, trigger);
        } catch (SchedulerException e) {
            logger.error("Failed to reschedule fixed delay task '{}'", task.getName(), e);
            throw new RuntimeException(e);
        }
    }

    /**
     * Get the current status of a scheduled task.
     *
     * @param name The name of the agent/task
     * @return The Quartz TriggerState, or {@code null} if not found
     */
    public TriggerState getStatus(String name) {
        if (name == null || name.trim().isEmpty()) {
            return null;
        }
        try {
            JobDetail current = scheduler.getJobDetail(new JobKey(name, "agentscope-quartz"));
            if (current == null) {
                QuartzScheduleAgentTask local = tasks.get(name);
                return isManualTask(local) && local.isRegistered() ? TriggerState.NONE : null;
            }
            JobKey jobKey = current.getKey();
            if (isPending(current)) return null;
            String group = current.getJobDataMap().getString("fixedDelayTriggerGroup");
            if (group == null && current.getJobDataMap().containsKey("fixedDelay")) {
                group = jobKey.getGroup();
            }
            if (group == null) {
                return scheduler.getTriggerState(recurringTriggerKey(jobKey));
            }
            // A firing can replace its key between the two store reads. Look up its successor once.
            for (int attempt = 0; attempt < 2; attempt++) {
                TriggerKey key = findFixedDelayTrigger(jobKey, group);
                if (key == null) {
                    continue;
                }
                TriggerState state = scheduler.getTriggerState(key);
                if (state != TriggerState.NONE) {
                    return state;
                }
            }
            return TriggerState.NONE;
        } catch (SchedulerException e) {
            logger.error("Failed to get status for task '{}'", name, e);
            throw new RuntimeException(e);
        }
    }

    private static boolean isManualTask(QuartzScheduleAgentTask task) {
        return task != null && task.getScheduleConfig().getScheduleMode() == ScheduleMode.NONE;
    }

    private static TriggerKey recurringTriggerKey(JobKey jobKey) {
        return TriggerKey.triggerKey(jobKey.getName(), jobKey.getGroup());
    }

    private TriggerKey findFixedDelayTrigger(JobKey jobKey, String group)
            throws SchedulerException {
        return scheduler.getTriggersOfJob(jobKey).stream()
                .map(Trigger::getKey)
                .filter(key -> group.equals(key.getGroup()))
                .findFirst()
                .orElse(null);
    }

    private JobDetail loadJobDetail(JobKey jobKey) {
        try {
            return scheduler.getJobDetail(jobKey);
        } catch (SchedulerException e) {
            logger.error("Failed to load job detail for task '{}'", jobKey.getName(), e);
            return null;
        }
    }

    /**
     * Load task information from the Quartz scheduler and reconstruct the QuartzScheduleAgentTask object.
     * This is very useful in a distributed environment or after an application restart.
     * Even if there is no task information in the local memory,
     * tasks can still be managed.
     * Do not cache it: executions need the original runtime configuration and registration guard.
     */
    private QuartzScheduleAgentTask loadTaskFromQuartz(String name) {
        JobKey jobKey = new JobKey(name, "agentscope-quartz");
        JobDetail jobDetail = loadJobDetail(jobKey);
        if (jobDetail == null) {
            return null;
        }
        // Another wrapper may see the stored job while its local owner is still registering it.
        QuartzScheduleAgentTask local = findRuntimeTask(jobDetail);
        if (local != null) {
            return local.isRegistered() ? local : null;
        }
        try {
            ScheduleConfig scheduleConfig = null;
            if (jobDetail.getJobDataMap().containsKey("fixedDelay")) {
                scheduleConfig =
                        ScheduleConfig.builder()
                                .fixedDelay(jobDetail.getJobDataMap().getLongValue("fixedDelay"))
                                .build();
            } else {
                Trigger trigger = scheduler.getTrigger(recurringTriggerKey(jobKey));
                if (trigger instanceof CronTrigger ct) {
                    scheduleConfig =
                            ScheduleConfig.builder()
                                    .cron(ct.getCronExpression())
                                    .zoneId(
                                            ct.getTimeZone() != null
                                                    ? ct.getTimeZone().getID()
                                                    : null)
                                    .build();
                } else if (trigger instanceof SimpleTrigger st && st.getRepeatInterval() > 0) {
                    scheduleConfig =
                            ScheduleConfig.builder().fixedRate(st.getRepeatInterval()).build();
                }
            }

            if (scheduleConfig == null) {
                scheduleConfig = ScheduleConfig.builder().build();
            }

            // Construct a minimal RuntimeAgentConfig,
            // which is only used to support task control operations (such as pause, resume, cancel)
            RuntimeAgentConfig agentConfig =
                    RuntimeAgentConfig.builder()
                            .name(name)
                            .modelConfig(
                                    new ModelConfig() {
                                        @Override
                                        public String getModelName() {
                                            return "unknown";
                                        }

                                        @Override
                                        public Model createModel() {
                                            return null;
                                        }
                                    })
                            .build();

            return new QuartzScheduleAgentTask(
                    agentConfig,
                    scheduleConfig,
                    this,
                    jobKey,
                    jobDetail.getJobDataMap().getString("fixedDelayTriggerGroup"),
                    jobDetail.getJobDataMap());

        } catch (SchedulerException e) {
            logger.error("Failed to load task '{}' from Quartz", name, e);
            return null;
        }
    }

    /**
     * Builder for {@link QuartzAgentScheduler}.
     */
    public static class Builder {
        private boolean autoStart = true;
        private Scheduler scheduler;
        private String schedulerId = "default-scheduler";

        /**
         * Set the scheduler ID.
         *
         * @param schedulerId The scheduler ID
         * @return This builder
         */
        public Builder schedulerId(String schedulerId) {
            this.schedulerId = schedulerId;
            return this;
        }

        /**
         * Set a custom Quartz Scheduler.
         *
         * @param scheduler The Scheduler to use
         * @return This builder
         */
        public Builder scheduler(Scheduler scheduler) {
            this.scheduler = scheduler;
            return this;
        }

        /**
         * Set whether to automatically start the scheduler upon build.
         * Default is {@code true}.
         *
         * @param autoStart {@code true} to start automatically
         * @return This builder
         */
        public Builder autoStart(boolean autoStart) {
            this.autoStart = autoStart;
            return this;
        }

        /**
         * Build the QuartzAgentScheduler instance.
         *
         * @return A new QuartzAgentScheduler
         * @throws RuntimeException if initialization fails
         */
        public QuartzAgentScheduler build() {
            if (schedulerId == null || schedulerId.isBlank()) {
                throw new IllegalArgumentException("Quartz scheduler ID must not be blank");
            }
            Scheduler scheduler = this.scheduler;
            boolean internal = false;
            var registration = QuartzAgentSchedulerRegistry.reserve(schedulerId);
            boolean built = false;
            try {
                if (scheduler == null) {
                    scheduler = new StdSchedulerFactory().getScheduler();
                    internal = true;
                }

                if (scheduler == null) {
                    throw new IllegalArgumentException("Scheduler must not be null");
                }

                QuartzAgentScheduler agentScheduler =
                        new QuartzAgentScheduler(scheduler, registration);
                registration.publish(agentScheduler);
                if (autoStart) {
                    scheduler.start();
                    logger.info("Quartz scheduler started successfully");
                }
                built = true;
                return agentScheduler;
            } catch (SchedulerException e) {
                if (internal && scheduler != null) {
                    try {
                        scheduler.shutdown();
                    } catch (SchedulerException ex) {
                        logger.warn("Failed to shutdown scheduler on error", ex);
                    }
                }
                logger.error("Failed to build QuartzAgentScheduler", e);
                throw new RuntimeException(e);
            } finally {
                if (!built) registration.release();
            }
        }
    }
}
