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
import io.agentscope.extensions.scheduler.BaseScheduleAgentTask;
import io.agentscope.extensions.scheduler.config.RuntimeAgentConfig;
import io.agentscope.extensions.scheduler.config.ScheduleConfig;
import io.agentscope.extensions.scheduler.config.ScheduleMode;
import java.util.Objects;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.quartz.JobKey;
import reactor.core.publisher.Mono;

/**
 * Implementation of {@link io.agentscope.extensions.scheduler.ScheduleAgentTask} for Quartz.
 *
 * <p>This task holds the runtime configuration and the identity of its Quartz registration.
 */
class QuartzScheduleAgentTask extends BaseScheduleAgentTask {

    private final JobKey jobKey;
    private final QuartzAgentScheduler scheduler;
    private final String registrationId;
    private final String fixedDelayTriggerGroup;
    private volatile boolean registered;

    /**
     * Constructs a new QuartzScheduleAgentTask.
     *
     * @param agentConfig    The agent configuration
     * @param scheduleConfig The schedule configuration
     * @param scheduler      The parent QuartzAgentScheduler
     * @param jobKey         The Quartz JobKey
     * @param fixedDelayTriggerGroup the dedicated trigger group, or null for a legacy or other job
     */
    QuartzScheduleAgentTask(
            RuntimeAgentConfig agentConfig,
            ScheduleConfig scheduleConfig,
            QuartzAgentScheduler scheduler,
            JobKey jobKey,
            String fixedDelayTriggerGroup) {
        this(agentConfig, scheduleConfig, scheduler, jobKey, fixedDelayTriggerGroup, null);
    }

    QuartzScheduleAgentTask(
            RuntimeAgentConfig agentConfig,
            ScheduleConfig scheduleConfig,
            QuartzAgentScheduler scheduler,
            JobKey jobKey,
            String fixedDelayTriggerGroup,
            JobDataMap storedData) {
        super(agentConfig, scheduleConfig, scheduler);
        this.scheduler = scheduler;
        this.registrationId =
                storedData == null ? super.getId() : storedData.getString("registrationId");
        this.jobKey = jobKey;
        this.fixedDelayTriggerGroup = fixedDelayTriggerGroup;
    }

    /**
     * Get the Quartz JobKey associated with this task.
     *
     * @return The JobKey for this task
     */
    JobKey getJobKey() {
        return jobKey;
    }

    boolean matchesRegistration(String triggerGroup) {
        return Objects.equals(fixedDelayTriggerGroup, triggerGroup);
    }

    @Override
    public String getId() {
        return registrationId != null ? registrationId : super.getId();
    }

    boolean matchesJob(JobDetail detail) {
        return detail != null
                && registrationId != null
                && registrationId.equals(detail.getJobDataMap().getString("registrationId"));
    }

    @Override
    public void cancel() {
        if (isCancelled()) return;
        if (!scheduler.reserve(getName()))
            throw new IllegalStateException("Task name is busy: " + getName());
        try {
            if (!scheduler.cancelRegistration(getName(), this)) {
                throw new IllegalStateException("Could not confirm cancellation: " + getName());
            }
        } finally {
            scheduler.release(getName());
        }
    }

    void retire() {
        markCancelled();
    }

    void markRegistered() {
        registered = true;
    }

    boolean isRegistered() {
        return registered;
    }

    boolean isManualRegistration() {
        // A management-only handle can also have NONE mode when a stored job has no trigger.
        return registered && getScheduleConfig().getScheduleMode() == ScheduleMode.NONE;
    }

    Mono<Msg> runForQuartz(Runnable agentCreated, Msg... msgs) {
        return runWithAgentCreated(agentCreated, msgs);
    }

    String fixedDelayGroup() {
        return fixedDelayTriggerGroup == null ? jobKey.getGroup() : fixedDelayTriggerGroup;
    }
}
