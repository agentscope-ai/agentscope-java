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
package io.agentscope.core.middleware;

import java.util.Objects;

/**
 * Read-only input for {@link MiddlewareBase#onPreparedModelCall}.
 *
 * <p>This is the request after {@link ModelRequestPreparer} has finished assembling it and just
 * before it is sent to the model's formatter. The response event stream identifies the same call
 * through {@link io.agentscope.core.event.ModelCallEndEvent#getReplyId()}.
 *
 * @param callId the logical model call identifier; also used as the outer response event's reply
 *     ID. A fallback re-preparation reuses this ID.
 * @param purpose whether this is a reasoning call or a summary call
 * @param input the final prepared request
 */
public record PreparedModelCall(
        String callId, ModelRequestPreparer.Purpose purpose, ModelCallInput input) {

    public PreparedModelCall {
        Objects.requireNonNull(callId, "callId");
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(input, "input");
    }
}
