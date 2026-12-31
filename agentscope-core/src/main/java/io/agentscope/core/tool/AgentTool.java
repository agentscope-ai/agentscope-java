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
package io.agentscope.core.tool;

import io.agentscope.core.message.ToolResultBlock;
import java.util.Map;
import reactor.core.publisher.Mono;

/**
 * Interface for agent tools that can be called by models.
 *
 * <p>Agent tools are functions that AI agents can invoke to perform actions or retrieve
 * information. They bridge the gap between the agent's reasoning and the external world.
 *
 * <p><b>Implementation Guidelines:</b>
 * <ul>
 *   <li>Tools should have clear, descriptive names</li>
 *   <li>Descriptions should explain what the tool does and when to use it</li>
 *   <li>Parameter schemas must follow JSON Schema format</li>
 *   <li>All operations should be implemented asynchronously using Reactor Mono</li>
 * </ul>
 *
 * @see Tool
 * @see ToolParam
 * @see Toolkit
 */
public interface AgentTool {

    /**
     * Gets the name of the tool.
     *
     * <p>The name should be unique within a toolkit and follow snake_case convention for
     * compatibility with various LLM providers.
     *
     * @return The tool name (never null)
     */
    String getName();

    /**
     * Gets the description of the tool.
     *
     * <p>The description should clearly explain what the tool does, when it should be used, and
     * what kind of results it returns. This helps the LLM decide when to invoke the tool.
     *
     * @return The tool description (never null)
     */
    String getDescription();

    /**
     * Gets the parameters schema for this tool in JSON Schema format.
     *
     * <p>The schema defines the structure of the input parameters that this tool accepts. It
     * should include:
     * <ul>
     *   <li>type: "object"</li>
     *   <li>properties: Map of parameter names to their schemas</li>
     *   <li>required: List of required parameter names</li>
     * </ul>
     *
     * @return Map representing the JSON Schema for tool parameters (never null)
     */
    Map<String, Object> getParameters();

    /**
     * Gets strict mode configuration for this tool schema.
     *
     * <p>When strict mode is enabled, compatible model providers are expected to enforce stricter
     * adherence to the tool parameter schema. Returning {@code null} means no explicit strict mode
     * preference is provided.
     *
     * @return strict mode value ({@code true}/{@code false}) or {@code null} when unspecified
     */
    default Boolean getStrict() {
        return null;
    }

    /**
     * Gets deferred tool definition loading configuration for this tool.
     *
     * <p>Providers that support tool search (such as the OpenAI Responses {@code tool_search}
     * server tool) can defer loading this tool's parameter schema until the model searches for
     * it. Returning {@code null} means no explicit preference is provided, which leaves the tool
     * eagerly loaded.
     *
     * @return deferred loading value ({@code true}/{@code false}) or {@code null} when
     *     unspecified
     */
    default Boolean getDeferLoading() {
        return null;
    }

    /**
     * Gets the optional output schema for this tool in JSON Schema format.
     *
     * <p>Most tools do not expose a structured output schema to models, so the default
     * implementation returns {@code null}. MCP tools can override this to surface the
     * server-provided {@code outputSchema} definition.
     *
     * @return Map representing the JSON Schema for tool outputs, or null if unsupported
     */
    default Map<String, Object> getOutputSchema() {
        return null;
    }

    /**
     * Gets the human-readable display name of this tool, for rendering to an end user.
     *
     * <p>{@link #getName()} is a programmatic identifier chosen for model consumption and
     * {@link #getDescription()} is model-facing guidance; neither is suitable as a UI label. MCP
     * servers may supply a display name via the spec's {@code Tool.title} (falling back to
     * {@code ToolAnnotations.title}), which {@link io.agentscope.core.tool.mcp.McpTool} surfaces
     * here.
     *
     * <p>Local {@code @Tool} methods have no display name, so the default implementation returns
     * {@code null}. Callers must fall back to {@link #getName()} when this is {@code null}.
     *
     * @return the display title, or {@code null} when the tool provides none
     */
    default String getTitle() {
        return null;
    }

    /**
     * Returns whether this tool performs only read operations and never mutates state.
     *
     * <p>Read-only tools are automatically permitted in restricted execution modes such as
     * Plan Mode, where write operations require explicit approval.
     *
     * @return {@code true} if the tool is read-only; {@code false} by default
     */
    default boolean isReadOnly() {
        return false;
    }

    /**
     * Whether large-tool-result eviction may offload this tool's results to a workspace file,
     * leaving a head+tail preview. An intrinsic per-tool declaration (like {@link #isReadOnly()});
     * consumers must honor it instead of guessing by tool name. Defaults to {@code true}.
     *
     * @return {@code true} if this tool's results may be offloaded by eviction
     */
    default boolean isEvictable() {
        return true;
    }

    /**
     * Whether aggregate tool-result pruning may replace this tool's older results with a
     * head+tail preview. Defaults to {@code true}; declare {@code false} when a preview is not
     * enough to reconstruct the tool's value.
     *
     * @return {@code true} if this tool's results may be pruned to a preview
     */
    default boolean isPrunable() {
        return true;
    }

    /**
     * Whether this is a framework-provided system capability that must remain available for the
     * agent to operate (e.g. meta tools). System tools bypass grant-layer trimming but still
     * obey group activation. Marking a business tool {@code system=true} exempts it from grant
     * trimming — an explicit declaration by the assembler (trusted boundary).
     */
    default boolean isSystem() {
        return false;
    }

    /**
     * Whether this tool manages its own timeout, bypassing the ordinary tool execution timeout.
     * Parent cancellation still propagates to the tool.
     *
     * @return true if the tool owns its timeout budget
     */
    default boolean isTimeoutManaged() {
        return false;
    }

    /**
     * Whether this tool's result should be returned directly to the caller,
     * skipping the next reasoning iteration. Defaults to {@code false}.
     *
     * <p>The flag applies wherever the tool's successful result is produced: framework-executed
     * tools and results supplied by the caller when resuming after {@code TOOL_SUSPENDED}
     * (e.g. {@code externalTool = true} tools). A batch resolved across multiple resumes, or
     * mixing externally supplied and framework-executed results, is always fed back to the
     * model.
     *
     * <p>Since the successful result becomes the turn's final answer, ensure it always
     * produces presentable content blocks — never an empty output list.
     */
    default boolean isReturnDirect() {
        return false;
    }

    /**
     * Execute the tool with the given parameters (asynchronous).
     *
     * <p>This method accepts a {@link ToolCallParam} object containing all necessary context for
     * tool execution, including:
     * <ul>
     *   <li>toolUseBlock: Contains tool call ID and name for tracking</li>
     *   <li>input: Input parameters for the tool</li>
     *   <li>agent: The calling agent (may be null), provides access to agent context</li>
     * </ul>
     *
     * @param param The tool call parameters
     * @return Mono containing ToolResultBlock
     */
    Mono<ToolResultBlock> callAsync(ToolCallParam param);

    /**
     * Executes the tool through the framework's execution infrastructure.
     *
     * <p>Called by {@link ToolExecutor} when running a tool call through the scheduling, timeout,
     * retry and shutdown layers; application code should keep using
     * {@link #callAsync(ToolCallParam)}. Unlike {@link #callAsync(ToolCallParam)}, failures stay
     * as reactive error signals so they can be retried; the executor converts the final error
     * into an error result once retries are exhausted.
     *
     * <p>Each subscription must be a fresh attempt, business failures must stay completed
     * {@link ToolResultBlock} error results, and {@link ToolSuspendException} must propagate as
     * an error signal. The default implementation delegates to {@link #callAsync(ToolCallParam)};
     * built-in tools override it to keep exceptions as error signals.
     *
     * <p>When retries are enabled, the executor buffers emitted chunks until an attempt completes
     * and discards chunks from failed or cancelled attempts. With one attempt, chunks are
     * delivered immediately. Tools must stop emitting when their execution terminates.
     *
     * @param param The tool call parameters
     * @return Mono containing ToolResultBlock, or signalling an error on failure
     */
    default Mono<ToolResultBlock> callAsyncForExecution(ToolCallParam param) {
        return callAsync(param);
    }
}
