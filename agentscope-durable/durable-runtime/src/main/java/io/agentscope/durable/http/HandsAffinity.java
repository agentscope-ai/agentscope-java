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
import java.util.List;

/** Stable private routes for preconfigured Hands endpoints. Route names are not credentials. */
public final class HandsAffinity {
    private HandsAffinity() {}

    /** Share work among a user's authorized devices within a tenant. */
    public static String user(String tenant, String user) {
        return route("user", tenant, user);
    }

    /** Keep work on one device, including across worker restarts. */
    public static String device(String tenant, String user, String device) {
        return route("device", tenant, user, device);
    }

    /** Address a specific worker within a tenant independently of user identity. */
    public static String worker(String tenant, String worker) {
        return route("worker", tenant, worker);
    }

    private static String route(String kind, String... parts) {
        for (String part : parts) DurableJson.text(part, "Hands affinity identifier");
        return "hands-" + kind + "-v1-" + DurableJson.hash(List.of(parts));
    }
}
