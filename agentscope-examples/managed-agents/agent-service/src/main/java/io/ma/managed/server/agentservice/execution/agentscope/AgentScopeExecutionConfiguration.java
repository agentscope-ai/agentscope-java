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
package io.ma.managed.server.agentservice.execution.agentscope;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.extensions.durable.rocketmq.RocketMqRemoteExecutor;
import io.agentscope.extensions.durable.rocketmq.RocketMqTurnScheduler;
import io.ma.managed.server.agentservice.execution.AgentExecution;
import io.ma.managed.server.agentservice.execution.PlatformTools;
import io.ma.managed.server.agentservice.execution.TurnAdmissions;
import io.ma.managed.server.durable.ManagedLiveEvents;
import io.ma.managed.server.durable.ManagedMq;
import io.ma.managed.server.durable.ManagedProfileStore;
import io.ma.managed.server.durable.ManagedStores;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.core.env.Environment;

/** One SDK instance handles public sessions and scheduled execution in this process. */
@Configuration(proxyBeanMethods = false)
public class AgentScopeExecutionConfiguration {
    @Bean
    ManagedMq executionMq(Environment env) {
        return ManagedMq.from(env);
    }

    @Bean(destroyMethod = "close")
    RocketMqTurnScheduler scheduling(
            ManagedMq mq,
            @Value("${MANAGED_DURABLE_MQ_RECEIVE_WAIT_MS:10000}") long receiveWaitMs,
            @Value("${managed-agents.durable.brain-parallelism:0}") int parallelism) {
        return RocketMqTurnScheduler.create(
                mq.configuration(),
                mq.namespace(),
                new RocketMqTurnScheduler.Options(Duration.ofMillis(receiveWaitMs), parallelism));
    }

    @Bean(destroyMethod = "close")
    SessionBackend backend(
            ManagedStores stores, RocketMqTurnScheduler scheduling, @Lazy PlatformTools platform) {
        return new TransactionalSessionBackend(
                        stores.records(),
                        stores.objects(),
                        ManagedAdmissions.policy(platform::refreshPolicy))
                .withWakeups(scheduling);
    }

    @Bean
    ManagedAgentModels managedAgentModels(
            @Qualifier("modelCredentials") Function<String, String> credentials) {
        return new ManagedAgentModels(credentials);
    }

    @Bean
    Consumer<JsonNode> modelProbe(ManagedAgentModels models) {
        return binding -> {
            var ping =
                    Msg.builder()
                            .role(MsgRole.USER)
                            .content(List.of(TextBlock.builder().text("Reply OK.").build()))
                            .build();
            var probe = (ObjectNode) binding.deepCopy();
            probe.withObject("/parameters").put("maxTokens", 1);
            var reply =
                    models.create(probe).stream(List.of(ping), List.of(), null)
                            .blockLast(Duration.ofSeconds(10));
            if (reply == null) throw new IllegalStateException("Empty model response");
        };
    }

    @Bean(destroyMethod = "close")
    DurableRuntime runtime(
            ManagedAgentModels models,
            ManagedProfileStore profiles,
            @Lazy PlatformTools platform,
            SessionBackend backend,
            ManagedMq mq,
            ManagedLiveEvents liveEvents,
            Environment env,
            @Value("${managed-agents.durable.brain-parallelism:0}") int parallelism) {
        var hands =
                RocketMqRemoteExecutor.builder()
                        .namespace(mq.namespace())
                        .clientConfiguration(mq.configuration());
        Integer cachedMessages =
                env.getProperty("MANAGED_DURABLE_BRAIN_RESULT_CACHE_MESSAGES", Integer.class);
        Integer cacheBytes =
                env.getProperty("MANAGED_DURABLE_BRAIN_RESULT_CACHE_BYTES", Integer.class);
        Integer consumptionThreads =
                env.getProperty("MANAGED_DURABLE_BRAIN_RESULT_CONSUMPTION_THREADS", Integer.class);
        if (cachedMessages != null) hands.receiveBatchSize(cachedMessages);
        if (cacheBytes != null) hands.receiveCacheBytes(cacheBytes);
        if (consumptionThreads != null) hands.consumptionThreads(consumptionThreads);
        return AgentScopeHarness.runtime(
                backend,
                profiles,
                models::create,
                hands.build(),
                platform,
                parallelism,
                liveEvents.transport());
    }

    @Bean(destroyMethod = "close")
    ManagedLiveEvents liveEvents(Environment env) {
        return ManagedLiveEvents.combined(env);
    }

    @Bean
    AgentExecution execution(DurableRuntime runtime) {
        return new AgentScopeExecution(runtime);
    }

    @Bean
    TurnAdmissions admissions(
            ManagedStores stores, DurableRuntime runtime, ManagedProfileStore profiles) {
        return new ManagedAdmissions(stores.records(), runtime, profiles);
    }

    // Platform tools can themselves submit child Turns. Dispatch only after both sides are wired.
    @Bean
    SmartInitializingSingleton startExecution(DurableRuntime runtime) {
        return runtime::start;
    }

    // The AgentScope JVM hook can interrupt inference while WebFlux is still draining SSE.
    // Fence active invocations before that interruption can be committed as a failed Turn.
    @Bean
    ApplicationListener<ContextClosedEvent> stopExecution(
            ApplicationContext owner, DurableRuntime runtime) {
        return event -> {
            if (event.getApplicationContext() == owner) runtime.close();
        };
    }
}
