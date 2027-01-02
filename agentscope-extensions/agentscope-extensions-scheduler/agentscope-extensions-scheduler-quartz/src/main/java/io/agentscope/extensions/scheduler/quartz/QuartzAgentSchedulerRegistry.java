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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry for {@link QuartzAgentScheduler} instances.
 *
 * <p>This registry allows {@link AgentQuartzJob}s to locate the scheduler instance
 * that created them, which is necessary for retrieving task information and
 * executing agent logic.
 */
class QuartzAgentSchedulerRegistry {

    private static final Map<String, Registration> REGISTRY = new ConcurrentHashMap<>();

    /**
     * Claim an ID before creating Quartz resources. Publish the wrapper before starting Quartz.
     */
    static Registration reserve(String id) {
        Registration registration = new Registration(id);
        if (REGISTRY.putIfAbsent(id, registration) != null) {
            throw new IllegalStateException("Quartz scheduler ID already in use: " + id);
        }
        return registration;
    }

    static final class Registration {
        final String id;
        private volatile QuartzAgentScheduler scheduler;

        private Registration(String id) {
            this.id = id;
        }

        void publish(QuartzAgentScheduler scheduler) {
            this.scheduler = scheduler;
        }

        void release() {
            REGISTRY.remove(id, this);
        }
    }

    /**
     * Get the QuartzAgentScheduler instance associated with the given ID.
     *
     * @param id The ID of the scheduler to retrieve
     * @return The QuartzAgentScheduler instance, or null if no such scheduler exists
     */
    static QuartzAgentScheduler get(String id) {
        Registration registration = REGISTRY.get(id);
        return registration == null ? null : registration.scheduler;
    }
}
