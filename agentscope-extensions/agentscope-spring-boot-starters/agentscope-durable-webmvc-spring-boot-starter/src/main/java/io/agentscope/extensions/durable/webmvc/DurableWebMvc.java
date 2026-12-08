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

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.Executor;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.SessionEventStream.PollStatus;
import io.agentscope.durable.http.DurableHttp;
import io.agentscope.durable.http.DurableHttpApi;
import io.agentscope.durable.http.DurableHttpApi.Authorizer;
import io.agentscope.durable.http.DurableHttpApi.InternalAuthorizer;
import io.agentscope.durable.http.DurableHttpResponse;
import io.agentscope.durable.http.DurableSseStream;
import io.agentscope.durable.http.ExecutorHandler;
import io.agentscope.durable.http.RemoteSubagentWebhookHandler;
import io.agentscope.durable.http.SessionBackendHandler;
import io.agentscope.durable.http.SseHandsExecutor;
import io.agentscope.durable.store.ObjectStore;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.context.request.async.WebAsyncUtils;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

/** Durable routes for Spring MVC hosts. */
public final class DurableWebMvc {
    private final AsyncTaskExecutor executor;
    private final Duration eventConnectionAge;
    private final Duration eventPollInterval;

    public DurableWebMvc(AsyncTaskExecutor executor) {
        this(executor, Duration.ofSeconds(30), Duration.ofMillis(250));
    }

    public DurableWebMvc(
            AsyncTaskExecutor executor, Duration eventConnectionAge, Duration eventPollInterval) {
        this.executor = Objects.requireNonNull(executor);
        if (eventConnectionAge.toMillis() < 1 || eventPollInterval.toMillis() < 1)
            throw new IllegalArgumentException("Positive stream intervals required");
        this.eventConnectionAge = eventConnectionAge;
        this.eventPollInterval = eventPollInterval;
    }

    /** Mount public Runtime operations and events together. */
    public RouterFunction<ServerResponse> publicApi(
            String apiPath,
            String eventsPath,
            DurableRuntime runtime,
            Authorizer<ServerRequest> authorizer,
            EventDeltaType... defaultDeltas) {
        return operations(apiPath, runtime, authorizer)
                .and(events(eventsPath, runtime, authorizer, defaultDeltas));
    }

    /** Mount versioned public Runtime operations. */
    public RouterFunction<ServerResponse> operations(
            String path, DurableRuntime runtime, Authorizer<ServerRequest> authorizer) {
        return routes().POST(
                        path,
                        request ->
                                handleJson(
                                        request,
                                        payload ->
                                                DurableHttpApi.invoke(
                                                        runtime,
                                                        request,
                                                        authorizer,
                                                        payload,
                                                        request.headers()
                                                                .header("Idempotency-Key"))))
                .build();
    }

    /** Mount replayable Session SSE, with optional default preview types. */
    public RouterFunction<ServerResponse> events(
            String path,
            DurableRuntime runtime,
            Authorizer<ServerRequest> authorizer,
            EventDeltaType... defaultDeltas) {
        var deltas = defaultDeltas.clone();
        return routes().GET(
                        path,
                        request ->
                                stream(
                                        wakeup ->
                                                DurableSseStream.session(
                                                        DurableHttpApi.events(
                                                                runtime,
                                                                request,
                                                                authorizer,
                                                                request.params(),
                                                                request.headers()
                                                                        .firstHeader(
                                                                                "Last-Event-ID"),
                                                                deltas),
                                                        wakeup,
                                                        eventConnectionAge,
                                                        eventPollInterval)))
                .build();
    }

    /** Mount the complete SessionBackend protocol on a trusted internal endpoint. */
    public RouterFunction<ServerResponse> backend(
            String path, SessionBackend backend, InternalAuthorizer<ServerRequest> authorizer) {
        var handler = new SessionBackendHandler(backend);
        return routes().POST(
                        path,
                        request ->
                                handleJson(
                                        request,
                                        envelope -> handler.invoke(request, authorizer, envelope)))
                .PUT(path, request -> upload(request, backend, authorizer))
                .GET(path, request -> download(request, backend, authorizer))
                .build();
    }

    /** Mount a remote Executor on a trusted internal endpoint. */
    public RouterFunction<ServerResponse> executor(
            String path, Executor executor, InternalAuthorizer<ServerRequest> authorizer) {
        var handler = new ExecutorHandler(executor);
        return routes().POST(
                        path,
                        request ->
                                handleJson(
                                        request,
                                        envelope -> handler.invoke(request, authorizer, envelope)))
                .build();
    }

    /** Mount a signed reconciliation endpoint on a parent deployment. */
    public RouterFunction<ServerResponse> webhook(
            String path, RemoteSubagentWebhookHandler webhook) {
        return routes().POST(path, request -> webhook(request, webhook)).build();
    }

    /** Mount one private route for a registered Brain executor. */
    public RouterFunction<ServerResponse> hands(
            String path, SseHandsExecutor executor, InternalAuthorizer<ServerRequest> authorizer) {
        var endpoint = executor.endpoint();
        String base = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        return routes().GET(
                        base + "/commands/stream",
                        request ->
                                stream(
                                        wakeup -> {
                                            authorizer.authorize(request, "stream", null);
                                            return DurableSseStream.hands(endpoint, wakeup);
                                        }))
                .POST(
                        base + "/receipts",
                        request -> handsPost(request, "receipt", authorizer, endpoint::acknowledge))
                .POST(
                        base + "/events",
                        request -> handsPost(request, "event", authorizer, endpoint::receive))
                .build();
    }

    private static SessionBackendHandler.ObjectRequest objectRequest(
            ServerRequest request, InternalAuthorizer<ServerRequest> authorizer, String operation) {
        return SessionBackendHandler.objectRequest(
                request,
                authorizer,
                operation,
                request.headers().firstHeader("X-Durable-Version"),
                request.headers().firstHeader("X-Durable-Object"));
    }

    private ServerResponse handleJson(ServerRequest request, Function<JsonNode, Object> operation)
            throws IOException {
        return result(operation.apply(body(request)));
    }

    private ServerResponse handsPost(
            ServerRequest request,
            String operation,
            InternalAuthorizer<ServerRequest> authorizer,
            BiFunction<JsonNode, Consumer<SessionKey>, Boolean> handler)
            throws IOException {
        authorizer.authorize(request, operation, null);
        return result(
                handler.apply(
                        body(request),
                        session -> authorizer.authorize(request, operation, session)));
    }

    private JsonNode body(ServerRequest request) throws IOException {
        return DurableJson.parse(
                new String(
                        readBody(
                                request,
                                DurableHttp.MAX_REQUEST_BYTES,
                                "Request exceeds size limit"),
                        StandardCharsets.UTF_8));
    }

    private byte[] readBody(ServerRequest request, int limit, String message) throws IOException {
        if (request.servletRequest().getContentLengthLong() > limit)
            throw new IllegalArgumentException(message);
        byte[] bytes = request.servletRequest().getInputStream().readNBytes(limit + 1);
        if (bytes.length > limit) throw new IllegalArgumentException(message);
        return bytes;
    }

    private ServerResponse upload(
            ServerRequest request,
            SessionBackend backend,
            InternalAuthorizer<ServerRequest> authorizer)
            throws IOException {
        var metadata = objectRequest(request, authorizer, "putObject");
        return result(
                backend.putObject(
                        metadata.session(),
                        readBody(request, ObjectStore.MAX_BYTES, "Object exceeds size limit")));
    }

    private ServerResponse download(
            ServerRequest request,
            SessionBackend backend,
            InternalAuthorizer<ServerRequest> authorizer) {
        var metadata = objectRequest(request, authorizer, "readObject");
        return ServerResponse.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .cacheControl(CacheControl.noStore())
                .body(backend.readObject(metadata.session(), metadata.reference()));
    }

    private ServerResponse webhook(ServerRequest request, RemoteSubagentWebhookHandler hook)
            throws IOException {
        var bytes =
                readBody(request, RemoteSubagentWebhookHandler.MAX_BODY, "Webhook body too large");
        hook.receive(
                request.headers().firstHeader("webhook-id"),
                request.headers().firstHeader("webhook-timestamp"),
                request.headers().firstHeader("webhook-signature"),
                bytes);
        return ServerResponse.noContent().build();
    }

    private ServerResponse stream(Function<Runnable, DurableSseStream> open) {
        return ServerResponse.ok()
                .build(
                        (request, response) -> {
                            var result = new DeferredResult<ServerResponse>();
                            var writer =
                                    new FutureTask<Void>(
                                            () -> {
                                                try {
                                                    result.setResult(writeStream(response, open));
                                                } catch (Exception failure) {
                                                    result.setErrorResult(failure);
                                                }
                                                return null;
                                            });
                            result.onTimeout(
                                    () -> {
                                        writer.cancel(true);
                                        result.setResult(null);
                                    });
                            result.onCompletion(() -> writer.cancel(true));
                            WebAsyncUtils.getAsyncManager(request)
                                    .startDeferredResultProcessing(result);
                            try {
                                executor.execute(writer);
                            } catch (TaskRejectedException busy) {
                                result.setResult(json(DurableHttpResponse.error(busy)));
                            }
                            return null;
                        });
    }

    private ServerResponse writeStream(
            HttpServletResponse response, Function<Runnable, DurableSseStream> open)
            throws Exception {
        var changes = new ArrayBlockingQueue<Boolean>(1);
        try (var stream = open.apply(() -> changes.offer(true))) {
            response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
            response.setHeader("Cache-Control", "no-cache");
            response.setHeader("X-Accel-Buffering", "no");
            var output = response.getOutputStream();
            long deadline = System.nanoTime() + stream.connectionAge().toNanos();
            while (System.nanoTime() < deadline) {
                changes.clear();
                var batch = stream.poll();
                if (batch.bytes().length > 0) {
                    output.write(batch.bytes());
                    output.flush();
                }
                if (batch.status() == PollStatus.CLOSED) break;
                if (batch.status() == PollStatus.IDLE)
                    changes.poll(
                            Math.min(stream.pollInterval().toNanos(), deadline - System.nanoTime()),
                            TimeUnit.NANOSECONDS);
            }
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception failure) {
            if (response.isCommitted()) throw failure;
            return json(DurableHttpResponse.error(failure));
        }
    }

    private static RouterFunctions.Builder routes() {
        return RouterFunctions.route()
                .onError(
                        Exception.class,
                        (error, request) -> json(DurableHttpResponse.error(error)));
    }

    private static ServerResponse result(Object value) {
        return json(DurableHttpResponse.result(value));
    }

    private static ServerResponse json(DurableHttpResponse reply) {
        return ServerResponse.status(reply.status())
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .body(reply.body());
    }
}
