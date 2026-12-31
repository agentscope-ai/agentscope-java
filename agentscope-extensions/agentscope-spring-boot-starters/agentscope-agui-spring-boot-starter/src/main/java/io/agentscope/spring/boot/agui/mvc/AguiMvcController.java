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
package io.agentscope.spring.boot.agui.mvc;

import io.agentscope.core.agui.AguiException;
import io.agentscope.core.agui.adapter.AguiAdapterConfig;
import io.agentscope.core.agui.adapter.AguiAgentAdapterFactory;
import io.agentscope.core.agui.encoder.AguiEventEncoder;
import io.agentscope.core.agui.event.AguiEvent;
import io.agentscope.core.agui.model.RunAgentInput;
import io.agentscope.core.agui.processor.AguiRequestProcessor;
import io.agentscope.core.agui.registry.AguiAgentRegistry;
import io.agentscope.core.agui.runtime.AguiRuntimeContextRequest;
import io.agentscope.core.agui.runtime.AguiRuntimeContextResolver;
import io.agentscope.spring.boot.agui.common.DefaultAgentResolver;
import io.agentscope.spring.boot.agui.common.ThreadSessionManager;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConversionException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;
import reactor.core.publisher.BaseSubscriber;

/**
 * MVC controller for AG-UI protocol requests.
 *
 * <p>This controller processes AG-UI run requests and returns Server-Sent Events (SSE)
 * streams with AG-UI protocol events using Spring MVC's {@link SseEmitter}.
 *
 * <p><b>Agent ID Resolution Priority:</b>
 * <ol>
 *   <li>URL path variable: {@code /agui/run/{agentId}}</li>
 *   <li>HTTP header: configurable via {@code agentIdHeader} (default: X-Agent-Id)</li>
 *   <li>forwardedProps.agentId in request body</li>
 *   <li>config.defaultAgentId</li>
 *   <li>"default"</li>
 * </ol>
 *
 * <p><b>Usage:</b>
 * <pre>{@code
 * AguiMvcController controller = AguiMvcController.builder()
 *     .agentRegistry(registry)
 *     .config(AguiAdapterConfig.defaultConfig())
 *     .agentIdHeader("X-Agent-Id")
 *     .build();
 * }</pre>
 */
public class AguiMvcController {

    private static final Logger logger = LoggerFactory.getLogger(AguiMvcController.class);

    private static final String DEFAULT_AGENT_ID_HEADER = "X-Agent-Id";

    private final AguiRequestProcessor processor;
    private final AguiEventEncoder encoder;
    private final String agentIdHeader;
    private final long sseTimeout;
    private final boolean interruptOnDisconnect;
    private final BooleanSupplier streamToolCallResultJson;
    private final ExecutorService executorService;

    private AguiMvcController(Builder builder) {
        this.processor =
                builder.requestProcessor != null
                        ? builder.requestProcessor
                        : AguiRequestProcessor.builder()
                                .agentResolver(
                                        DefaultAgentResolver.builder()
                                                .registry(builder.registry)
                                                .sessionManager(builder.sessionManager)
                                                .serverSideMemory(builder.serverSideMemory)
                                                .build())
                                .config(
                                        builder.config != null
                                                ? builder.config
                                                : AguiAdapterConfig.defaultConfig())
                                .adapterFactory(builder.adapterFactory)
                                .runtimeContextResolver(builder.runtimeContextResolver)
                                .build();
        this.encoder = new AguiEventEncoder();
        this.agentIdHeader =
                builder.agentIdHeader != null ? builder.agentIdHeader : DEFAULT_AGENT_ID_HEADER;
        this.sseTimeout = builder.sseTimeout > 0 ? builder.sseTimeout : 600000L;
        this.interruptOnDisconnect = builder.interruptOnDisconnect;
        this.streamToolCallResultJson =
                builder.streamToolCallResultJson != null
                        ? builder.streamToolCallResultJson
                        : () -> false;
        this.executorService = Executors.newCachedThreadPool();
    }

    /**
     * Handle an AG-UI run request.
     *
     * @param input The run agent input
     * @param headerAgentId The agent ID from HTTP header (may be null)
     * @return An SseEmitter for streaming AG-UI events
     */
    public SseEmitter handle(RunAgentInput input, String headerAgentId) {
        return handle(input, headerAgentId, null);
    }

    /**
     * Handle an AG-UI run request.
     *
     * @param input The run agent input
     * @param headerAgentId The agent ID from HTTP header (may be null)
     * @param request The native servlet request (may be null)
     * @return An SseEmitter for streaming AG-UI events
     */
    public SseEmitter handle(
            RunAgentInput input, String headerAgentId, HttpServletRequest request) {
        return handleInternal(input, headerAgentId, null, request);
    }

    /**
     * Handle an AG-UI run request with agent ID in the URL path.
     *
     * @param input The run agent input
     * @param headerAgentId The agent ID from HTTP header (may be null)
     * @param pathAgentId The agent ID from URL path variable
     * @return An SseEmitter for streaming AG-UI events
     */
    public SseEmitter handleWithAgentId(
            RunAgentInput input, String headerAgentId, String pathAgentId) {
        return handleWithAgentId(input, headerAgentId, pathAgentId, null);
    }

    /**
     * Handle an AG-UI run request with agent ID in the URL path.
     *
     * @param input The run agent input
     * @param headerAgentId The agent ID from HTTP header (may be null)
     * @param pathAgentId The agent ID from URL path variable
     * @param request The native servlet request (may be null)
     * @return An SseEmitter for streaming AG-UI events
     */
    public SseEmitter handleWithAgentId(
            RunAgentInput input,
            String headerAgentId,
            String pathAgentId,
            HttpServletRequest request) {
        return handleInternal(input, headerAgentId, pathAgentId, request);
    }

    private SseEmitter handleInternal(
            RunAgentInput input,
            String headerAgentId,
            String pathAgentId,
            HttpServletRequest request) {
        SseEmitter emitter = new SseEmitter(sseTimeout);
        String threadId = input.getThreadId();
        String runId = input.getRunId();

        executorService.submit(
                () -> {
                    try {
                        final boolean streamRawToolCallResultJson =
                                streamToolCallResultJson.getAsBoolean();
                        // Process request - returns both agent and event stream
                        AguiRequestProcessor.ProcessResult result =
                                processor.process(
                                        runtimeContextRequest(
                                                input, headerAgentId, pathAgentId, request));
                        BaseSubscriber<AguiEvent> subscription =
                                new BaseSubscriber<>() {
                                    @Override
                                    protected void hookOnNext(AguiEvent event) {
                                        final boolean sent;
                                        try {
                                            sent =
                                                    sendEvent(
                                                            emitter,
                                                            event,
                                                            streamRawToolCallResultJson);
                                        } catch (RuntimeException encodingFailure) {
                                            logger.error(
                                                    "Failed to encode AG-UI event for run {}: {}",
                                                    runId,
                                                    encodingFailure.getMessage(),
                                                    encodingFailure);
                                            completeWithEncodingFailure(
                                                    emitter,
                                                    result,
                                                    threadId,
                                                    this,
                                                    encodingFailure);
                                            return;
                                        }
                                        if (sent || !interruptOnDisconnect) {
                                            return;
                                        }
                                        logger.info(
                                                "SSE event send failed for run {}, interrupting"
                                                        + " agent",
                                                runId);
                                        interruptAndCancel(result, threadId, this);
                                    }

                                    @Override
                                    protected void hookOnError(Throwable error) {
                                        logger.error(
                                                "Error during AG-UI run: {}", error.getMessage());
                                        sendErrorAndComplete(
                                                emitter, threadId, runId, error.getMessage());
                                    }

                                    @Override
                                    protected void hookOnComplete() {
                                        try {
                                            emitter.complete();
                                        } catch (Exception e) {
                                            logger.debug(
                                                    "Error completing emitter: {}", e.getMessage());
                                        }
                                    }
                                };

                        // Set up callbacks for client disconnect handling
                        // using the same agent instance from the result
                        emitter.onCompletion(
                                () -> logger.debug("SSE connection completed for run {}", runId));
                        emitter.onTimeout(
                                () -> {
                                    if (interruptOnDisconnect) {
                                        logger.info(
                                                "SSE connection timed out for run {}, interrupting"
                                                        + " agent",
                                                runId);
                                        interruptAndCancel(result, threadId, subscription);
                                    } else {
                                        logger.info(
                                                "SSE connection timed out for run {}, agent"
                                                        + " continues running",
                                                runId);
                                    }
                                });
                        emitter.onError(
                                (ex) -> {
                                    if (interruptOnDisconnect) {
                                        logger.info(
                                                "SSE connection error for run {}: {}, interrupting"
                                                        + " agent",
                                                runId,
                                                ex.getMessage());
                                        interruptAndCancel(result, threadId, subscription);
                                    } else {
                                        logger.info(
                                                "SSE connection error for run {}: {}, agent"
                                                        + " continues running",
                                                runId,
                                                ex.getMessage());
                                    }
                                });

                        // Subscribe to event stream from the same result
                        // The subscriber is created before disconnect callbacks are registered so
                        // cancellation is safe even if the client disconnects before subscribe().
                        result.events().subscribe(subscription);

                    } catch (AguiException.AgentNotFoundException e) {
                        logger.error("Agent not found: {}", e.getMessage());
                        sendErrorAndComplete(emitter, threadId, runId, e.getMessage());
                    } catch (Exception e) {
                        logger.error("Error processing AG-UI request: {}", e.getMessage());
                        sendErrorAndComplete(emitter, threadId, runId, e.getMessage());
                    }
                });

        return emitter;
    }

    private static void interruptAndCancel(
            AguiRequestProcessor.ProcessResult result, String threadId, Disposable subscription) {
        try {
            result.interrupt(threadId);
        } finally {
            subscription.dispose();
        }
    }

    private static void completeWithEncodingFailure(
            SseEmitter emitter,
            AguiRequestProcessor.ProcessResult result,
            String threadId,
            Disposable subscription,
            RuntimeException failure) {
        // A streamed frame may already hold partial bytes, so appending error/RUN_FINISHED frames
        // would corrupt the SSE stream; fail the emitter instead.
        try {
            emitter.completeWithError(failure);
        } finally {
            interruptAndCancel(result, threadId, subscription);
        }
    }

    private AguiRuntimeContextRequest<HttpServletRequest> runtimeContextRequest(
            RunAgentInput input,
            String headerAgentId,
            String pathAgentId,
            HttpServletRequest request) {
        return AguiRuntimeContextRequest.<HttpServletRequest>builder()
                .input(input)
                .headerAgentId(headerAgentId)
                .pathAgentId(pathAgentId)
                .transport(AguiRuntimeContextRequest.Transport.MVC)
                .method(request != null ? request.getMethod() : null)
                .path(request != null ? request.getRequestURI() : null)
                .headers(headers(request))
                .queryParams(queryParams(request))
                .nativeRequest(request)
                .build();
    }

    private static Map<String, List<String>> headers(HttpServletRequest request) {
        if (request == null) {
            return Map.of();
        }
        Map<String, List<String>> headers = new LinkedHashMap<>();
        for (String name : Collections.list(request.getHeaderNames())) {
            headers.put(name, Collections.list(request.getHeaders(name)));
        }
        return headers;
    }

    private static Map<String, List<String>> queryParams(HttpServletRequest request) {
        if (request == null) {
            return Map.of();
        }
        Map<String, List<String>> queryParams = new LinkedHashMap<>();
        request.getParameterMap().forEach((name, values) -> queryParams.put(name, List.of(values)));
        return queryParams;
    }

    private boolean sendEvent(
            SseEmitter emitter, AguiEvent event, boolean streamRawToolCallResultJson) {
        try {
            // TOOL_CALL_RESULT can carry a whole tool output; stream it straight into the
            // response instead of materializing intermediate JSON strings and byte arrays.
            Object data =
                    streamRawToolCallResultJson && event instanceof AguiEvent.ToolCallResult
                            ? new RawSseJson(event)
                            : encoder.encodeToJson(event);
            emitter.send(SseEmitter.event().data(data, MediaType.APPLICATION_JSON));
            return true;
        } catch (IOException e) {
            logger.debug("Failed to send SSE event: {}", e.getMessage());
            return false;
        } catch (RuntimeException e) {
            // Spring wraps converter failures in IllegalStateException (or lets an encoding
            // exception escape); report them like encoder failures rather than as a disconnect.
            if (isEncodingFailure(e)) {
                if (e instanceof AguiException.EncodingException) {
                    throw (AguiException.EncodingException) e;
                }
                throw new AguiException.EncodingException(
                        "Failed to encode AG-UI event to JSON", e);
            }
            if (e instanceof IllegalStateException) {
                logger.debug("Failed to send SSE event: {}", e.getMessage());
                return false;
            }
            throw e;
        }
    }

    private static boolean isEncodingFailure(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof HttpMessageConversionException
                    || current instanceof AguiException.EncodingException
                    || current instanceof UnsupportedOperationException) {
                return true;
            }
        }
        return false;
    }

    private void sendErrorAndComplete(
            SseEmitter emitter, String threadId, String runId, String errorMessage) {
        try {
            String errorJson =
                    encoder.encodeToJson(
                            new AguiEvent.Raw(
                                    threadId,
                                    runId,
                                    Map.of(
                                            "error",
                                            errorMessage != null
                                                    ? errorMessage
                                                    : "Unknown error")));
            String finishJson = encoder.encodeToJson(new AguiEvent.RunFinished(threadId, runId));
            emitter.send(SseEmitter.event().data(errorJson, MediaType.APPLICATION_JSON));
            emitter.send(SseEmitter.event().data(finishJson, MediaType.APPLICATION_JSON));
            emitter.complete();
        } catch (Exception e) {
            logger.debug("Failed to send error event: {}", e.getMessage());
            try {
                emitter.completeWithError(e);
            } catch (Exception ex) {
                logger.debug("Failed to complete emitter with error: {}", ex.getMessage());
            }
        }
    }

    /**
     * Get the agent ID header name.
     *
     * @return The header name
     */
    public String getAgentIdHeader() {
        return agentIdHeader;
    }

    /**
     * Creates a new builder for AguiMvcController.
     *
     * @return A new builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /** Builder for AguiMvcController. */
    public static class Builder {

        private AguiAgentRegistry registry;
        private ThreadSessionManager sessionManager;
        private AguiAdapterConfig config;
        private boolean serverSideMemory = false;
        private String agentIdHeader;
        private long sseTimeout = 600000L;
        private boolean interruptOnDisconnect = true;
        private BooleanSupplier streamToolCallResultJson;
        private AguiRuntimeContextResolver runtimeContextResolver;
        private AguiAgentAdapterFactory adapterFactory;
        private AguiRequestProcessor requestProcessor;

        /**
         * Set a custom request processor instead of constructing the default processor.
         *
         * <p>When set, {@link #agentRegistry}, {@link #sessionManager}, {@link #serverSideMemory},
         * {@link #config}, {@link #adapterFactory}, and {@link #runtimeContextResolver} are ignored;
         * configure their equivalents on the supplied processor. A registry is not required.
         * Passing {@code null} restores default processor construction.
         *
         * @param requestProcessor The custom processor, or {@code null} to use the default
         * @return This builder
         */
        public Builder requestProcessor(AguiRequestProcessor requestProcessor) {
            this.requestProcessor = requestProcessor;
            return this;
        }

        /**
         * Set the agent registry.
         *
         * @param registry The agent registry
         * @return This builder
         */
        public Builder agentRegistry(AguiAgentRegistry registry) {
            this.registry = registry;
            return this;
        }

        /**
         * Set the thread session manager for server-side memory support.
         *
         * @param sessionManager The session manager
         * @return This builder
         */
        public Builder sessionManager(ThreadSessionManager sessionManager) {
            this.sessionManager = sessionManager;
            return this;
        }

        /**
         * Enable or disable server-side memory management.
         *
         * @param enabled Whether to enable server-side memory
         * @return This builder
         */
        public Builder serverSideMemory(boolean enabled) {
            this.serverSideMemory = enabled;
            return this;
        }

        /**
         * Set the adapter configuration.
         *
         * @param config The adapter configuration
         * @return This builder
         */
        public Builder config(AguiAdapterConfig config) {
            this.config = config;
            return this;
        }

        /**
         * Set the HTTP header name to read agent ID from.
         *
         * @param agentIdHeader The header name (default: X-Agent-Id)
         * @return This builder
         */
        public Builder agentIdHeader(String agentIdHeader) {
            this.agentIdHeader = agentIdHeader;
            return this;
        }

        /**
         * Set the SSE timeout in milliseconds.
         *
         * @param sseTimeout The timeout value
         * @return This builder
         */
        public Builder sseTimeout(long sseTimeout) {
            this.sseTimeout = sseTimeout;
            return this;
        }

        /**
         * Set whether to interrupt the agent when the client disconnects.
         *
         * @param interruptOnDisconnect whether to interrupt the agent
         * @return This builder
         */
        public Builder interruptOnDisconnect(boolean interruptOnDisconnect) {
            this.interruptOnDisconnect = interruptOnDisconnect;
            return this;
        }

        /**
         * Stream {@code TOOL_CALL_RESULT} events through the raw SSE JSON converter instead of
         * pre-serializing them. Requires {@link RawSseJsonHttpMessageConverter} to be registered
         * with Spring MVC; the AG-UI MVC auto-configuration enables this together with the
         * converter.
         */
        Builder streamToolCallResultJson(boolean streamToolCallResultJson) {
            this.streamToolCallResultJson = () -> streamToolCallResultJson;
            return this;
        }

        /**
         * Enable streaming {@code TOOL_CALL_RESULT} JSON when {@code availability} reports that
         * the raw SSE JSON converter is installed in Spring MVC; checked per request.
         */
        Builder streamToolCallResultJson(BooleanSupplier availability) {
            this.streamToolCallResultJson = availability != null ? availability : () -> false;
            return this;
        }

        /**
         * Set the runtime context resolver.
         *
         * @param runtimeContextResolver The resolver used for each request
         * @return This builder
         */
        public Builder runtimeContextResolver(AguiRuntimeContextResolver runtimeContextResolver) {
            this.runtimeContextResolver = runtimeContextResolver;
            return this;
        }

        /**
         * Set the adapter factory.
         *
         * @param adapterFactory The factory used to create per-request adapters
         * @return This builder
         */
        public Builder adapterFactory(AguiAgentAdapterFactory adapterFactory) {
            this.adapterFactory = adapterFactory;
            return this;
        }

        /**
         * Build the controller.
         *
         * @return The built controller
         * @throws IllegalStateException if neither a custom processor nor a registry is set
         */
        public AguiMvcController build() {
            if (requestProcessor == null && registry == null) {
                throw new IllegalStateException("Agent registry must be set");
            }
            return new AguiMvcController(this);
        }
    }
}
