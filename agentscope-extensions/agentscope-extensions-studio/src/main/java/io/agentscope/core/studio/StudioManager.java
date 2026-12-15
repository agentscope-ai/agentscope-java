/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.studio;

import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.tracing.Tracer;
import io.agentscope.core.tracing.TracerRegistry;
import io.agentscope.core.tracing.telemetry.TelemetryTracer;
import java.net.URI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * Central manager for AgentScope Studio integration.
 *
 * <p>This class provides a simplified API for initializing Studio integration and accessing
 * Studio clients. It manages the lifecycle of HTTP and WebSocket connections to Studio.
 *
 * <p>Usage example:
 * <pre>{@code
 * // Initialize Studio integration
 * StudioManager.init()
 *     .studioUrl("http://localhost:8000")
 *     .project("MyProject")
 *     .runName("experiment_001")
 *     .initialize()
 *     .block();
 *
 * // Create agent with Studio hook
 * ReActAgent agent = ReActAgent.builder()
 *     .name("Assistant")
 *     .model(model)
 *     .build();
 *
 * // Agent calls automatically send messages to Studio
 * agent.call(msg).block();
 * }</pre>
 */
public class StudioManager {
    private static final Logger logger = LoggerFactory.getLogger(StudioManager.class);

    private static volatile StudioConfig config;
    private static volatile StudioClient client;
    private static volatile StudioWebSocketClient wsClient;
    private static volatile StudioMessageHook messageHook;
    private static volatile Tracer studioTracer;
    private static StudioWebSocketClient initializingWsClient;

    private StudioManager() {
        // Private constructor to prevent instantiation
    }

    /**
     * Creates a new initialization builder.
     *
     * @return A new builder for configuring Studio integration
     */
    public static Builder init() {
        return new Builder();
    }

    /**
     * Gets the Studio HTTP client.
     *
     * @return The Studio HTTP client, or null if not initialized
     */
    public static StudioClient getClient() {
        return client;
    }

    /**
     * Gets the Studio WebSocket client.
     *
     * @return The Studio WebSocket client, or null if not initialized
     */
    public static StudioWebSocketClient getWebSocketClient() {
        return wsClient;
    }

    /**
     * Gets the Studio configuration.
     *
     * @return The Studio configuration, or null if not initialized
     */
    public static StudioConfig getConfig() {
        return config;
    }

    /**
     * Checks if Studio integration is initialized.
     *
     * @return true if Studio is initialized, false otherwise
     */
    public static boolean isInitialized() {
        return config != null && client != null;
    }

    /**
     * Shuts down Studio integration and releases resources.
     */
    public static synchronized void shutdown() {
        StudioClient closingClient = client;
        StudioWebSocketClient closingWsClient = wsClient;
        Tracer closingTracer = studioTracer;
        // Close can synchronously trigger subscribers that initialize a new Studio client.
        config = null;
        client = null;
        wsClient = null;
        initializingWsClient = null;
        studioTracer = null;
        if (messageHook != null) {
            messageHook.deactivate();
            AgentBase.removeSystemHook(messageHook);
        }
        if (closingClient != null) {
            closingClient.shutdown();
        }
        if (closingWsClient != null) {
            closingWsClient.close();
        }
        if (closingTracer != null) {
            if (!TracerRegistry.resetToNoop(closingTracer)) {
                closingTracer.shutdown();
            }
        }
    }

    /**
     * Registers the Studio message hook, reusing one instance so agents that copied it earlier
     * follow client changes instead of going stale.
     */
    static synchronized void registerMessageHook(StudioClient current) {
        if (current == null || client != current) {
            return;
        }
        if (messageHook == null) {
            messageHook = new StudioMessageHook(current);
        } else {
            messageHook.updateClient(current);
        }
        if (!AgentBase.hasSystemHook(messageHook)) {
            AgentBase.addSystemHook(messageHook);
        }
    }

    private static synchronized void cleanupInitialization(
            StudioClient initializedClient, StudioWebSocketClient initializedWsClient) {
        if (client == initializedClient) {
            shutdown();
        } else {
            initializedClient.shutdown();
            initializedWsClient.close();
        }
    }

    /**
     * Builder for configuring and initializing Studio integration.
     */
    public static class Builder {
        private final StudioConfig.Builder configBuilder;

        private Builder() {
            this.configBuilder = StudioConfig.builder();
        }

        /**
         * Sets the Studio URL.
         *
         * @param studioUrl The Studio server URL (e.g., "http://localhost:8000")
         * @return This builder
         */
        public Builder studioUrl(String studioUrl) {
            configBuilder.studioUrl(studioUrl);
            return this;
        }

        /**
         * Sets the tracing URL (defaults to {studioUrl}/v1/traces).
         *
         * @param tracingUrl The OpenTelemetry tracing endpoint URL
         * @return This builder
         */
        public Builder tracingUrl(String tracingUrl) {
            configBuilder.tracingUrl(tracingUrl);
            return this;
        }

        /**
         * Sets the project name.
         *
         * @param project The project name
         * @return This builder
         */
        public Builder project(String project) {
            configBuilder.project(project);
            return this;
        }

        /**
         * Sets the run name.
         *
         * @param runName The run name
         * @return This builder
         */
        public Builder runName(String runName) {
            configBuilder.runName(runName);
            return this;
        }

        /**
         * Sets the maximum number of HTTP request retries.
         *
         * @param maxRetries Maximum retry count (default: 3)
         * @return This builder
         */
        public Builder maxRetries(int maxRetries) {
            configBuilder.maxRetries(maxRetries);
            return this;
        }

        /**
         * Sets the number of WebSocket reconnection attempts.
         *
         * @param reconnectAttempts Maximum reconnection attempts (default: 3)
         * @return This builder
         */
        public Builder reconnectAttempts(int reconnectAttempts) {
            configBuilder.reconnectAttempts(reconnectAttempts);
            return this;
        }

        /**
         * Initializes Studio integration.
         *
         * <p>This method:
         * <ol>
         *   <li>Builds the configuration</li>
         *   <li>Creates HTTP and WebSocket clients</li>
         *   <li>Registers the run with Studio</li>
         *   <li>Establishes WebSocket connection</li>
         * </ol>
         *
         * @return A Mono that completes when initialization succeeds, or signals an
         *     IllegalStateException if shutdown or another initialization supersedes this attempt
         *     before activation
         */
        public Mono<Void> initialize() {
            return Mono.defer(
                            () -> {
                                StudioConfig initializedConfig = configBuilder.build();
                                StudioClient initializedClient =
                                        new StudioClient(initializedConfig);
                                StudioWebSocketClient initializedWsClient =
                                        new StudioWebSocketClient(initializedConfig);
                                synchronized (StudioManager.class) {
                                    StudioWebSocketClient superseded = initializingWsClient;
                                    initializingWsClient = initializedWsClient;
                                    config = initializedConfig;
                                    client = initializedClient;
                                    wsClient = initializedWsClient;
                                    if (superseded != null) {
                                        superseded.close();
                                    }
                                }
                                return initializedClient
                                        .registerRun()
                                        .doOnSuccess(
                                                v ->
                                                        logger.info(
                                                                "Registered run with Studio: {}",
                                                                initializedConfig.getRunId()))
                                        .then(
                                                Mono.defer(
                                                        () -> {
                                                            synchronized (StudioManager.class) {
                                                                if (client != initializedClient) {
                                                                    return Mono.error(
                                                                            new IllegalStateException(
                                                                                    "Studio"
                                                                                        + " initialization"
                                                                                        + " was aborted"));
                                                                }
                                                            }
                                                            return initializedWsClient
                                                                    .connect()
                                                                    .onErrorMap(
                                                                            IllegalStateException
                                                                                    .class,
                                                                            e ->
                                                                                    new IllegalStateException(
                                                                                            "Studio"
                                                                                                + " initialization"
                                                                                                + " was aborted",
                                                                                            e));
                                                        }))
                                        .doOnSuccess(
                                                v -> {
                                                    synchronized (StudioManager.class) {
                                                        if (client != initializedClient) {
                                                            throw new IllegalStateException(
                                                                    "Studio initialization was"
                                                                            + " aborted");
                                                        }
                                                        initializingWsClient = null;
                                                        registerMessageHook(initializedClient);
                                                        String traceEndpoint =
                                                                URI.create(
                                                                                        initializedConfig
                                                                                                .getStudioUrl())
                                                                                .getPath()
                                                                        + "/v1/traces";
                                                        if (initializedConfig.getTracingUrl()
                                                                != null) {
                                                            traceEndpoint =
                                                                    initializedConfig
                                                                            .getTracingUrl();
                                                        }
                                                        studioTracer =
                                                                TelemetryTracer.builder()
                                                                        .endpoint(traceEndpoint)
                                                                        .build();
                                                        TracerRegistry.register(studioTracer);
                                                        logger.info(
                                                                "Studio integration initialized"
                                                                        + " successfully");
                                                    }
                                                })
                                        .doFinally(
                                                signalType -> {
                                                    // Cancel must reach upstream before closing.
                                                    if (signalType == SignalType.CANCEL) {
                                                        cleanupInitialization(
                                                                initializedClient,
                                                                initializedWsClient);
                                                    }
                                                })
                                        .onErrorResume(
                                                e -> {
                                                    cleanupInitialization(
                                                            initializedClient, initializedWsClient);
                                                    return Mono.error(e);
                                                });
                            })
                    .doOnError(e -> logger.error("Failed to initialize Studio", e));
        }
    }
}
