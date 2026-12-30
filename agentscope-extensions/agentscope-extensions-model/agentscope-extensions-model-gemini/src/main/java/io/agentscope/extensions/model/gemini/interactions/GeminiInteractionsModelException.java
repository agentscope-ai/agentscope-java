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

import io.agentscope.core.model.ModelException;
import io.agentscope.core.model.ModelHttpException;

/**
 * Exception raised by {@link GeminiInteractionsChatModel} for Gemini Interactions API failures,
 * stream error events, and SDK deserialization failures.
 */
public class GeminiInteractionsModelException extends ModelException implements ModelHttpException {

    private final Integer statusCode;
    private final String errorCode;
    private final boolean retryable;

    public GeminiInteractionsModelException(String message) {
        this(message, null, null, null, null, false);
    }

    public GeminiInteractionsModelException(String message, String modelName) {
        this(message, null, modelName, null, null, false);
    }

    public GeminiInteractionsModelException(String message, Throwable cause, String modelName) {
        this(message, cause, modelName, null, null, false);
    }

    public GeminiInteractionsModelException(
            String message,
            Throwable cause,
            String modelName,
            Integer statusCode,
            String errorCode,
            boolean retryable) {
        super(message, cause, modelName, GeminiInteractionsConstants.PROVIDER_ID);
        this.statusCode = statusCode;
        this.errorCode = errorCode;
        this.retryable = retryable;
    }

    @Override
    public Integer getStatusCode() {
        return statusCode;
    }

    @Override
    public boolean isRetryableHttpStatus() {
        return retryable;
    }

    /**
     * Returns the API/stream error code if reported by the Interactions endpoint.
     *
     * @return the error code, or {@code null} if unavailable
     */
    public String getErrorCode() {
        return errorCode;
    }

    /**
     * Returns whether this failure is safe for transient retry handling.
     *
     * @return {@code true} if retryable
     */
    public boolean isRetryable() {
        return retryable;
    }
}
