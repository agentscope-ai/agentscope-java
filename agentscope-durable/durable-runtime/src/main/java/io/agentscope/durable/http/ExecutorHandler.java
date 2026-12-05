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

package io.agentscope.durable.http;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableProtocol.Endpoint;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.Executor;
import io.agentscope.durable.http.DurableWebFlux.InternalAuthorizer;
import java.util.Objects;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

final class ExecutorHandler {
    private final Executor executor;
    private final InternalAuthorizer authorizer;
    private final DurableWebFlux web;

    ExecutorHandler(Executor executor, InternalAuthorizer authorizer, DurableWebFlux web) {
        this.executor = Objects.requireNonNull(executor);
        this.authorizer = Objects.requireNonNull(authorizer);
        this.web = web;
    }

    RouterFunction<ServerResponse> routes(String path) {
        return RouterFunctions.route()
                .POST(
                        path,
                        request ->
                                web.handleJson(
                                        request,
                                        Endpoint.EXECUTOR,
                                        envelope -> invoke(request, envelope)))
                .build();
    }

    private Object invoke(ServerRequest http, JsonNode envelope) {
        String op = envelope.path("operation").asText();
        var payload = envelope.path("payload");
        var request =
                payload.has("request")
                        ? DurableJson.convert(payload.get("request"), ExecutionRequest.class)
                        : null;
        authorizer.authorize(http, op, request == null ? null : request.session());
        String handle = payload.path("handle").isTextual() ? payload.path("handle").asText() : null;
        return switch (op) {
            case "capabilities" -> executor.capabilities();
            case "output" ->
                    executor.output(
                            Objects.requireNonNull(request), payload.path("offset").asLong());
            case "start" -> executor.startExecution(Objects.requireNonNull(request));
            case "query" -> executor.query(Objects.requireNonNull(request), handle);
            case "cancel" -> executor.cancel(Objects.requireNonNull(request), handle);
            default ->
                    throw new DurableException(
                            DurableException.Code.INVALID, "Unknown executor operation");
        };
    }
}
