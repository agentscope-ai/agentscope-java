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
package io.agentscope.harness.agent.skill.runtime;

/**
 * Signals that a skill command must not run because its credentials are missing, revoked, or not
 * authorized for the authenticated caller.
 *
 * <p>The harness converts this exception into a tool error for the agent and does not execute the
 * command, so a command never runs with partial or stale credentials. The message is shown to the
 * agent and may be paraphrased to the user; it must not contain credential values. Describe the
 * missing requirement and the action the user or host must take instead.
 */
public class SkillCredentialException extends RuntimeException {

    public SkillCredentialException(String message) {
        super(message);
    }

    public SkillCredentialException(String message, Throwable cause) {
        super(message, cause);
    }
}
