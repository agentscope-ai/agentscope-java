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
package io.agentscope.extensions.model.openai.compat.deepseek;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ModelProvenance;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import io.agentscope.extensions.model.openai.dto.OpenAIResponse;
import io.agentscope.extensions.model.openai.dto.OpenAITool;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Formatter for DeepSeek Chat models (deepseek-flash, deepseek-v4-pro).
 *
 * <p>DeepSeek API has the following specific requirements:
 * <ul>
 *   <li>System/user/assistant {@code name} fields are allowed</li>
 *   <li>Omits strict parameter in tool definitions</li>
 *   <li>reasoning_content is preserved for all assistant messages and backfilled when
 *       missing</li>
 * </ul>
 *
 * <p>Usage:
 * <pre>{@code
 * OpenAIChatModel.builder()
 *     .formatter(new DeepSeekFormatter())
 *     .modelName("deepseek-flash")
 *     .baseUrl("https://api.deepseek.com")
 *     .apiKey(apiKey)
 *     .build();
 * }</pre>
 *
 * @see <a href="https://api-docs.deepseek.com/guides/thinking_mode#tool-calls">DeepSeek Thinking Mode</a>
 */
public class DeepSeekFormatter extends OpenAIChatFormatter {

    /** Response metadata containing server-side steps and their sources, including image URLs. */
    public static final String SERVER_TOOL_CALLS = "deepseek.server_tool_calls";

    /** Response metadata containing URL citations and their ranges in the answer. */
    public static final String ANNOTATIONS = "deepseek.annotations";

    /** Response metadata containing search, image search and fetch counts. */
    public static final String SERVER_TOOL_USE = "deepseek.server_tool_use";

    private static final String WEB_SEARCH = "deepseek_web_search";
    private static final String STREAMED_STEPS = "deepseek.streamed_steps";
    private final boolean appendEmptyUserIfEndsWithAssistant;
    private final boolean webSearch;

    public DeepSeekFormatter() {
        this(false);
    }

    /**
     * Create a DeepSeek formatter with optional empty user message appending.
     *
     * @param appendEmptyUserIfEndsWithAssistant if true, append an empty user message when the
     *     conversation ends with an assistant message to avoid API errors
     */
    public DeepSeekFormatter(boolean appendEmptyUserIfEndsWithAssistant) {
        this(appendEmptyUserIfEndsWithAssistant, false);
    }

    /**
     * @param appendEmptyUserIfEndsWithAssistant append a user message after a final assistant turn
     * @param webSearch allow DeepSeek to search the web or search by image on the server
     */
    public DeepSeekFormatter(boolean appendEmptyUserIfEndsWithAssistant, boolean webSearch) {
        this.appendEmptyUserIfEndsWithAssistant = appendEmptyUserIfEndsWithAssistant;
        this.webSearch = webSearch;
    }

    @Override
    public void applyOptions(
            OpenAIRequest request, GenerateOptions options, GenerateOptions defaultOptions) {
        super.applyOptions(request, options, defaultOptions);
        addWebSearch(request);
    }

    @Override
    public void applyTools(OpenAIRequest request, List<ToolSchema> tools) {
        super.applyTools(request, tools);
        addWebSearch(request);
    }

    // The model and the formatter's buildRequest helper apply tools and options in opposite
    // orders. The model also skips applyTools entirely when there are no local tools.
    private void addWebSearch(OpenAIRequest request) {
        if (!webSearch) {
            return;
        }
        if (request.getExtraParams() != null && request.getExtraParams().containsKey("tools")) {
            throw new IllegalArgumentException(
                    "Use either webSearch or a custom tools body parameter");
        }
        List<OpenAITool> tools = request.getTools();
        if (tools != null && tools.stream().anyMatch(tool -> WEB_SEARCH.equals(tool.getType()))) {
            return;
        }
        tools = tools == null ? new ArrayList<>() : new ArrayList<>(tools);
        OpenAITool search = new OpenAITool();
        search.setType(WEB_SEARCH);
        tools.add(search);
        request.setTools(tools);
    }

    @Override
    public ChatResponse parseResponse(OpenAIResponse response, Instant startTime) {
        ChatResponse parsed = super.parseResponse(response, startTime);
        // The last delta carries the complete steps and citations. Usage can arrive separately.
        var choice = response.getFirstChoice();
        var message = choice == null ? null : choice.getEffectiveMessage();
        var usage = response.getUsage();
        Map<String, Object> metadata = new HashMap<>();
        if (message != null && message.getServerToolCalls() != null) {
            metadata.put(SERVER_TOOL_CALLS, message.getServerToolCalls());
            if (response.isChunk()) {
                metadata.put(STREAMED_STEPS, true);
            }
        }
        if (message != null && message.getAnnotations() != null) {
            metadata.put(ANNOTATIONS, message.getAnnotations());
        }
        if (usage != null && usage.getServerToolUse() != null) {
            metadata.put(SERVER_TOOL_USE, usage.getServerToolUse());
        }
        return ModelProvenance.attachMetadata(parsed, metadata);
    }

    @Override
    protected OpenAIMessage convertMessage(Msg msg, boolean hasMedia) {
        OpenAIMessage message = super.convertMessage(msg, hasMedia);
        if (msg.getRole() == MsgRole.ASSISTANT
                && msg.getMetadata() != null
                && msg.getMetadata().get(SERVER_TOOL_CALLS) instanceof List<?> steps) {
            message.setServerToolCalls(steps);
            // Streaming concatenates all steps. Only the final reasoning belongs at the top
            // level on replay. Prior steps already carry their own reasoning_content.
            String thinking = message.getReasoningContent();
            if (thinking != null && Boolean.TRUE.equals(msg.getMetadata().get(STREAMED_STEPS))) {
                int offset = 0;
                for (Object step : steps) {
                    if (step instanceof Map<?, ?> fields
                            && fields.get("reasoning_content") instanceof String prefix
                            && thinking.startsWith(prefix, offset)) {
                        offset += prefix.length();
                    }
                }
                message.setReasoningContent(thinking.substring(offset));
            }
        }
        return message;
    }

    @Override
    protected List<OpenAIMessage> doFormat(List<Msg> msgs) {
        return doFormat(msgs, null);
    }

    @Override
    protected List<OpenAIMessage> doFormat(List<Msg> msgs, GenerateOptions options) {
        List<OpenAIMessage> messages = super.doFormat(msgs, options);
        messages = applyDeepSeekFixes(messages);
        if (appendEmptyUserIfEndsWithAssistant) {
            messages = appendEmptyUserIfNeeded(messages);
        }
        return messages;
    }

    @Override
    protected boolean supportsStrict() {
        return false;
    }

    /**
     * Apply DeepSeek-specific message format fixes.
     *
     * <p>DeepSeek API requires (thinking mode, requests carrying tools): reasoning_content
     * must be fully passed back for <b>all</b> assistant turns — even turns without tool
     * calls; otherwise the API returns HTTP 400 ("The reasoning_content in the thinking mode
     * must be passed back to the API").
     * @see <a href="https://api-docs.deepseek.com/guides/thinking_mode#tool-calls">DeepSeek
     *     Thinking Mode / Tool Calls</a>
     */
    static List<OpenAIMessage> applyDeepSeekFixes(List<OpenAIMessage> messages) {
        for (OpenAIMessage msg : messages) {
            // Backfill missing reasoning_content
            if ("assistant".equals(msg.getRole()) && msg.getReasoningContent() == null) {
                msg.setReasoningContent("");
            }
        }
        return messages;
    }

    /**
     * Append an empty user message if the conversation ends with an assistant message.
     *
     * <p>Some DeepSeek API scenarios require the conversation to not end with an assistant message.
     *
     * @param messages the messages to check
     * @return messages with an empty user message appended if needed
     */
    static List<OpenAIMessage> appendEmptyUserIfNeeded(List<OpenAIMessage> messages) {
        if (messages.isEmpty()
                || !"assistant".equals(messages.get(messages.size() - 1).getRole())) {
            return messages;
        }
        List<OpenAIMessage> result = new ArrayList<>(messages);
        result.add(OpenAIMessage.builder().role("user").content("").build());
        return result;
    }
}
