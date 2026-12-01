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
package io.agentscope.harness.agent.coordination;

/**
 * Raised at an execution boundary when a recorded cancel intent applies to the running turn.
 *
 * <p>It is an ordinary error, not a {@code Paused}: the turn is over, and nothing is recoverable
 * from it. Callers that need to distinguish "stopped by request" from "failed" should catch this
 * type rather than inspecting messages.
 */
public class TurnCancelledException extends RuntimeException {

    private final String gateKey;
    private final String source;

    public TurnCancelledException(String gateKey, String source) {
        super("Turn cancelled by request (gateKey=" + gateKey + ", source=" + source + ")");
        this.gateKey = gateKey;
        this.source = source;
    }

    /** The session/gate key whose turn was stopped. */
    public String gateKey() {
        return gateKey;
    }

    /** Who recorded the request. */
    public String source() {
        return source;
    }
}
