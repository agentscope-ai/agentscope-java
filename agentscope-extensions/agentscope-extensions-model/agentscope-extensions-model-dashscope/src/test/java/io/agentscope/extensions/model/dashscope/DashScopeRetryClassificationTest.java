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
package io.agentscope.extensions.model.dashscope;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.ModelException;
import io.agentscope.core.model.transport.HttpTransportException;
import java.net.SocketException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Confirms the retry classification for the exception shapes this module actually produces:
 * transport failures as {@link HttpTransportException}, and HTTP/API failures as {@code
 * DashScopeHttpException} (a {@code ModelHttpException}), including when the chat model wraps
 * the latter in a {@code ModelException} on the non-streaming path.
 *
 * @see io.agentscope.core.model.ExecutionConfig#RETRYABLE_ERRORS
 */
@Tag("unit")
@DisplayName("DashScope Model Retry Classification Tests")
class DashScopeRetryClassificationTest {

    @Test
    @DisplayName("Should retry connection errors without status code")
    void shouldRetryConnectionErrorsWithoutStatusCode() {
        HttpTransportException connectionError =
                new HttpTransportException(
                        "SSE/NDJSON stream failed: java.net.SocketException: Connection reset",
                        new SocketException("Connection reset"));

        assertTrue(ExecutionConfig.RETRYABLE_ERRORS.test(connectionError));
    }

    @Test
    @DisplayName("Should retry rate limiting and server errors")
    void shouldRetryRateLimitingAndServerErrors() {
        assertTrue(
                ExecutionConfig.RETRYABLE_ERRORS.test(
                        new HttpTransportException("Too Many Requests", 429, null)));
        assertTrue(
                ExecutionConfig.RETRYABLE_ERRORS.test(
                        new HttpTransportException("Service Unavailable", 503, null)));
    }

    @Test
    @DisplayName("Should retry DashScope HTTP 429 and 5xx failures")
    void shouldRetryDashScopeHttpRateLimitAndServerErrors() {
        assertTrue(
                ExecutionConfig.RETRYABLE_ERRORS.test(
                        new DashScopeHttpClient.DashScopeHttpException(
                                "DashScope API request failed with status 429", 429, null)));
        assertTrue(
                ExecutionConfig.RETRYABLE_ERRORS.test(
                        new DashScopeHttpClient.DashScopeHttpException(
                                "DashScope API request failed with status 503", 503, null)));
        // Non-streaming path: DashScopeChatModel wraps the failure in ModelException, and
        // classification must still see the retryable cause.
        assertTrue(
                ExecutionConfig.RETRYABLE_ERRORS.test(
                        new ModelException(
                                "DashScope API call failed",
                                new DashScopeHttpClient.DashScopeHttpException(
                                        "DashScope API request failed with status 429",
                                        429,
                                        null))));
    }

    @Test
    @DisplayName("Should derive retryable status from API error codes in 200 bodies")
    void shouldRetryThrottlingApiErrorCodes() {
        DashScopeHttpClient.DashScopeHttpException throttled =
                new DashScopeHttpClient.DashScopeHttpException(
                        "DashScope API error: Requests throttling triggered",
                        "Throttling.RateQuota",
                        null);
        org.junit.jupiter.api.Assertions.assertEquals(429, throttled.getStatusCode());
        assertTrue(ExecutionConfig.RETRYABLE_ERRORS.test(throttled));
    }

    @Test
    @DisplayName("Should not retry DashScope client or content-inspection errors")
    void shouldNotRetryDashScopeClientOrContentErrors() {
        assertFalse(
                ExecutionConfig.RETRYABLE_ERRORS.test(
                        new DashScopeHttpClient.DashScopeHttpException(
                                "DashScope API request failed with status 401", 401, null)));
        DashScopeHttpClient.DashScopeHttpException blocked =
                new DashScopeHttpClient.DashScopeHttpException(
                        "DashScope API error: Input data may contain inappropriate content",
                        "DataInspectionFailed",
                        null);
        org.junit.jupiter.api.Assertions.assertEquals(400, blocked.getStatusCode());
        assertFalse(ExecutionConfig.RETRYABLE_ERRORS.test(blocked));
    }

    @Test
    @DisplayName("Should not retry client errors")
    void shouldNotRetryClientErrors() {
        assertFalse(
                ExecutionConfig.RETRYABLE_ERRORS.test(
                        new HttpTransportException("Bad Request", 400, null)));
        assertFalse(
                ExecutionConfig.RETRYABLE_ERRORS.test(
                        new HttpTransportException("Unauthorized", 401, null)));
    }
}
