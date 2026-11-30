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

import java.util.Map;

/**
 * Host-supplied hook that resolves a skill invocation's credentials and returns them as environment
 * variables for that one command.
 *
 * <h2>What the host owns</h2>
 *
 * <p>The framework never stores, caches, logs or persists credential values. The host keeps
 * ownership of user authentication, authorization, encrypted storage, decryption, missing-credential
 * flows, result redaction and replacement/revocation. The provider receives the {@link
 * SkillInvocation} — which identifies the authenticated user and the selected skill — and returns
 * the environment variables the host is willing to expose to exactly that command.
 *
 * <h2>Contract</h2>
 *
 * <ul>
 *   <li>Called once per command that references a skill's {@code <files-root>}, immediately before
 *       execution, on the calling thread. It may block on storage/decryption; it must be
 *       thread-safe because concurrent sessions can invoke different users' skills.
 *   <li>The returned map is applied to the environment of that single command. It is never written
 *       to the skill directory, the workspace, the prompt, tool arguments/results, or agent state,
 *       and the next command starts without it.
 *   <li>Returning {@code null} or an empty map means "nothing to inject" and the command runs
 *       unchanged.
 *   <li>Throw {@link SkillCredentialException} when the credentials are missing or must not be used
 *       for this invocation. The harness then returns the exception message to the agent as a tool
 *       error instead of running the command, so a command is never executed with partial or
 *       stale credentials. Do not put credential values in that message.
 * </ul>
 *
 * <h2>Trust boundary</h2>
 *
 * <p>Isolation keeps one user from resolving another user's credentials, but a skill authorized to
 * receive a secret can read and potentially exfiltrate it. Sandbox permissions, skill review,
 * network egress policy and least-privilege tokens remain necessary.
 *
 * <p>Configure a provider with {@code HarnessAgent.Builder#skillCredentialProvider}. Backends that
 * support a native per-command environment inject values out of band; other {@code Sandbox}
 * backends receive them through a shell {@code env} prefix, which can be visible to the backend in
 * the command text, so prefer a backend with native support for high-value secrets.
 */
@FunctionalInterface
public interface SkillCredentialProvider {

    /**
     * Resolves the credentials to expose to one skill command.
     *
     * @param invocation the attributed command and its skill/user context, never {@code null}
     * @return environment variables for this command only; {@code null} or empty for none
     * @throws SkillCredentialException when credentials are missing or the invocation must not run
     */
    Map<String, String> resolve(SkillInvocation invocation);
}
