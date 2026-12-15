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
package io.ma.managed.server.agentservice.platform;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.Executor;
import io.ma.managed.server.durable.ManagedProfileStore;
import java.util.Map;

/** Shared memory effects and their receipts commit together in the platform resource database. */
public final class ManagedMemory implements Executor {
    private final ManagedProfileStore profiles;
    private final ManagedControlPlane control;

    public ManagedMemory(ManagedProfileStore profiles, ManagedControlPlane control) {
        this.profiles = profiles;
        this.control = control;
    }

    public Capabilities capabilities() {
        return new Capabilities(true, true, true);
    }

    public ExecutionResult startExecution(ExecutionRequest request) {
        return call(request, "start");
    }

    public ExecutionResult query(ExecutionRequest request, String handle) {
        return call(request, "query");
    }

    public ExecutionResult cancel(ExecutionRequest request, String handle) {
        return call(request, "cancel");
    }

    private ExecutionResult call(ExecutionRequest request, String action) {
        var profile = profiles.get(request.session());
        var args = request.call().arguments();
        var tool = profile.tool(request.call().name());
        String store = args.required("storeId").asText();
        boolean admitted = false;
        for (var mount : tool.target().required("mounts"))
            if (store.equals(mount.path("storeId").asText())) admitted = true;
        if (!admitted) throw new SecurityException("Memory store is not admitted for this Session");
        try {
            return DurableJson.convert(
                    control.memory(
                            profile.owner(),
                            profile.resolved().path("environment").path("id").asText(),
                            DurableJson.value(
                                    Map.of(
                                            "action",
                                            action,
                                            "session",
                                            request.session().storageKey(),
                                            "executionId",
                                            request.executionId(),
                                            "arguments",
                                            args))),
                    ExecutionResult.class);
        } catch (DurableException unavailable) {
            if (unavailable.code() != DurableException.Code.UNAVAILABLE) throw unavailable;
            // Keep the existing executionId. Query the durable receipt before any reissue.
            return new ExecutionResult(
                    ExecutionState.UNKNOWN, null, null, "Waiting for Control Plane memory service");
        }
    }
}
