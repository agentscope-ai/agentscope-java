/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.agent;

/**
 * Declares how the input of an agent call relates to the agent's conversation: whether the
 * messages are the complete conversation or only the new messages since the agent last ran.
 *
 * <p>The mode is carried on the {@link RuntimeContext} as a typed attribute. A caller that knows
 * how its input was built sets it with {@code ctx.put(InputMessageMode.class, mode)}, and
 * agent-side code such as a middleware reads it with {@code ctx.get(InputMessageMode.class)}. A
 * context that carries none leaves the mode undeclared.
 *
 * <p>The declaration carries no behavior of its own: the agent handles its input the same way in
 * both modes. It tells agent-side code what the input is, so that code can act on a declaration
 * instead of inferring the mode from the messages.
 *
 * <p>The mode describes the input of the call whose context carries it. The component that
 * builds that input owns the declaration, so its value replaces any mode an incoming context
 * carries. A context derived for a different input, such as a subagent's, must clear it.
 */
public enum InputMessageMode {

    /** The input is the complete conversation. */
    FULL,

    /** The input holds only the new messages since the agent last ran. */
    INCREMENTAL
}
