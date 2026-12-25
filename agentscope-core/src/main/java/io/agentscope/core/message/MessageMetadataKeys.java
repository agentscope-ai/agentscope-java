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
package io.agentscope.core.message;

/**
 * Constants for well-known message metadata keys.
 *
 * <p>This class defines standard metadata keys used across the framework
 * to ensure consistency and avoid magic strings.
 */
public final class MessageMetadataKeys {

    private MessageMetadataKeys() {
        // Prevent instantiation
    }

    /**
     * Metadata key to bypass history merging in multiagent formatters.
     *
     * <p>Messages with this flag set to {@code true} will be kept as separate messages
     * rather than being merged into conversation history when using multiagent formatters.
     *
     * <p><b>Type:</b> Boolean
     * <p><b>Example:</b>
     * <pre>{@code
     * Map<String, Object> metadata = new HashMap<>();
     * metadata.put(MessageMetadataKeys.BYPASS_MULTIAGENT_HISTORY_MERGE, true);
     * Msg msg = Msg.builder()
     *     .role(MsgRole.USER)
     *     .content(TextBlock.builder().text("Important reminder").build())
     *     .metadata(metadata)
     *     .build();
     * }</pre>
     */
    public static final String BYPASS_MULTIAGENT_HISTORY_MERGE = "_bypass_multiagent_history_merge";

    /**
     * Metadata key to mark structured output reminder messages.
     *
     * <p>This flag is used internally by ReActAgent to identify temporary reminder messages
     * that guide the model to use the generate_response tool for structured output.
     *
     * <p><b>Type:</b> Boolean
     * <p><b>Internal use only</b>
     */
    public static final String STRUCTURED_OUTPUT_REMINDER = "_structured_output_reminder";

    /**
     * Metadata key for the type of structured output reminder.
     *
     * <p>Stores the {@link io.agentscope.core.model.StructuredOutputReminder} mode
     * (e.g., TOOL_CHOICE, PROMPT) used when creating reminder messages. This allows
     * the hook to apply mode-specific behavior.
     *
     * <p><b>Type:</b> String (StructuredOutputReminder enum name)
     * <p><b>Internal use only</b>
     */
    public static final String STRUCTURED_OUTPUT_REMINDER_TYPE = "_structured_output_reminder_type";

    /**
     * Metadata key to indicate that summary generation failed after reaching max iterations.
     *
     * <p><b>Type:</b> Boolean
     * <p><b>Internal use only</b>
     */
    public static final String SUMMARY_FAILED = "_summary_failed";

    /**
     * Metadata key for chat usage statistics.
     *
     * <p>Contains token usage information (input tokens, output tokens, cached tokens, cache
     * creation tokens, reasoning tokens, tool-use prompt tokens, and time) accumulated during
     * model generation. This allows users to track token consumption for cost estimation and usage
     * monitoring.
     *
     * <p><b>Type:</b> {@link io.agentscope.core.model.ChatUsage}
     * <p><b>Example:</b>
     * <pre>{@code
     * Msg msg = agent.call(userMsg).block();
     * ChatUsage usage = msg.getChatUsage();
     * if (usage != null) {
     *     System.out.println("Input tokens: " + usage.getInputTokens());
     *     System.out.println("Output tokens: " + usage.getOutputTokens());
     *     System.out.println("Cached tokens: " + usage.getCachedTokens());
     *     System.out.println("Cache creation tokens: " + usage.getCacheCreationTokens());
     *     System.out.println("Reasoning tokens: " + usage.getReasoningTokens());
     *     System.out.println("Tool-use prompt tokens: " + usage.getToolUsePromptTokens());
     *     System.out.println("Total tokens: " + usage.getTotalTokens());
     * }
     * }</pre>
     */
    public static final String CHAT_USAGE = "_chat_usage";

    /** Metadata key marking that model generation stopped at its output token limit. */
    public static final String OUTPUT_LIMIT_REACHED = "_output_limit_reached";

    /**
     * Metadata key for the total usage of one agent invocation.
     *
     * <p>{@link #CHAT_USAGE} describes the single model call that produced a message, so on the
     * final reply of an invocation that called tools it only covers the last model call. This key
     * holds the sum over every model call the agent made during the invocation (reasoning steps,
     * summary and structured-output calls), as reported by its
     * {@link io.agentscope.core.event.ModelCallEndEvent}s. Calls made by subagents are not
     * included; they are reported on the subagent's own reply.
     *
     * <p>It is set on the reply returned by {@code call()} (and carried by
     * {@link io.agentscope.core.event.AgentResultEvent}). That reply is normally the final message
     * stored in the context, so the stored copy carries it too, one total per invocation. It is a
     * separate key, so summing {@link #CHAT_USAGE} over the context is unaffected and does not
     * double-count. It is absent when no model call reported usage.
     *
     * <p><b>Type:</b> {@link io.agentscope.core.model.ChatUsage}
     * <p><b>Example:</b>
     * <pre>{@code
     * Msg reply = agent.call(userMsg).block();
     * ChatUsage total = reply.getInvocationUsage(); // all model calls of this invocation
     * ChatUsage last = reply.getChatUsage();        // the call that produced this message
     * }</pre>
     */
    public static final String INVOCATION_USAGE = "_invocation_usage";

    /**
     * Metadata key for structured output data.
     *
     * <p>Contains the structured response data generated by the generate_response tool.
     * This key is used to isolate structured output from other metadata to avoid conflicts.
     *
     * <p><b>Type:</b> {@code Map<String, Object>} or user-defined POJO
     * <p><b>Example:</b>
     * <pre>{@code
     * Msg msg = agent.call(userMsg, WeatherResponse.class).block();
     * WeatherResponse response = msg.getStructuredData(WeatherResponse.class);
     * }</pre>
     */
    public static final String STRUCTURED_OUTPUT = "_structured_output";

    /**
     * Metadata key to explicitly mark a message for prompt caching or non-caching.
     *
     * <p>When set to {@code true}, the formatter adds <code>cache_control:
     * {"type": "ephemeral"}</code> to this message's final content block during formatting. When
     * set to {@code false}, automatic placement skips this message when selecting a breakpoint.
     * A later breakpoint can still cache a prefix containing this message.
     *
     * <p>Explicitly marked messages (either {@code true} or {@code false}) take priority over the
     * automatic strategy — they will not be overwritten.
     *
     * <p><b>Type:</b> Boolean
     * <p><b>Example:</b>
     * <pre>{@code
     * Map<String, Object> metadata = new HashMap<>();
     * metadata.put(MessageMetadataKeys.CACHE_CONTROL, true);
     * Msg msg = Msg.builder()
     *     .role(MsgRole.USER)
     *     .textContent("Important context to cache...")
     *     .metadata(metadata)
     *     .build();
     * }</pre>
     */
    public static final String CACHE_CONTROL = "_cache_control";

    /**
     * Metadata key marking an assistant message synthesized by the {@code returnDirect}
     * tool path (the tool result presented as the turn's final answer).
     *
     * <p><b>Type:</b> Boolean
     */
    public static final String TOOL_RETURN_DIRECT = "_tool_return_direct";

    /**
     * Metadata key indicating how many leading {@link TextBlock}s in a {@link MsgRole#SYSTEM}
     * message form the cacheable stable prefix when trailing volatile blocks are also present.
     *
     * <p>Anthropic prompt caching ({@code AnthropicBaseFormatter}) uses this boundary to place the
     * system {@code cache_control} breakpoint on the stable prefix block and emit trailing volatile
     * blocks without a cache breakpoint so volatile updates do not invalidate the stable
     * instruction prefix. A value of {@code 0} indicates that the system message contains only
     * volatile blocks and should not receive a system cache breakpoint.
     *
     * <p><b>Type:</b> Integer (count of leading {@link TextBlock}s, {@code 0 <= count < total text
     * blocks})
     */
    public static final String SYSTEM_CACHE_PREFIX_BLOCKS = "_system_cache_prefix_blocks";

    /**
     * Metadata key recording the model provider transport that produced an assistant message
     * (e.g. {@code "openai"}, {@code "anthropic"}, {@code "gemini"}).
     *
     * <p><b>Type:</b> String
     */
    public static final String MODEL_PROVIDER = "_model_provider";

    /**
     * Metadata key recording the requested model name that produced an assistant message.
     *
     * <p><b>Type:</b> String
     */
    public static final String MODEL_NAME = "_model_name";

    /**
     * Metadata key recording an opaque fingerprint of the normalized model endpoint URL
     * ({@code scheme://host[:port]/path}, excluding credentials and query parameters) that
     * produced an assistant message.
     *
     * <p><b>Type:</b> String
     */
    public static final String MODEL_ENDPOINT = "_model_endpoint";

    /**
     * Metadata key marking an assistant message produced after a one-shot request-local repair
     * retry stripped rejected model-bound reasoning metadata. Subsequent requests strip
     * model-bound reasoning metadata from messages before the latest marked assistant message
     * without mutating canonical history.
     *
     * <p><b>Type:</b> Boolean
     */
    public static final String REASONING_REPLAY_RESET = "_reasoning_replay_reset";
}
