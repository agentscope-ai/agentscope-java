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
package io.agentscope.extensions.judge.bailian;

/** Failure returned by, or detected in a response from, the Bailian decision model. */
public class BailianDecisionException extends RuntimeException {

    private final Integer statusCode;
    private final String responseBody;
    private final String errorCode;
    private final String requestId;
    private final boolean retryable;

    public BailianDecisionException(String message) {
        this(message, null, null, null, null, null, false);
    }

    public BailianDecisionException(String message, Throwable cause) {
        this(message, cause, null, null, null, null, false);
    }

    public BailianDecisionException(
            String message,
            Throwable cause,
            Integer statusCode,
            String responseBody,
            String errorCode,
            String requestId,
            boolean retryable) {
        super(message, cause);
        this.statusCode = statusCode;
        this.responseBody = responseBody;
        this.errorCode = errorCode;
        this.requestId = requestId;
        this.retryable = retryable;
    }

    /** The HTTP status, or {@code null} when no response was received. */
    public Integer getStatusCode() {
        return statusCode;
    }

    /** The raw response body, or {@code null}. */
    public String getResponseBody() {
        return responseBody;
    }

    /**
     * The provider error code, such as {@code InvalidParameter} or a specific {@code error_code}
     * like {@code ASSET_UNREFERENCED}, or {@code null} when the response carried none.
     */
    public String getErrorCode() {
        return errorCode;
    }

    /** The provider request id, or {@code null}. */
    public String getRequestId() {
        return requestId;
    }

    /** Whether the client's retry policy may retry this failure. */
    public boolean isRetryable() {
        return retryable;
    }
}
