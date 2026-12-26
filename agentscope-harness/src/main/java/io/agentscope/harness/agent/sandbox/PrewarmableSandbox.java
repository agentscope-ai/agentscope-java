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
package io.agentscope.harness.agent.sandbox;

/** A blank allocation that can be prepared before its session workspace is known. */
public interface PrewarmableSandbox extends Sandbox {
    /**
     * Allocate the resource without initializing a workspace.
     *
     * @throws Exception if allocation fails
     */
    void prewarm() throws Exception;

    /**
     * Verify the original allocation without recreating it or resetting its ownership.
     *
     * @return whether the allocation is still safe to assign
     * @throws Exception if the backend cannot verify the allocation
     */
    boolean isFresh() throws Exception;

    /** Only clients that explicitly support safe blank allocations participate. */
    interface Provider {
        /**
         * Checks whether the client can safely allocate a blank sandbox with these options.
         * @param options client options, or null for client defaults
         * @return true if the allocation can be prepared before a session is known
         */
        boolean supportsPrewarm(SandboxClientOptions options);
    }
}
