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

package io.agentscope.core.a2a.server.transport.jsonrpc;

import com.google.gson.JsonElement;
import org.a2aproject.sdk.compat03.conversion.ErrorConverter_v0_3;
import org.a2aproject.sdk.compat03.conversion.mappers.domain.EventKindMapper_v0_3;
import org.a2aproject.sdk.compat03.conversion.mappers.domain.StreamingEventKindMapper_v0_3;
import org.a2aproject.sdk.compat03.conversion.mappers.domain.TaskMapper_v0_3;
import org.a2aproject.sdk.compat03.conversion.mappers.params.CancelTaskParamsMapper_v0_3;
import org.a2aproject.sdk.compat03.conversion.mappers.params.MessageSendParamsMapper_v0_3;
import org.a2aproject.sdk.compat03.conversion.mappers.params.TaskIdParamsMapper_v0_3;
import org.a2aproject.sdk.compat03.conversion.mappers.params.TaskQueryParamsMapper_v0_3;
import org.a2aproject.sdk.compat03.json.JsonUtil_v0_3;
import org.a2aproject.sdk.compat03.spec.CancelTaskRequest_v0_3;
import org.a2aproject.sdk.compat03.spec.CancelTaskResponse_v0_3;
import org.a2aproject.sdk.compat03.spec.GetTaskRequest_v0_3;
import org.a2aproject.sdk.compat03.spec.GetTaskResponse_v0_3;
import org.a2aproject.sdk.compat03.spec.JSONRPCErrorResponse_v0_3;
import org.a2aproject.sdk.compat03.spec.JSONRPCResponse_v0_3;
import org.a2aproject.sdk.compat03.spec.SendMessageRequest_v0_3;
import org.a2aproject.sdk.compat03.spec.SendMessageResponse_v0_3;
import org.a2aproject.sdk.compat03.spec.SendStreamingMessageRequest_v0_3;
import org.a2aproject.sdk.compat03.spec.SendStreamingMessageResponse_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskResubscriptionRequest_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskStatusUpdateEvent_v0_3;
import org.a2aproject.sdk.compat03.transport.jsonrpc.handler.JSONRPCRequestDecoder_v0_3;
import org.a2aproject.sdk.jsonrpc.common.wrappers.A2ARequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.A2AResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.CancelTaskRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.CancelTaskResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.GetTaskResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendMessageRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendMessageResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageRequest;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageResponse;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SubscribeToTaskRequest;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.MethodNotFoundError;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.VersionNotSupportedError;

/** Translates the 0.3 wire format at the boundary of the existing 1.0 JSON-RPC handler. */
final class LegacyJsonRpc {

    private LegacyJsonRpc() {}

    static boolean matches(JsonElement method) {
        if (method == null || !method.isJsonPrimitive()) {
            return false;
        }
        return switch (method.getAsString()) {
            case SendMessageRequest_v0_3.METHOD,
                    SendStreamingMessageRequest_v0_3.METHOD,
                    GetTaskRequest_v0_3.METHOD,
                    CancelTaskRequest_v0_3.METHOD,
                    TaskResubscriptionRequest_v0_3.METHOD ->
                    true;
            default -> false;
        };
    }

    static A2ARequest<?> decode(String body, String version, Object id) {
        // 0.3 normally sends no version header. Never downgrade an explicitly versioned call.
        if (version != null && !version.matches("0\\.3(\\.[0-9]+)?")) {
            throw new VersionNotSupportedError(null, null, null);
        }
        var result = JSONRPCRequestDecoder_v0_3.decode(body);
        if (result instanceof JSONRPCRequestDecoder_v0_3.DecodeFailure failure) {
            var error = failure.error();
            throw new A2AError(error.getCode(), error.getMessage(), null);
        }
        var decoded = (JSONRPCRequestDecoder_v0_3.DecodedRequest) result;
        var request = decoded.request();
        if (request.getParams() == null) {
            throw new InvalidParamsError();
        }
        try {
            if (request instanceof SendMessageRequest_v0_3 send) {
                return new SendMessageRequest(
                        id, MessageSendParamsMapper_v0_3.INSTANCE.toV10(send.getParams()));
            }
            if (request instanceof SendStreamingMessageRequest_v0_3 send) {
                return new SendStreamingMessageRequest(
                        id, MessageSendParamsMapper_v0_3.INSTANCE.toV10(send.getParams()));
            }
            if (request instanceof GetTaskRequest_v0_3 get) {
                return new GetTaskRequest(
                        id, TaskQueryParamsMapper_v0_3.INSTANCE.toV10(get.getParams()));
            }
            if (request instanceof CancelTaskRequest_v0_3 cancel) {
                return new CancelTaskRequest(
                        id, CancelTaskParamsMapper_v0_3.INSTANCE.toV10(cancel.getParams()));
            }
            if (request instanceof TaskResubscriptionRequest_v0_3 subscribe) {
                return new SubscribeToTaskRequest(
                        id, TaskIdParamsMapper_v0_3.INSTANCE.toV10(subscribe.getParams()));
            }
            throw new MethodNotFoundError();
        } catch (IllegalArgumentException e) {
            throw new InvalidParamsError();
        }
    }

    static String write(A2AResponse<?> response) {
        Object id = response.getId();
        JSONRPCResponse_v0_3<?> legacy;
        if (response.getError() != null) {
            legacy =
                    new JSONRPCErrorResponse_v0_3(
                            id, ErrorConverter_v0_3.convertA2AError(response.getError()));
        } else if (response instanceof SendMessageResponse send) {
            legacy =
                    new SendMessageResponse_v0_3(
                            id, EventKindMapper_v0_3.INSTANCE.fromV10(send.getResult()));
        } else if (response instanceof SendStreamingMessageResponse stream) {
            var event = StreamingEventKindMapper_v0_3.INSTANCE.fromV10(stream.getResult());
            // A 0.3 final flag ends the stream, including when the task awaits input or auth.
            if (event instanceof TaskStatusUpdateEvent_v0_3 status
                    && stream.getResult() instanceof TaskStatusUpdateEvent update
                    && update.status().state().isInterrupted()) {
                event = new TaskStatusUpdateEvent_v0_3.Builder(status).isFinal(true).build();
            }
            legacy = new SendStreamingMessageResponse_v0_3(id, event);
        } else if (response instanceof GetTaskResponse get) {
            legacy =
                    new GetTaskResponse_v0_3(id, TaskMapper_v0_3.INSTANCE.fromV10(get.getResult()));
        } else if (response instanceof CancelTaskResponse cancel) {
            legacy =
                    new CancelTaskResponse_v0_3(
                            id, TaskMapper_v0_3.INSTANCE.fromV10(cancel.getResult()));
        } else {
            throw new IllegalArgumentException("Unsupported A2A 0.3 response");
        }
        return JsonUtil_v0_3.OBJECT_MAPPER.toJson(legacy);
    }
}
