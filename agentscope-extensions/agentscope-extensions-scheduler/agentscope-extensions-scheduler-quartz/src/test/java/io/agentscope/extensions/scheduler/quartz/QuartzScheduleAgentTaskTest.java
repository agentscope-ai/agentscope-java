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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import io.agentscope.extensions.scheduler.config.RuntimeAgentConfig;
import io.agentscope.extensions.scheduler.config.ScheduleConfig;
import org.junit.jupiter.api.Test;
import org.quartz.JobKey;

/** Unit tests for {@link QuartzScheduleAgentTask}. */
class QuartzScheduleAgentTaskTest {

    private final JobKey jobKey = new JobKey("testJob", "testGroup");

    @Test
    void legacyRegistrationUsesJobGroup() {
        var task = task(null);
        assertEquals(jobKey, task.getJobKey());
        assertTrue(task.matchesRegistration(null));
        assertFalse(task.matchesRegistration("replacement"));
        assertEquals(jobKey.getGroup(), task.fixedDelayGroup());
    }

    @Test
    void fixedDelayTaskMatchesOnlyItsRegistration() {
        var task = task("registration");
        assertTrue(task.matchesRegistration("registration"));
        assertFalse(task.matchesRegistration("replacement"));
        assertFalse(task.matchesRegistration(null));
        assertEquals("registration", task.fixedDelayGroup());
    }

    private QuartzScheduleAgentTask task(String group) {
        return new QuartzScheduleAgentTask(
                mock(RuntimeAgentConfig.class),
                mock(ScheduleConfig.class),
                mock(QuartzAgentScheduler.class),
                jobKey,
                group);
    }
}
