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
package io.agentscope.extensions.channel.discord;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.message.Msg;
import io.agentscope.extensions.channel.common.AccessTokenStore;
import io.agentscope.extensions.channel.common.BotLoopGuard;
import io.agentscope.extensions.channel.common.CachedAccessToken;
import io.agentscope.extensions.channel.common.IdempotencyStore;
import io.agentscope.extensions.channel.common.InMemoryAccessTokenStore;
import io.agentscope.extensions.channel.common.InboundEventDeduplicator;
import io.agentscope.harness.agent.gateway.Gateway;
import io.agentscope.harness.agent.gateway.channel.Channel;
import io.agentscope.harness.agent.gateway.channel.ChannelConfig;
import io.agentscope.harness.agent.gateway.channel.ChannelRouter;
import io.agentscope.harness.agent.gateway.channel.InboundMessage;
import io.agentscope.harness.agent.gateway.channel.OutboundAddress;
import io.agentscope.harness.agent.gateway.channel.RouteResult;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/**
 * Discord Gateway messaging adapter for Harness. This single-shard channel supports ordinary
 * DMs, guild messages and attachments; interactive approval callbacks are not part of this module.
 */
public final class DiscordChannel implements Channel {
    public static final String TYPE = "discord";
    private static final Logger log = LoggerFactory.getLogger(DiscordChannel.class);
    private final String channelId;
    private final ChannelConfig config;
    private final ChannelRouter router;
    private final InboundEventDeduplicator deduplicator;
    private final BotLoopGuard botLoopGuard = new BotLoopGuard();
    private final DiscordInboundMapper mapper;
    private final DiscordOutboundClient outbound;
    private final DiscordGatewayClient connection;
    private volatile Gateway gateway;
    private volatile Sinks.Many<DiscordInboundMapper.Envelope> inbox;
    private Disposable processing;

    private DiscordChannel(
            String channelId,
            ChannelConfig routing,
            DiscordChannelProperties properties,
            InboundEventDeduplicator deduplicator,
            AccessTokenStore tokenStore) {
        this.channelId = Objects.requireNonNull(channelId, "channelId");
        this.config = Objects.requireNonNull(routing, "routing");
        if (!channelId.equals(routing.channelId())) {
            throw new IllegalArgumentException("Channel id does not match routing configuration");
        }
        this.router = new ChannelRouter(routing.defaultAgentId());
        this.deduplicator = Objects.requireNonNull(deduplicator, "deduplicator");
        Objects.requireNonNull(tokenStore, "tokenStore");
        // Discord uses a fixed bot token, not an OAuth access-token refresh exchange.
        // Keep one cache slot per credential, just like the other channel adapters.
        CachedAccessToken configured = new CachedAccessToken(properties.botToken(), Long.MAX_VALUE);
        tokenStore.put(configured);
        Supplier<String> token =
                () -> {
                    CachedAccessToken cached = tokenStore.get();
                    return cached != null ? cached.value() : configured.value();
                };
        DiscordRestClient rest = new DiscordRestClient(properties, token);
        this.mapper = new DiscordInboundMapper(channelId, properties, rest);
        this.outbound = new DiscordOutboundClient(channelId, rest);
        this.connection = new DiscordGatewayClient(rest, token);
    }

    public static DiscordChannel fromProperties(
            String channelId, ChannelConfig routing, Map<String, Object> rawProperties) {
        return fromProperties(channelId, routing, rawProperties, new IdempotencyStore());
    }

    /** Supply a thread-safe deduplicator for replayed gateway events. */
    public static DiscordChannel fromProperties(
            String channelId,
            ChannelConfig routing,
            Map<String, Object> rawProperties,
            InboundEventDeduplicator deduplicator) {
        return fromProperties(
                channelId, routing, rawProperties, deduplicator, new InMemoryAccessTokenStore());
    }

    /**
     * Supply shared channel-common utilities. The token store is dedicated to this bot credential;
     * Discord's configured bot token does not expire through a platform refresh operation.
     */
    public static DiscordChannel fromProperties(
            String channelId,
            ChannelConfig routing,
            Map<String, Object> rawProperties,
            InboundEventDeduplicator deduplicator,
            AccessTokenStore tokenStore) {
        return new DiscordChannel(
                channelId,
                routing,
                DiscordChannelProperties.from(channelId, rawProperties),
                deduplicator,
                tokenStore);
    }

    @Override
    public String channelId() {
        return channelId;
    }

    @Override
    public ChannelConfig config() {
        return config;
    }

    @Override
    public void init(Gateway gateway) {
        if (this.gateway == null) {
            this.gateway = Objects.requireNonNull(gateway, "gateway");
        }
    }

    @Override
    public synchronized void start() {
        if (gateway == null) {
            throw new IllegalStateException("Discord channel has no gateway");
        }
        if (processing != null && !processing.isDisposed()) {
            return;
        }
        Sinks.Many<DiscordInboundMapper.Envelope> queue =
                Sinks.many().unicast().onBackpressureBuffer(new ArrayBlockingQueue<>(256));
        processing =
                queue.asFlux()
                        .publishOn(Schedulers.boundedElastic(), 1)
                        .concatMap(
                                envelope ->
                                        mapper.map(envelope)
                                                .flatMap(
                                                        message ->
                                                                dispatchTo(
                                                                        message, envelope.roomId()))
                                                .then()
                                                .onErrorResume(
                                                        error -> {
                                                            log.warn(
                                                                    "Discord message dispatch"
                                                                            + " failed");
                                                            return Mono.empty();
                                                        }))
                        .subscribe();
        inbox = queue;
        connection.start((event, botId) -> onMessage(queue, event, botId));
    }

    @Override
    public synchronized void stop() {
        inbox = null;
        connection.stop();
        if (processing != null) {
            processing.dispose();
            processing = null;
        }
    }

    private void onMessage(
            Sinks.Many<DiscordInboundMapper.Envelope> queue, JsonNode event, String botId) {
        if (queue != inbox) {
            return;
        }
        mapper.parse(event, botId)
                .ifPresent(
                        envelope -> {
                            if (!deduplicator.firstSeen(channelId + "|" + envelope.messageId())
                                    || !botLoopGuard.allow(envelope.peer().key())) {
                                return;
                            }
                            Sinks.EmitResult result = queue.tryEmitNext(envelope);
                            if (result == Sinks.EmitResult.FAIL_OVERFLOW) {
                                log.warn("Discord inbound queue is full");
                            }
                        });
    }

    @Override
    public Mono<Msg> dispatch(InboundMessage message) {
        return dispatchTo(message, null);
    }

    private Mono<Msg> dispatchTo(InboundMessage message, String platformRoom) {
        return Mono.defer(
                () -> {
                    Gateway g = gateway;
                    if (g == null) {
                        return Mono.error(
                                new IllegalStateException("Discord channel has no gateway"));
                    }
                    RouteResult route = router.resolveRoute(config, message);
                    return g.run(
                                    route.context(),
                                    message.messages(),
                                    route.outboundAddress(),
                                    message.runtimeContext(),
                                    message)
                            .flatMap(
                                    reply ->
                                            (platformRoom != null
                                                            ? outbound.sendToChannel(
                                                                    platformRoom, List.of(reply))
                                                            : outbound.send(
                                                                    route.outboundAddress(),
                                                                    List.of(reply)))
                                                    .thenReturn(reply));
                });
    }

    @Override
    public void deliver(OutboundAddress address, List<Msg> messages) {
        if (messages != null && !messages.isEmpty()) {
            outbound.send(address, messages)
                    .subscribe(
                            ignored -> {}, error -> log.warn("Discord outbound delivery failed"));
        }
    }
}
