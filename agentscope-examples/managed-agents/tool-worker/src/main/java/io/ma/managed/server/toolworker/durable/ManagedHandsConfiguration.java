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
package io.ma.managed.server.toolworker.durable;

import io.agentscope.extensions.durable.rocketmq.RocketMqWorker;
import io.ma.managed.server.durable.ManagedLiveEvents;
import io.ma.managed.server.durable.ManagedMcpClients;
import io.ma.managed.server.durable.ManagedMq;
import io.ma.managed.server.durable.ManagedRuntimeClient;
import io.ma.managed.server.durable.ManagedStores;
import io.ma.managed.server.web.managed.service.VaultCrypto;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.web.server.SecurityWebFilterChain;

@Configuration(proxyBeanMethods = false)
@Import(VaultCrypto.class)
public class ManagedHandsConfiguration {
    @Bean(destroyMethod = "close")
    ManagedStores handsStores(Environment env) {
        return new ManagedStores(env);
    }

    @Bean
    ManagedMq handsMq(Environment env) {
        return ManagedMq.from(env);
    }

    @Bean
    ManagedRuntimeClient handsPlatform(Environment env) {
        return new ManagedRuntimeClient(
                URI.create(env.getRequiredProperty("managed-agents.durable.service-url")),
                env.getRequiredProperty("managed-agents.durable.hands-token"));
    }

    @Bean(destroyMethod = "close")
    ManagedMcpClients mcpClients() {
        return new ManagedMcpClients();
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    ManagedSandboxes sandboxes(
            ManagedStores stores,
            VaultCrypto crypto,
            ManagedRuntimeClient platform,
            Environment env) {
        return new ManagedSandboxes(
                stores.records(),
                crypto,
                platform,
                Path.of(
                        env.getProperty(
                                "managed-agents.durable.local-sandboxes", "./data/sandboxes")),
                env.getProperty(
                        "managed-agents.durable.local-sandbox-enabled", Boolean.class, false));
    }

    @Bean(destroyMethod = "close")
    ManagedHandsExecutors hands(
            ManagedStores stores,
            ManagedRuntimeClient platform,
            ManagedSandboxes sandboxes,
            ManagedMcpClients mcp,
            ManagedLiveEvents liveEvents,
            Environment env) {
        return new ManagedHandsExecutors(
                stores.records(),
                platform,
                sandboxes::executor,
                mcp,
                liveEvents.transport(),
                env.getProperty("managed-agents.durable.hands-parallelism", Integer.class, 0),
                env.getProperty(
                        "managed-agents.durable.hands-recovery-parallelism", Integer.class, 0),
                env.getProperty("managed-agents.durable.hands-batch-parallelism", Integer.class, 0),
                error ->
                        System.getLogger(ManagedHandsConfiguration.class.getName())
                                .log(
                                        System.Logger.Level.WARNING,
                                        "Hands execution pending",
                                        error));
    }

    @Bean(destroyMethod = "close")
    ManagedLiveEvents handsLiveEvents(Environment env) {
        return ManagedLiveEvents.handsPublisher(env);
    }

    @Bean(destroyMethod = "close")
    RocketMqWorker handsWorker(
            ManagedStores stores,
            ManagedMq mq,
            ManagedHandsExecutors hands,
            ManagedLiveEvents liveEvents,
            ManagedRuntimeClient platform,
            Environment env) {
        var worker = RocketMqWorker.builder();
        if (liveEvents.transport() != null) worker.liveEvents(liveEvents.transport());
        return worker.resolver("hands", hands::resolve)
                .recordStore(stores.records())
                .objects(stores.objects())
                .clientConfiguration(mq.configuration())
                .namespace(mq.namespace())
                .parallelism(
                        env.getProperty(
                                "managed-agents.durable.hands-parallelism", Integer.class, 0))
                .recoveryParallelism(
                        env.getProperty(
                                "managed-agents.durable.hands-recovery-parallelism",
                                Integer.class,
                                0))
                .commandCacheMessages(
                        env.getProperty(
                                "managed-agents.durable.hands-command-cache-messages",
                                Integer.class,
                                256))
                .commandCacheBytes(
                        env.getProperty(
                                "managed-agents.durable.hands-command-cache-bytes",
                                Integer.class,
                                16 * 1024 * 1024))
                .commandConsumptionThreads(
                        env.getProperty(
                                "managed-agents.durable.hands-command-consumption-threads",
                                Integer.class,
                                32))
                .controlCacheSize(
                        env.getProperty(
                                "managed-agents.durable.hands-control-cache-messages",
                                Integer.class,
                                32))
                .controlConsumptionThreads(
                        env.getProperty(
                                "managed-agents.durable.hands-control-consumption-threads",
                                Integer.class,
                                8))
                .publicationSlots(
                        env.getProperty(
                                "managed-agents.durable.hands-publication-slots",
                                Integer.class,
                                32))
                .authorize(
                        command ->
                                platform.call(
                                        "execution",
                                        Map.of(
                                                "session",
                                                command.request().session(),
                                                "request",
                                                command.request())))
                .authorizeStart(
                        request -> {
                            try {
                                platform.call(
                                        "execution-start",
                                        Map.of("session", request.session(), "request", request));
                                return Optional.empty();
                            } catch (SecurityException denied) {
                                return Optional.of(
                                        "Managed tool execution permission expired or was revoked");
                            }
                        })
                .build();
    }

    @Bean
    ManagedHandsLifecycle handsLifecycle(
            RocketMqWorker worker, ManagedHandsExecutors hands, Environment env) {
        return new ManagedHandsLifecycle(
                worker,
                hands,
                env.getProperty(
                        "managed-agents.durable.hands-drain-timeout",
                        Duration.class,
                        Duration.ofSeconds(20)));
    }

    @Bean
    HealthIndicator handsHealth(RocketMqWorker worker) {
        return () -> {
            var status = worker.status();
            return (status.started() && status.accepting() && !status.closed()
                            ? Health.up()
                            : Health.outOfService())
                    .withDetail("worker", status)
                    .build();
        };
    }

    @Bean
    SecurityWebFilterChain handsSecurity(ServerHttpSecurity http) {
        return http.csrf(ServerHttpSecurity.CsrfSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .authorizeExchange(
                        e ->
                                e.pathMatchers("/actuator/health", "/actuator/health/**")
                                        .permitAll()
                                        .anyExchange()
                                        .denyAll())
                .build();
    }
}
