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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.google.genai.errors.ApiException;
import com.google.genai.errors.GenAiIOException;
import com.google.genai.gaos.models.errors.AuthException;
import com.google.genai.gaos.models.errors.CreateInteractionClientError;
import com.google.genai.gaos.models.errors.CreateInteractionServerError;
import com.google.genai.gaos.models.errors.GaosBaseException;
import com.google.genai.gaos.models.interactions.Error;
import com.google.genai.gaos.models.interactions.ErrorEvent;
import java.io.IOException;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeoutException;

/**
 * Translates Google GenAI Interactions SDK exceptions, SSE {@link ErrorEvent}s, and deserialization
 * errors into {@link GeminiInteractionsModelException}.
 */
public final class InteractionsErrorTranslator {

    private static final Set<String> RETRYABLE_ERROR_CODES =
            Set.of(
                    "rate_limit_exceeded",
                    "resource_exhausted",
                    "unavailable",
                    "internal",
                    "internal_error",
                    "deadline_exceeded",
                    "timeout",
                    "overloaded",
                    "service_unavailable",
                    "too_many_requests");

    private InteractionsErrorTranslator() {}

    /**
     * Translates a thrown exception into a {@link GeminiInteractionsModelException}.
     *
     * @param error the caught throwable
     * @param modelName the target model name for context
     * @return translated {@link GeminiInteractionsModelException}
     */
    public static GeminiInteractionsModelException translate(Throwable error, String modelName) {
        if (error instanceof GeminiInteractionsModelException ex) {
            return ex;
        }
        if (error instanceof AuthException ex) {
            int status = ex.statusCode().orElse(ex.code());
            return new GeminiInteractionsModelException(
                    buildMessage("Gemini Interactions authentication failed", status, ex.message()),
                    ex,
                    modelName,
                    status > 0 ? status : 401,
                    null,
                    false);
        }
        if (error instanceof CreateInteractionClientError ex) {
            return fromCreateError(
                    ex, ex.code(), ex.error(), ex.deserializationException(), modelName, false);
        }
        if (error instanceof CreateInteractionServerError ex) {
            return fromCreateError(
                    ex, ex.code(), ex.error(), ex.deserializationException(), modelName, true);
        }
        if (error instanceof GaosBaseException ex) {
            int status = ex.code();
            return new GeminiInteractionsModelException(
                    buildMessage("Gemini Interactions API error", status, ex.message()),
                    ex,
                    modelName,
                    status > 0 ? status : null,
                    null,
                    isRetryableHttpStatus(status));
        }
        if (error instanceof ApiException ex) {
            int status = ex.code();
            return new GeminiInteractionsModelException(
                    buildMessage("Gemini Interactions API error", status, ex.message()),
                    ex,
                    modelName,
                    status > 0 ? status : null,
                    ex.status(),
                    isRetryableHttpStatus(status));
        }
        if (error instanceof GenAiIOException ex) {
            boolean deserializationFailure = isDeserializationFailure(ex);
            String prefix =
                    deserializationFailure
                            ? "Gemini Interactions response deserialization failed: "
                            : "Gemini Interactions I/O failure: ";
            return new GeminiInteractionsModelException(
                    prefix + safeMessage(ex), ex, modelName, null, null, !deserializationFailure);
        }
        if (isDeserializationFailure(error)) {
            return new GeminiInteractionsModelException(
                    "Gemini Interactions response deserialization failed: " + safeMessage(error),
                    error,
                    modelName,
                    null,
                    null,
                    false);
        }
        if (error instanceof TimeoutException || error instanceof IOException) {
            return new GeminiInteractionsModelException(
                    "Gemini Interactions transport failure: " + safeMessage(error),
                    error,
                    modelName,
                    null,
                    null,
                    true);
        }
        if (error instanceof IllegalArgumentException) {
            return new GeminiInteractionsModelException(
                    "Invalid Gemini Interactions request: " + safeMessage(error),
                    error,
                    modelName,
                    null,
                    null,
                    false);
        }
        String message = error != null ? safeMessage(error) : "Unknown error";
        return new GeminiInteractionsModelException(
                "Gemini Interactions call failed: " + message, error, modelName, null, null, false);
    }

    /**
     * Translates an SSE {@link ErrorEvent} payload into a {@link GeminiInteractionsModelException}.
     *
     * @param event the SSE error event
     * @param modelName the target model name for context
     * @return translated exception preserving code and retryability
     */
    public static GeminiInteractionsModelException fromErrorEvent(
            ErrorEvent event, String modelName) {
        Optional<Error> errorOpt = event != null ? event.error() : Optional.empty();
        String code = errorOpt.flatMap(Error::code).orElse(null);
        String msg = errorOpt.flatMap(Error::message).orElse("Gemini Interactions stream error");
        boolean retryable = isRetryableErrorCode(code);
        String fullMessage =
                code != null
                        ? "Gemini Interactions stream error [" + code + "]: " + msg
                        : "Gemini Interactions stream error: " + msg;
        return new GeminiInteractionsModelException(
                fullMessage, null, modelName, null, code, retryable);
    }

    /**
     * Returns whether an HTTP status code represents a transient failure safe for retry.
     *
     * @param statusCode HTTP status code
     * @return {@code true} for 408, 409, 429, or 5xx
     */
    public static boolean isRetryableHttpStatus(int statusCode) {
        return statusCode == 408
                || statusCode == 409
                || statusCode == 429
                || (statusCode >= 500 && statusCode < 600);
    }

    /**
     * Returns whether an Interactions API error code represents a transient failure.
     *
     * @param errorCode optional Interactions error code
     * @return {@code true} when transient
     */
    public static boolean isRetryableErrorCode(String errorCode) {
        if (errorCode == null || errorCode.isBlank()) {
            return false;
        }
        return RETRYABLE_ERROR_CODES.contains(errorCode.trim().toLowerCase(Locale.ROOT));
    }

    private static GeminiInteractionsModelException fromCreateError(
            ApiException ex,
            int statusCode,
            Optional<Error> errorOpt,
            Optional<Throwable> deserOpt,
            String modelName,
            boolean serverError) {
        String errorCode = errorOpt.flatMap(Error::code).orElse(null);
        String detail = errorOpt.flatMap(Error::message).orElseGet(() -> safeMessage(ex));
        if (deserOpt.isPresent()) {
            detail = detail + " (body deserialization failed)";
        }
        boolean retryable =
                isRetryableHttpStatus(statusCode)
                        || (serverError && statusCode <= 0)
                        || isRetryableErrorCode(errorCode);
        String prefix =
                serverError
                        ? "Gemini Interactions server error"
                        : "Gemini Interactions client error";
        String msg = buildMessage(prefix, statusCode, detail);
        if (errorCode != null && !errorCode.isBlank()) {
            msg = msg + " [" + errorCode + "]";
        }
        return new GeminiInteractionsModelException(
                msg, ex, modelName, statusCode > 0 ? statusCode : null, errorCode, retryable);
    }

    private static boolean isDeserializationFailure(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof JsonProcessingException) {
                return true;
            }
            // Google GenAI GAOS @JsonCreator constructors throw IllegalArgumentException for
            // missing required JSON fields inside EventStream/Jackson deserialization.
            if (current instanceof IllegalArgumentException
                    && current.getStackTrace().length > 0
                    && isGaosDeserializationFrame(current.getStackTrace())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean isGaosDeserializationFrame(StackTraceElement[] frames) {
        for (int i = 0; i < Math.min(frames.length, 8); i++) {
            String className = frames[i].getClassName();
            if (className.startsWith("com.google.genai.gaos.")
                    || className.startsWith("com.fasterxml.jackson.")) {
                return true;
            }
        }
        return false;
    }

    private static String buildMessage(String prefix, int statusCode, String detail) {
        if (statusCode > 0) {
            return prefix + " (HTTP " + statusCode + "): " + detail;
        }
        return prefix + ": " + detail;
    }

    private static String safeMessage(Throwable t) {
        return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
    }
}
