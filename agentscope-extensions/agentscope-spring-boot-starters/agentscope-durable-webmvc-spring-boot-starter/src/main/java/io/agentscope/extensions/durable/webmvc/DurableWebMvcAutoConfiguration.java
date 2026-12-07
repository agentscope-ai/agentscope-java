/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.agentscope.extensions.durable.webmvc;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** Provides route builders. Applications mount and authorize each endpoint explicitly. */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class DurableWebMvcAutoConfiguration {
    /** Long-lived Servlet writes have a bounded pool independent of ordinary request handling. */
    @Bean(defaultCandidate = false)
    @ConditionalOnMissingBean(name = "durableMvcStreamExecutor")
    ThreadPoolTaskExecutor durableMvcStreamExecutor() {
        var pool = new ThreadPoolTaskExecutor();
        pool.setThreadNamePrefix("durable-mvc-sse-");
        pool.setCorePoolSize(0);
        pool.setMaxPoolSize(64);
        pool.setQueueCapacity(0);
        return pool;
    }

    @Bean
    @ConditionalOnMissingBean
    DurableWebMvc durableRoutes(@Qualifier("durableMvcStreamExecutor") AsyncTaskExecutor executor) {
        return new DurableWebMvc(executor);
    }
}
