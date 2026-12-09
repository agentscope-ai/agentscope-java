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

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Versioned JSON reply shared by Durable HTTP adapters. */
public record DurableHttpResponse(int status, byte[] body) {
    public static DurableHttpResponse result(Object value) {
        return json(
                200, Map.of("version", DurableHttp.VERSION, "result", DurableJson.value(value)));
    }

    public static DurableHttpResponse error(Throwable error) {
        var code =
                error instanceof DurableException durable && durable.code() != null
                        ? durable.code()
                        : error instanceof IllegalArgumentException
                                        || error instanceof SecurityException
                                ? DurableException.Code.INVALID
                                : DurableException.Code.UNAVAILABLE;
        int status =
                error instanceof SecurityException
                        ? 403
                        : switch (code) {
                            case NOT_FOUND -> 404;
                            case CONFLICT, FENCED -> 409;
                            case CURSOR_EXPIRED -> 410;
                            case UNAVAILABLE -> 503;
                            default -> 400;
                        };
        String message =
                error instanceof DurableException && error.getMessage() != null
                        ? error.getMessage()
                        : error instanceof SecurityException
                                ? "Access denied"
                                : code == DurableException.Code.UNAVAILABLE
                                        ? "Durable operation outcome is unconfirmed"
                                        : "Invalid request";
        return json(
                status,
                Map.of("version", DurableHttp.VERSION, "code", code.name(), "message", message));
    }

    private static DurableHttpResponse json(int status, Object value) {
        return new DurableHttpResponse(
                status, DurableJson.value(value).toString().getBytes(StandardCharsets.UTF_8));
    }
}
