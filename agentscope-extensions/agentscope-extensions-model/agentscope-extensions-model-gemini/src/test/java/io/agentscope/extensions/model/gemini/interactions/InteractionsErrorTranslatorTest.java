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
package io.agentscope.extensions.model.gemini.interactions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonParseException;
import com.google.genai.errors.ApiException;
import com.google.genai.errors.GenAiIOException;
import com.google.genai.gaos.models.errors.AuthException;
import com.google.genai.gaos.models.errors.CreateInteractionClientError;
import com.google.genai.gaos.models.errors.CreateInteractionServerError;
import com.google.genai.gaos.models.errors.GaosApiException;
import com.google.genai.gaos.models.interactions.Error;
import com.google.genai.gaos.models.interactions.ErrorEvent;
import com.google.genai.gaos.models.interactions.InteractionSseEventInteraction;
import com.google.genai.gaos.utils.Headers;
import com.google.genai.gaos.utils.JSON;
import com.google.genai.gaos.utils.transport.HttpRequest;
import com.google.genai.gaos.utils.transport.HttpResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("unit")
class InteractionsErrorTranslatorTest {

    private static final String MODEL = "gemini-2.5-flash";

    @Test
    void testPassesThroughExistingGeminiInteractionsModelException() {
        GeminiInteractionsModelException existing =
                new GeminiInteractionsModelException("already translated", MODEL);
        assertSame(existing, InteractionsErrorTranslator.translate(existing, MODEL));
    }

    @Test
    void testTranslatesClientError400And429() {
        CreateInteractionClientError badRequest =
                new CreateInteractionClientError(
                        400,
                        "{}".getBytes(StandardCharsets.UTF_8),
                        httpResponse(400, "{}"),
                        new CreateInteractionClientError.Data(
                                new Error("invalid_argument", "bad field")),
                        null);
        GeminiInteractionsModelException badEx =
                InteractionsErrorTranslator.translate(badRequest, MODEL);
        assertEquals(400, badEx.getStatusCode());
        assertEquals("invalid_argument", badEx.getErrorCode());
        assertFalse(badEx.isRetryable());
        assertFalse(badEx.isRetryableHttpStatus());

        CreateInteractionClientError rateLimited =
                new CreateInteractionClientError(
                        429,
                        "{}".getBytes(StandardCharsets.UTF_8),
                        httpResponse(429, "{}"),
                        new CreateInteractionClientError.Data(
                                new Error("resource_exhausted", "quota exceeded")),
                        null);
        GeminiInteractionsModelException rateEx =
                InteractionsErrorTranslator.translate(rateLimited, MODEL);
        assertEquals(429, rateEx.getStatusCode());
        assertEquals("resource_exhausted", rateEx.getErrorCode());
        assertTrue(rateEx.isRetryable());
        assertTrue(rateEx.isRetryableHttpStatus());
    }

    @Test
    void testTranslatesServerErrorAndAuthException() {
        CreateInteractionServerError serverError =
                new CreateInteractionServerError(
                        503,
                        "{}".getBytes(StandardCharsets.UTF_8),
                        httpResponse(503, "{}"),
                        new CreateInteractionServerError.Data(
                                new Error("unavailable", "try again")),
                        null);
        GeminiInteractionsModelException serverEx =
                InteractionsErrorTranslator.translate(serverError, MODEL);
        assertEquals(503, serverEx.getStatusCode());
        assertEquals("unavailable", serverEx.getErrorCode());
        assertTrue(serverEx.isRetryable());

        CreateInteractionServerError serverErrorWithHtmlDeserFailure =
                new CreateInteractionServerError(
                        503,
                        "<html>503</html>".getBytes(StandardCharsets.UTF_8),
                        httpResponse(503, "<html>503</html>"),
                        null,
                        new RuntimeException("invalid json"));
        GeminiInteractionsModelException serverDeserEx =
                InteractionsErrorTranslator.translate(serverErrorWithHtmlDeserFailure, MODEL);
        assertEquals(503, serverDeserEx.getStatusCode());
        assertTrue(serverDeserEx.isRetryable());

        ApiException conflictError = new ApiException(409, "ABORTED", "conflict");
        GeminiInteractionsModelException conflictEx =
                InteractionsErrorTranslator.translate(conflictError, MODEL);
        assertEquals(409, conflictEx.getStatusCode());
        assertTrue(conflictEx.isRetryable());

        AuthException authError =
                new AuthException(
                        "unauthorized",
                        401,
                        "unauthorized".getBytes(StandardCharsets.UTF_8),
                        httpResponse(401, "unauthorized"));
        GeminiInteractionsModelException authEx =
                InteractionsErrorTranslator.translate(authError, MODEL);
        assertEquals(401, authEx.getStatusCode());
        assertFalse(authEx.isRetryable());
    }

    @Test
    void testTranslatesGaosApiAndGenAiIoExceptions() {
        GaosApiException gatewayTimeout =
                GaosApiException.from("gateway timeout", httpResponse(504, "timeout"));
        GeminiInteractionsModelException gEx =
                InteractionsErrorTranslator.translate(gatewayTimeout, MODEL);
        assertEquals(504, gEx.getStatusCode());
        assertTrue(gEx.isRetryable());

        ApiException genericClient = new ApiException(404, "NOT_FOUND", "missing model");
        GeminiInteractionsModelException apiEx =
                InteractionsErrorTranslator.translate(genericClient, MODEL);
        assertEquals(404, apiEx.getStatusCode());
        assertFalse(apiEx.isRetryable());

        GenAiIOException ioError = new GenAiIOException("socket reset", new IOException("reset"));
        GeminiInteractionsModelException ioEx =
                InteractionsErrorTranslator.translate(ioError, MODEL);
        assertNull(ioEx.getStatusCode());
        assertTrue(ioEx.isRetryable());
    }

    @Test
    void testDeserializationFailuresAreNonRetryable() {
        GenAiIOException wrappedJsonError =
                new GenAiIOException("bad json", new JsonParseException(null, "unexpected char"));
        GeminiInteractionsModelException translated =
                InteractionsErrorTranslator.translate(wrappedJsonError, MODEL);
        assertFalse(translated.isRetryable());
        assertTrue(translated.getMessage().contains("deserialization"));

        Throwable creatorException = null;
        try {
            JSON.getMapper()
                    .readValue("{\"status\":\"completed\"}", InteractionSseEventInteraction.class);
        } catch (Throwable t) {
            creatorException = t;
        }
        GeminiInteractionsModelException creatorTranslated =
                InteractionsErrorTranslator.translate(creatorException, MODEL);
        assertFalse(creatorTranslated.isRetryable());
        assertTrue(creatorTranslated.getMessage().contains("deserialization"));
    }

    @Test
    void testTranslatesSseErrorEvents() {
        ErrorEvent transientEvent =
                ErrorEvent.builder().error(new Error("rate_limit_exceeded", "slow down")).build();
        GeminiInteractionsModelException transientEx =
                InteractionsErrorTranslator.fromErrorEvent(transientEvent, MODEL);
        assertTrue(transientEx.isRetryable());
        assertEquals("rate_limit_exceeded", transientEx.getErrorCode());

        ErrorEvent fatalEvent =
                ErrorEvent.builder().error(new Error("invalid_argument", "bad prompt")).build();
        GeminiInteractionsModelException fatalEx =
                InteractionsErrorTranslator.fromErrorEvent(fatalEvent, MODEL);
        assertFalse(fatalEx.isRetryable());
        assertEquals("invalid_argument", fatalEx.getErrorCode());
    }

    private static HttpResponse<InputStream> httpResponse(int statusCode, String body) {
        HttpRequest request =
                HttpRequest.builder()
                        .method("POST")
                        .uri(
                                URI.create(
                                        "https://generativelanguage.googleapis.com/v1/interactions"))
                        .build();
        return new HttpResponse<>(
                request,
                statusCode,
                Headers.EMPTY,
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }
}
