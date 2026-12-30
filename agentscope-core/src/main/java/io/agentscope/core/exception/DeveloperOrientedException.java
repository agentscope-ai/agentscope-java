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
package io.agentscope.core.exception;

/**
 * Base class for framework and application exceptions intended for developers rather than the
 * agent loop.
 *
 * <p>Core and model framework exceptions (such as content-blocking or structured-output errors) can
 * extend this class so {@link ErrorClassifier} classifies them under {@link ErrorType#INTERNAL}
 * when no more specific HTTP status or connection failure is present in the cause chain.
 */
public class DeveloperOrientedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Creates a new developer-oriented exception with the given detail message.
     *
     * @param message the detail message
     */
    public DeveloperOrientedException(String message) {
        super(message);
    }

    /**
     * Creates a new developer-oriented exception with the given detail message and cause.
     *
     * @param message the detail message
     * @param cause   the underlying cause
     */
    public DeveloperOrientedException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Creates a new developer-oriented exception with the given cause.
     *
     * @param cause the underlying cause
     */
    public DeveloperOrientedException(Throwable cause) {
        super(cause);
    }
}
