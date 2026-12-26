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
package io.agentscope.extensions.hub.skill;

import java.io.IOException;

/** HTTP or protocol failure reported by a {@link SkillHub} endpoint. */
public final class SkillHubException extends IOException {

    private final String hubId;
    private final int statusCode;
    private final String retryAfter;

    public SkillHubException(String hubId, int statusCode, String detail) {
        this(hubId, statusCode, detail, null);
    }

    public SkillHubException(String hubId, int statusCode, String detail, String retryAfter) {
        super(formatMessage(hubId, statusCode, detail));
        this.hubId = hubId;
        this.statusCode = statusCode;
        this.retryAfter = retryAfter;
    }

    private static String formatMessage(String hubId, int statusCode, String detail) {
        String prefix = "Skill hub '" + hubId + "' returned HTTP " + statusCode;
        if (detail == null || detail.isBlank()) {
            return prefix;
        }
        return prefix + ": " + detail;
    }

    /** Identifier of the hub that raised this error. */
    public String getHubId() {
        return hubId;
    }

    /** Upstream HTTP status code. */
    public int getStatusCode() {
        return statusCode;
    }

    /** Raw {@code Retry-After} header value when present, otherwise {@code null}. */
    public String getRetryAfter() {
        return retryAfter;
    }
}
