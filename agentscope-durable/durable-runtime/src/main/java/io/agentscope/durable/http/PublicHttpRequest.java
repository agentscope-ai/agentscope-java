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

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableTypes.SessionKey;

final class PublicHttpRequest {
    @FunctionalInterface
    interface Authorize {
        void check(String operation, String namespace, SessionKey session);
    }

    static void authorize(DurableProtocol.Request request, Authorize authorizer) {
        var payload = request.payload();
        SessionKey session =
                payload.has("session")
                        ? DurableJson.convert(payload.get("session"), SessionKey.class)
                        : null;
        String namespace =
                session == null ? payload.path("namespace").asText(null) : session.namespace();
        authorizer.check(request.operation(), namespace, session);
        if ("fork".equals(request.operation()) || "forkSession".equals(request.operation())) {
            boolean createSession = "forkSession".equals(request.operation());
            var target =
                    createSession ? payload.path("target") : payload.path("target").path("session");
            var destination = DurableJson.convert(target, SessionKey.class);
            authorizer.check(
                    createSession ? "createSession" : "forkTarget",
                    destination.namespace(),
                    destination);
        }
    }

    private PublicHttpRequest() {}
}
