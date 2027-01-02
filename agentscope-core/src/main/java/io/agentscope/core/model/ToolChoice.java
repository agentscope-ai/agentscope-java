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

package io.agentscope.core.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Represents the tool choice behavior for LLM model calls.
 *
 * <p>This sealed interface defines how the model should handle tool calling:
 * <ul>
 *   <li>{@link Auto} - Let the model decide whether and which tools to call (default)</li>
 *   <li>{@link None} - Prevent the model from calling any tools</li>
 *   <li>{@link Required} - Force the model to call at least one tool (model chooses which)</li>
 *   <li>{@link Specific} - Force the model to call a specific tool by name</li>
 * </ul>
 *
 * <p>Each variant also accepts an optional {@code allowedTools} subset whitelist to restrict which
 * tools may be invoked while keeping the sealed type hierarchy unchanged for existing callers.
 * Providers with native subset support (such as OpenAI Responses {@code allowed_tools}) keep the
 * full tool schema list to preserve prompt-cache prefixes; other providers filter outgoing tool
 * schemas to the allowed subset.
 *
 * <p><b>Usage Example:</b>
 * <pre>{@code
 * // Force model to call a specific tool
 * GenerateOptions options = GenerateOptions.builder()
 *     .toolChoice(new ToolChoice.Specific("generate_response"))
 *     .build();
 *
 * // Restrict auto tool selection to a subset of tools
 * GenerateOptions options = GenerateOptions.builder()
 *     .toolChoice(new ToolChoice.Auto(List.of("get_weather", "search")))
 *     .build();
 * }</pre>
 *
 * @see GenerateOptions
 */
public sealed interface ToolChoice
        permits ToolChoice.Auto, ToolChoice.None, ToolChoice.Required, ToolChoice.Specific {

    /**
     * Returns the immutable, order-preserving, deduplicated list of allowed tool names, or an empty
     * list when no subset restriction is configured.
     *
     * @return allowed tool names (never null)
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    default List<String> allowedTools() {
        return List.of();
    }

    /**
     * Validates a {@link ToolChoice} against the available tool names for a model call.
     *
     * <p>Validation checks:
     * <ul>
     *   <li>When {@code availableTools} is non-empty, every name in {@link #allowedTools()} must
     *       exist in {@code availableTools}.</li>
     *   <li>For {@link Specific}, {@link Specific#toolName()} must exist in {@link #allowedTools()}
     *       when a subset is configured, or in {@code availableTools} when {@code availableTools}
     *       is non-empty.</li>
     *   <li>When {@code availableTools} is null or empty (for example tool-less auxiliary model
     *       calls), membership checks against {@code availableTools} are skipped while internal
     *       {@link Specific}/{@link #allowedTools()} conflicts are still rejected.</li>
     * </ul>
     *
     * @param toolChoice the requested tool choice (null is a no-op)
     * @param availableTools the tool names available on the request (null treated as empty)
     * @throws IllegalArgumentException if any allowed tool name is unknown or conflicts with a
     *     {@link Specific} target
     */
    static void validateToolChoice(ToolChoice toolChoice, Collection<String> availableTools) {
        if (toolChoice == null) {
            return;
        }
        Set<String> available =
                availableTools == null
                        ? Set.of()
                        : availableTools.stream()
                                .filter(Objects::nonNull)
                                .collect(Collectors.toSet());
        List<String> allowed = toolChoice.allowedTools();
        if (!allowed.isEmpty() && !available.isEmpty()) {
            for (String name : allowed) {
                if (!available.contains(name)) {
                    throw new IllegalArgumentException(
                            "Invalid tool name '"
                                    + name
                                    + "' in toolChoice.allowedTools. Available tools: "
                                    + new TreeSet<>(available));
                }
            }
        }
        if (toolChoice instanceof Specific specific) {
            Collection<String> validationScope = !allowed.isEmpty() ? allowed : available;
            if (!validationScope.isEmpty() && !validationScope.contains(specific.toolName())) {
                if (!allowed.isEmpty()) {
                    throw new IllegalArgumentException(
                            "Invalid tool name '"
                                    + specific.toolName()
                                    + "' in ToolChoice.Specific. Available tools in"
                                    + " toolChoice.allowedTools: "
                                    + new TreeSet<>(allowed));
                }
                throw new IllegalArgumentException(
                        "Invalid tool name '"
                                + specific.toolName()
                                + "' in ToolChoice.Specific. Available tools: "
                                + new TreeSet<>(available));
            }
        }
    }

    /**
     * Validates {@code toolChoice} against {@code tools} and optionally filters {@code tools} to
     * the configured {@link #allowedTools()} subset while preserving original schema order.
     *
     * @param tools available tool schemas for the call (may be null or empty)
     * @param toolChoice requested tool choice (may be null)
     * @param filterSchemas {@code true} to filter outgoing schemas to {@link #allowedTools()},
     *     {@code false} to validate only and keep the full schema list unchanged
     * @return the original or filtered list of tool schemas
     * @throws IllegalArgumentException if {@code toolChoice} references unknown or conflicting tool
     *     names
     */
    static List<ToolSchema> validateAndFilterTools(
            List<ToolSchema> tools, ToolChoice toolChoice, boolean filterSchemas) {
        if (toolChoice == null) {
            return tools;
        }
        List<String> available =
                tools == null
                        ? List.of()
                        : tools.stream()
                                .filter(Objects::nonNull)
                                .map(ToolSchema::getName)
                                .filter(Objects::nonNull)
                                .toList();
        validateToolChoice(toolChoice, available);
        if (!filterSchemas
                || tools == null
                || tools.isEmpty()
                || toolChoice.allowedTools().isEmpty()) {
            return tools;
        }
        Set<String> allowed = new HashSet<>(toolChoice.allowedTools());
        return tools.stream()
                .filter(tool -> tool != null && allowed.contains(tool.getName()))
                .toList();
    }

    private static List<String> normalizeAllowedTools(List<String> allowedTools) {
        if (allowedTools == null || allowedTools.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> normalized = new LinkedHashSet<>(allowedTools.size());
        for (String name : allowedTools) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Allowed tool name must not be null or blank");
            }
            normalized.add(name);
        }
        return List.copyOf(normalized);
    }

    /**
     * Auto mode: Let the model decide whether and which tools to call.
     * This is the default behavior when toolChoice is not specified.
     *
     * @param allowedTools optional subset of permitted tool names (null or empty for unrestricted)
     */
    record Auto(@JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> allowedTools)
            implements ToolChoice {
        /**
         * Creates an Auto tool choice with an optional allowed-tools subset.
         *
         * @param allowedTools optional subset of permitted tool names
         * @throws IllegalArgumentException if any tool name is null or blank
         */
        public Auto {
            allowedTools = normalizeAllowedTools(allowedTools);
        }

        /** Creates an unrestricted Auto tool choice. */
        public Auto() {
            this(List.of());
        }
    }

    /**
     * None mode: Prevent the model from calling any tools.
     * The model will respond with text only.
     *
     * @param allowedTools optional subset of tool names validated against available tools
     */
    record None(@JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> allowedTools)
            implements ToolChoice {
        /**
         * Creates a None tool choice with an optional allowed-tools subset.
         *
         * @param allowedTools optional subset of tool names
         * @throws IllegalArgumentException if any tool name is null or blank
         */
        public None {
            allowedTools = normalizeAllowedTools(allowedTools);
        }

        /** Creates a None tool choice. */
        public None() {
            this(List.of());
        }
    }

    /**
     * Required mode: Force the model to call at least one tool.
     * The model chooses which tool(s) to call based on the context.
     *
     * @param allowedTools optional subset of permitted tool names (null or empty for unrestricted)
     */
    record Required(@JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> allowedTools)
            implements ToolChoice {
        /**
         * Creates a Required tool choice with an optional allowed-tools subset.
         *
         * @param allowedTools optional subset of permitted tool names
         * @throws IllegalArgumentException if any tool name is null or blank
         */
        public Required {
            allowedTools = normalizeAllowedTools(allowedTools);
        }

        /** Creates an unrestricted Required tool choice. */
        public Required() {
            this(List.of());
        }
    }

    /**
     * Specific mode: Force the model to call a specific tool by name.
     *
     * @param toolName The name of the tool that must be called
     * @param allowedTools optional subset of permitted tool names (null or empty for unrestricted)
     */
    record Specific(
            String toolName, @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> allowedTools)
            implements ToolChoice {
        /**
         * Creates a Specific tool choice with an optional allowed-tools subset.
         *
         * @param toolName The name of the tool that must be called (must not be null or empty)
         * @param allowedTools optional subset of permitted tool names
         * @throws IllegalArgumentException if toolName is null or empty, or any allowed tool name
         *     is null or blank
         */
        public Specific {
            if (toolName == null || toolName.trim().isEmpty()) {
                throw new IllegalArgumentException("Tool name must not be null or empty");
            }
            allowedTools = normalizeAllowedTools(allowedTools);
        }

        /**
         * Creates a Specific tool choice without a subset restriction.
         *
         * @param toolName The name of the tool that must be called (must not be null or empty)
         * @throws IllegalArgumentException if toolName is null or empty
         */
        public Specific(String toolName) {
            this(toolName, List.of());
        }
    }
}
