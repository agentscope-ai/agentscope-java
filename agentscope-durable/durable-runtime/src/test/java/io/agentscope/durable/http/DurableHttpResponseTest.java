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

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class DurableHttpResponseTest {

    @Test
    void errorFallsBackWhenDurableExceptionMessageIsNull() {
        var invalid =
                DurableHttpResponse.error(
                        new DurableException(DurableException.Code.INVALID, null));
        assertEquals(400, invalid.status());
        var invalidBody = DurableJson.parse(new String(invalid.body(), StandardCharsets.UTF_8));
        assertEquals(DurableHttp.VERSION, invalidBody.path("version").asText());
        assertEquals("INVALID", invalidBody.path("code").asText());
        assertEquals("Invalid request", invalidBody.path("message").asText());

        var unavailable =
                DurableHttpResponse.error(
                        new DurableException(
                                DurableException.Code.UNAVAILABLE,
                                null,
                                new RuntimeException("boom")));
        assertEquals(503, unavailable.status());
        var unavailableBody =
                DurableJson.parse(new String(unavailable.body(), StandardCharsets.UTF_8));
        assertEquals("UNAVAILABLE", unavailableBody.path("code").asText());
        assertEquals(
                "Durable operation outcome is unconfirmed",
                unavailableBody.path("message").asText());
    }

    @Test
    void errorFallsBackWhenDurableExceptionCodeIsNull() {
        var response = DurableHttpResponse.error(new DurableException(null, null));
        assertEquals(503, response.status());
        var body = DurableJson.parse(new String(response.body(), StandardCharsets.UTF_8));
        assertEquals("UNAVAILABLE", body.path("code").asText());
        assertEquals("Durable operation outcome is unconfirmed", body.path("message").asText());
    }

    @Test
    void errorPreservesExplicitDurableExceptionMessage() {
        var response =
                DurableHttpResponse.error(
                        new DurableException(DurableException.Code.NOT_FOUND, "Session missing"));
        assertEquals(404, response.status());
        var body = DurableJson.parse(new String(response.body(), StandardCharsets.UTF_8));
        assertEquals("NOT_FOUND", body.path("code").asText());
        assertEquals("Session missing", body.path("message").asText());
    }
}
