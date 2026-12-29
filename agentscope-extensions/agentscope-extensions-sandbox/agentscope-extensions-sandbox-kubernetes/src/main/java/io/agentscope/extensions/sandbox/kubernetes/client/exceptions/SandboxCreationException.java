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
package io.agentscope.extensions.sandbox.kubernetes.client.exceptions;

import io.agentscope.extensions.sandbox.kubernetes.client.Sandbox;

/** A failed creation whose newly allocated claim could not be removed. */
public class SandboxCreationException extends SandboxException {

    private final Sandbox sandbox;

    public SandboxCreationException(Sandbox sandbox, Throwable cause) {
        super("Failed to create sandbox and remove its allocated claim", cause);
        this.sandbox = sandbox;
    }

    /** Returns the allocated handle so callers can retry deletion without allocating again. */
    public Sandbox getSandbox() {
        return sandbox;
    }
}
