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

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Annotation to mark a method as a tool that can be invoked by AI agents.
 *
 * <p>Methods annotated with {@code @Tool} are automatically registered with the toolkit and made
 * available to agents for execution. The toolkit uses reflection to discover tool methods and
 * generate appropriate JSON schemas for LLM consumption.
 *
 * <p><b>Usage Example:</b>
 *
 * <pre>{@code
 * public class WeatherTools {
 *     @Tool(name = "get_weather", description = "Get current weather for a city")
 *     public String getWeather(
 *         @ToolParam(name = "city", description = "City name") String city,
 *         @ToolParam(name = "unit", description = "Temperature unit") String unit) {
 *         // Implementation
 *         return "Weather data...";
 *     }
 * }
 * }</pre>
 *
 * <p><b>Requirements:</b>
 * <ul>
 *   <li>All parameters must be annotated with {@link ToolParam} (except {@link ToolEmitter})</li>
 *   <li>Return type must be String, Mono&lt;String&gt;, or other reactive types</li>
 *   <li>Tool names should follow snake_case convention for LLM compatibility</li>
 *   <li>Descriptions should clearly explain what the tool does and when to use it</li>
 * </ul>
 *
 * @see ToolParam
 * @see Toolkit
 * @see ToolEmitter
 */
@Target({ElementType.METHOD, ElementType.ANNOTATION_TYPE})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface Tool {

    /**
     * The name of the tool.
     *
     * <p>If not provided, the method name will be used. Tool names should follow snake_case
     * convention (e.g., "get_weather", "send_email") for compatibility with various LLM providers.
     *
     * @return The tool name, or empty string to use method name
     */
    String name() default "";

    /**
     * The description of the tool that explains its purpose and usage.
     *
     * <p>This description is sent to the LLM to help it decide when to invoke the tool. It should
     * clearly explain:
     * <ul>
     *   <li>What the tool does</li>
     *   <li>When it should be used</li>
     *   <li>What kind of results it returns</li>
     * </ul>
     *
     * <p>If not provided, a generic description based on the method name will be generated.
     *
     * @return The tool description, or empty string to auto-generate
     */
    String description() default "";

    /**
     * Whether to enable strict schema mode for this tool.
     *
     * <p>When enabled, the framework recursively injects {@code additionalProperties: false}
     * into all object types in the generated schema, so that tool-argument validation rejects
     * parameters not declared in the schema on any model provider, and the schema satisfies
     * OpenAI's strict mode (which rejects schemas without it with 400 Bad Request). Compatible
     * model providers additionally enforce stronger adherence to the declared JSON schema for
     * tool arguments.
     *
     * <p>For finer-grained, per-node control of the {@code additionalProperties} keyword, provide
     * a hand-written schema via {@link SchemaOnlyTool} or a custom {@link AgentTool} instead.
     *
     * @return true to enable strict mode for this tool
     */
    boolean strict() default false;

    /**
     * Whether to defer loading this tool's full definition until the model needs it.
     *
     * <p>This is a per-tool hint for providers that support deferred tool loading (such as the
     * OpenAI Responses {@code tool_search} server tool). The tool name and description remain
     * visible to the model, while the parameter schema is loaded only after a tool search.
     * Providers without deferred loading support ignore this flag.
     *
     * @return true to defer this tool's schema until tool search loads it
     */
    boolean deferLoading() default false;

    /**
     * Whether the tool only reads data without observable side effects.
     *
     * <p>Read-only tools are auto-allowed under {@code PermissionMode.EXPLORE} and
     * {@code ACCEPT_EDITS}, mirroring the {@code ToolBase.isReadOnly()} contract.
     *
     * @return true if this tool performs no mutation
     */
    boolean readOnly() default false;

    /**
     * Whether the tool is safe to invoke concurrently with itself.
     *
     * <p>When false, the framework serialises invocations of this tool inside a parallel batch.
     * Defaults to {@code true} to match the typical pure-function shape of {@code @Tool} methods.
     *
     * @return true if multiple invocations may run in parallel without coordination
     */
    boolean concurrencySafe() default true;

    /**
     * Whether large-tool-result eviction may offload this tool's results to a workspace file,
     * leaving a head+tail preview in the conversation.
     *
     * <p>This is an intrinsic declaration of how the tool's output degrades, read by
     * context-management consumers — not a decision to be made by matching tool names. Declare
     * {@code false}
     * when the result is the requested content itself and a file pointer would defeat the call
     * (e.g. tools whose results are already paginated); leave {@code true} for incidental or
     * verbose output. Configured exclusion lists are user overrides on top of declarations.
     *
     * @return true if this tool's results may be offloaded by eviction
     */
    boolean evictable() default true;

    /**
     * Whether aggregate tool-result pruning may replace this tool's older results with a
     * head+tail preview.
     *
     * <p>Same intrinsic-declaration contract as {@link #evictable()}, for the pruning pass:
     * declare {@code false} when a preview is not enough to reconstruct the tool's value and the
     * full text must survive in the conversation (retrieval tools whose matches are the content).
     *
     * @return true if this tool's results may be pruned to a preview
     */
    boolean prunable() default true;

    /**
     * Whether the tool manages its own timeout instead of the ordinary tool execution timeout.
     * Parent cancellation still propagates to the tool.
     *
     * @return true if the tool owns its timeout budget
     */
    boolean timeoutManaged() default false;

    /**
     * Whether the tool is executed outside the framework.
     *
     * <p>External tools never run their {@code callAsync} body through Toolkit execution. The
     * agent loop surfaces the call to the caller via a {@code TOOL_SUSPENDED} message.
     *
     * @return true if this tool should be surfaced as a suspended call
     */
    boolean externalTool() default false;

    /**
     * Whether this tool is a system capability exempt from grant-layer trimming.
     * Only mark framework/infrastructure tools; business tools marked system bypass
     * per-user capability trimming entirely.
     */
    boolean system() default false;

    /**
     * Whether the tool requires the agent state to be injected at call time.
     *
     * <p>When true, the method signature must declare exactly one
     * {@code io.agentscope.core.state.AgentState} parameter; the framework excludes that
     * parameter from the JSON schema and binds the live state at invocation.
     *
     * @return true if the tool method consumes the agent state
     */
    boolean stateInjected() default false;

    /**
     * Whether to return this tool's result directly to the caller as the turn's final
     * assistant message, bypassing the next model reasoning iteration.
     *
     * <p>The flag is invisible to the model — it is not part of the tool schema — so it
     * never influences the model's decision to call the tool; it only controls what
     * happens after a successful call.
     *
     * <p>In a batch, this takes effect only when <em>every</em> executed tool in the
     * round has {@code returnDirect = true} <em>and</em> the round yields only
     * {@code SUCCESS} results; otherwise all results are fed back to the model.
     *
     * <p>The flag applies wherever the tool's successful result is produced: for tools
     * executed by the framework, and for results supplied by the caller when resuming
     * after {@code TOOL_SUSPENDED} (e.g. {@code externalTool = true} tools) — in both
     * cases the result is returned as the turn's final assistant message, in place of
     * a closing model call. Boundary: a batch resolved across multiple resumes, or
     * mixing externally supplied and framework-executed results, is always fed back
     * to the model.
     *
     * <p>Because the successful result is presented to the caller as the turn's final
     * answer, tools declaring {@code returnDirect = true} should ensure successful
     * results always produce presentable content blocks — never an empty output list.
     * The closing answer's event projection is text-only: non-text blocks (e.g. images)
     * still travel with the message-level result but emit no text events, so a text-only
     * consumer sees the final answer only if it is text. A zero-block result is skipped
     * in the closing message; if the whole batch yields nothing, a defensive {@code "(no
     * output)"} placeholder is shown instead.
     *
     * @return true to short-circuit the ReAct loop after execution
     */
    boolean returnDirect() default false;

    /**
     * Sensitive filenames that must require explicit permission for this tool.
     *
     * <p>An empty array sticks with the default list maintained by {@code ToolBase}.
     *
     * @return additional dangerous filenames; empty means use defaults
     */
    String[] dangerousFiles() default {};

    /**
     * Sensitive directory names whose presence in any path segment marks the path dangerous.
     *
     * <p>An empty array sticks with the default list maintained by {@code ToolBase}.
     *
     * @return additional dangerous directory names; empty means use defaults
     */
    String[] dangerousDirectories() default {};

    /**
     * Names of parameters that represent file paths operated on by this tool.
     *
     * <p>When non-empty, the default {@code checkPermissions} in {@code ToolBase} applies a
     * path-aware evaluation to the declared parameters. For local tools, this includes registered
     * preset values.
     *
     * <ul>
     *   <li>each declared parameter must be a non-blank path string or a non-empty list of such
     *       strings to qualify for auto-allow;</li>
     *   <li>a dangerous path — evaluated at both the JVM-CWD-anchored form and the tool's
     *       execution landing point (see {@link ToolFilePathResolver}) — returns a bypass-immune
     *       Safety-ASK, and unresolvable paths fail closed as dangerous;</li>
     *   <li>under {@code PermissionMode.ACCEPT_EDITS} the call is auto-allowed only when every
     *       declared path provably resolves inside a configured working directory.</li>
     * </ul>
     *
     * <p>Anything else returns PASSTHROUGH so the engine's rule tables and mode defaults decide;
     * tools that leave this empty keep the plain PASSTHROUGH self-check. See {@code
     * ToolBase#checkPermissions(Map, PermissionContextState)} for the full evaluation order.
     *
     * <p>Example:
     *
     * <pre>{@code
     * @Tool(
     *     name = "write_file",
     *     description = "Write content to a file",
     *     filePathParams = {"path"})
     * public String writeFile(@ToolParam(name = "path", ...) String path, ...) {
     *     ...
     * }
     * }</pre>
     *
     * @return parameter names carrying file paths; empty means no path-aware self-check
     */
    String[] filePathParams() default {};

    /**
     * Custom result converter for this tool.
     *
     * <p>Converters transform tool method return values into {@link io.agentscope.core.message.ToolResultBlock}
     * instances suitable for LLM consumption. Use custom converters to:
     * <ul>
     *   <li>Filter sensitive data from results</li>
     *   <li>Format output in specific ways</li>
     *   <li>Add metadata to results</li>
     *   <li>Compress or summarize large outputs</li>
     * </ul>
     *
     * <p><b>Usage Example:</b>
     * <pre>{@code
     * @Tool(
     *     name = "get_data",
     *     converter = CustomJsonConverter.class
     * )
     * public MyData getData(String id) {
     *     return dataService.findById(id);
     * }
     * }</pre>
     *
     * <p>If not specified, the default converter ({@link DefaultToolResultConverter}) is used,
     * which provides JSON serialization with schema information.
     *
     * <p><b>Note:</b> If you need complex processing with multiple steps, implement your own
     * converter that combines the necessary logic.
     *
     * @return Converter class
     * @see ToolResultConverter
     * @see DefaultToolResultConverter
     */
    Class<? extends ToolResultConverter> converter() default DefaultToolResultConverter.class;
}
