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
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.Trigger.TriggerState;
import org.quartz.TriggerKey;
import org.quartz.impl.matchers.GroupMatcher;
import reactor.core.publisher.Mono;

/**
 * Implementation of {@link io.agentscope.extensions.scheduler.ScheduleAgentTask} for Quartz.
 *
 * <p>This class wraps the Quartz {@link JobKey} and provides access to the underlying
 * Quartz scheduler for operations like pausing and resuming.
 */
class QuartzScheduleAgentTask extends BaseScheduleAgentTask {

    private final JobKey jobKey;
    private final Scheduler quartzScheduler;
    private final String fixedDelayTriggerGroup;

    /**
     * Constructs a new QuartzScheduleAgentTask.
     *
     * @param agentConfig    The agent configuration
     * @param scheduleConfig The schedule configuration
     * @param scheduler      The parent QuartzAgentScheduler
     * @param jobKey         The Quartz JobKey
     * @param quartzScheduler The Quartz Scheduler instance
     * @param fixedDelayTriggerGroup the dedicated trigger group, or null for a legacy or other job
     */
    QuartzScheduleAgentTask(
            RuntimeAgentConfig agentConfig,
            ScheduleConfig scheduleConfig,
            QuartzAgentScheduler scheduler,
            JobKey jobKey,
            Scheduler quartzScheduler,
            String fixedDelayTriggerGroup) {
        super(agentConfig, scheduleConfig, scheduler);
        this.jobKey = jobKey;
        this.quartzScheduler = quartzScheduler;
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

    Mono<Msg> runForQuartz(Runnable agentCreated, Msg... msgs) {
        return runWithAgentCreated(agentCreated, msgs);
    }

    TriggerState getTriggerState() throws SchedulerException {
        if (getScheduleConfig().getScheduleMode() != ScheduleMode.FIXED_DELAY) {
            return quartzScheduler.getTriggerState(
                    TriggerKey.triggerKey(jobKey.getName(), jobKey.getGroup()));
        }
        TriggerKey triggerKey = findFixedDelayTrigger();
        return triggerKey == null ? TriggerState.NONE : quartzScheduler.getTriggerState(triggerKey);
    }

    private TriggerKey findFixedDelayTrigger() throws SchedulerException {
        String group = fixedDelayTriggerGroup == null ? jobKey.getGroup() : fixedDelayTriggerGroup;
        return quartzScheduler.getTriggersOfJob(jobKey).stream()
                .map(trigger -> trigger.getKey())
                .filter(key -> group.equals(key.getGroup()))
                .findFirst()
                .orElse(null);
    }

    /**
     * Pause the Quartz job associated with this task.
     */
    void pause() throws SchedulerException {
        if (fixedDelayTriggerGroup == null) {
            quartzScheduler.pauseJob(jobKey);
        } else {
            // Quartz remembers paused trigger groups and applies that state to replacements.
            quartzScheduler.pauseTriggers(GroupMatcher.triggerGroupEquals(fixedDelayTriggerGroup));
            // Cancellation may have removed this registration while the pause was being applied.
            if (findFixedDelayTrigger() == null) {
                clearFixedDelayPause();
            }
        }
    }

    /**
     * Resume the Quartz job associated with this task.
     */
    void resume() throws SchedulerException {
        if (fixedDelayTriggerGroup == null) {
            quartzScheduler.resumeJob(jobKey);
        } else {
            clearFixedDelayPause();
        }
    }

    void clearFixedDelayPause() throws SchedulerException {
        if (fixedDelayTriggerGroup != null) {
            quartzScheduler.resumeTriggers(GroupMatcher.triggerGroupEquals(fixedDelayTriggerGroup));
        }
    }
}
