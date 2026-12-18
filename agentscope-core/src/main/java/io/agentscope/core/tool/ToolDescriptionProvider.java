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
package io.agentscope.core.tool;

/**
 * Optional hook for tool objects whose {@code @Tool} methods need a model-facing description
 * derived from runtime configuration instead of the static {@link Tool#description()} value.
 *
 * <p>Applies to the annotated-object registration path ({@link Toolkit#registerTool(Object)});
 * {@link AgentTool} instances provide their own dynamic {@link AgentTool#getDescription()}. The
 * hook is evaluated once per annotated method at registration time. Returning {@code null} or a
 * blank string keeps the supplied default description.
 */
public interface ToolDescriptionProvider {

    /**
     * Resolves the description registered for a {@code @Tool} method.
     *
     * @param toolName the resolved tool name
     * @param defaultDescription the annotation description, or the synthesized {@code
     *     "Tool: <name>"} fallback when the annotation declares none
     * @return the description to register, or {@code null}/blank to keep {@code
     *     defaultDescription}
     */
    String getToolDescription(String toolName, String defaultDescription);
}
