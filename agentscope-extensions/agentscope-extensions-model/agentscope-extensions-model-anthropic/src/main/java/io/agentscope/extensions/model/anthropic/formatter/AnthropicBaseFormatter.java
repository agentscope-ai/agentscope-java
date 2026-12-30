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
package io.agentscope.extensions.model.anthropic.formatter;

import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.MessageContentParam;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.TextBlockParam;
import io.agentscope.core.formatter.AbstractBaseFormatter;
import io.agentscope.core.internal.PromptCacheMetadata;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.anthropic.tool.AnthropicServerTool;
import java.util.ArrayList;
import java.util.List;

/**
 * Abstract base formatter for Anthropic API with shared logic for handling Anthropic-specific
 * requirements.
 *
 * <p>This class handles:
 *
 * <ul>
 *   <li>System message extraction and application (Anthropic requires system via system parameter)
 *   <li>Tool choice configuration with GenerateOptions
 * </ul>
 */
public abstract class AnthropicBaseFormatter
        extends AbstractBaseFormatter<MessageParam, Object, MessageCreateParams.Builder> {

    static final int MAX_CACHE_MARKERS = 4;

    protected final AnthropicMessageConverter messageConverter;

    /** Thread-local storage for generation options (passed from applyOptions to applyTools). */
    private final ThreadLocal<RequestOptions> currentOptions = new ThreadLocal<>();

    // Keep the two sources separate: a per-call thinking object replaces a default budget,
    // and a per-call budget replaces a default thinking object as a whole.
    private record RequestOptions(GenerateOptions options, GenerateOptions defaults) {}

    /**
     * Thread-local storage for non-message cache markers already reserved on the request (e.g.,
     * tools and system prompt).
     */
    private final ThreadLocal<Integer> currentReservedCacheMarkers = new ThreadLocal<>();

    protected AnthropicBaseFormatter() {
        this.messageConverter = new AnthropicMessageConverter(this::convertToolResultToString);
    }

    /**
     * Apply generation options to Anthropic request parameters.
     *
     * @param paramsBuilder Anthropic request parameters builder
     * @param options Generation options to apply
     * @param defaultOptions Default options to use if options parameter is null
     */
    @Override
    public void applyOptions(
            MessageCreateParams.Builder paramsBuilder,
            GenerateOptions options,
            GenerateOptions defaultOptions) {
        currentOptions.remove();
        AnthropicToolsHelper.applyOptions(paramsBuilder, options, defaultOptions);
        currentOptions.set(new RequestOptions(options, defaultOptions));
    }

    /**
     * Apply tool schemas to Anthropic request parameters. This method uses the options saved from
     * applyOptions to apply tool choice configuration.
     *
     * @param paramsBuilder Anthropic request parameters builder
     * @param tools List of tool schemas to apply (may be null or empty)
     */
    @Override
    public void applyTools(MessageCreateParams.Builder paramsBuilder, List<ToolSchema> tools) {
        applyTools(paramsBuilder, tools, List.of());
    }

    /**
     * Apply client tools and Anthropic built-in server tools as one tool set.
     *
     * @param paramsBuilder Anthropic request parameters
     * @param tools client tool schemas
     * @param serverTools Anthropic server tools
     */
    public void applyTools(
            MessageCreateParams.Builder paramsBuilder,
            List<ToolSchema> tools,
            List<AnthropicServerTool> serverTools) {
        RequestOptions options = currentOptions.get();

        try {
            AnthropicToolsHelper.applyToolsWithCacheMarker(
                    paramsBuilder,
                    tools,
                    serverTools,
                    options != null ? options.options() : null,
                    options != null ? options.defaults() : null,
                    automaticPrefixCacheControl);
        } finally {
            // Clean up thread-local storage even when tool validation fails.
            currentOptions.remove();
        }
    }

    /**
     * Extract and apply system message if present. Anthropic API requires system message to be set
     * via the system parameter, not as a message.
     *
     * <p>This method is called by Model to extract the first system message from the messages list
     * and apply it to the system parameter.
     *
     * @param paramsBuilder Anthropic request parameters builder
     * @param messages All messages including potential system message
     */
    public void applySystemMessage(MessageCreateParams.Builder paramsBuilder, List<Msg> messages) {
        applySystemMessage(paramsBuilder, messages, false);
    }

    /**
     * Extract and apply system message if present, optionally marking it for prompt caching.
     *
     * <p>When {@code cacheControlEnabled} is true, the system prompt is sent as text blocks with
     * <code>cache_control: {"type": "ephemeral"}</code>. If the leading system message declares a
     * stable cache prefix via {@link MessageMetadataKeys#SYSTEM_CACHE_PREFIX_BLOCKS}, the
     * breakpoint is placed after the stable prefix block and trailing volatile blocks are emitted
     * without a cache breakpoint so volatile updates do not invalidate the cached prefix. An
     * explicit {@link MessageMetadataKeys#CACHE_CONTROL} boolean on the first system message
     * overrides {@code cacheControlEnabled}.
     *
     * @param paramsBuilder Anthropic request parameters builder
     * @param messages All messages including potential system message
     * @param cacheControlEnabled whether prompt caching is enabled
     */
    public void applySystemMessage(
            MessageCreateParams.Builder paramsBuilder,
            List<Msg> messages,
            boolean cacheControlEnabled) {
        if (!shouldCacheSystemMessage(messages, cacheControlEnabled)) {
            String systemMessage = messageConverter.extractSystemMessage(messages);
            if (systemMessage == null || systemMessage.isEmpty()) {
                return;
            }
            paramsBuilder.system(systemMessage);
            return;
        }

        CacheControlEphemeral systemCacheControl =
                messages != null
                                && !messages.isEmpty()
                                && messages.get(0).getRole() == MsgRole.SYSTEM
                                && Boolean.TRUE.equals(cacheControlDirective(messages.get(0)))
                        ? buildCacheControl(this.cacheTtl)
                        : automaticPrefixCacheControl;
        List<TextBlockParam> systemBlocks = buildCachedSystemBlocks(messages, systemCacheControl);
        if (!systemBlocks.isEmpty()) {
            paramsBuilder.systemOfTextBlockParams(systemBlocks);
        }
    }

    private List<TextBlockParam> buildCachedSystemBlocks(
            List<Msg> messages, CacheControlEphemeral systemCacheControl) {
        List<String> textBlocks = messageConverter.extractSystemTextBlocks(messages);
        if (textBlocks.isEmpty()) {
            return List.of();
        }
        Msg first = messages.get(0);
        Object prefixObj =
                first.getMetadata() == null
                        ? null
                        : first.getMetadata().get(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS);
        if (prefixObj instanceof Number prefixNum) {
            int prefixCount = prefixNum.intValue();
            if (prefixCount == 0) {
                String volatileOnly = String.join("\n", textBlocks);
                return volatileOnly.isEmpty()
                        ? List.of()
                        : List.of(TextBlockParam.builder().text(volatileOnly).build());
            }
            if (prefixCount >= 1 && prefixCount < textBlocks.size()) {
                String stablePrefix = String.join("\n", textBlocks.subList(0, prefixCount));
                String volatileSuffix =
                        String.join("\n", textBlocks.subList(prefixCount, textBlocks.size()));
                if (!stablePrefix.isEmpty() && !volatileSuffix.isEmpty()) {
                    return List.of(
                            TextBlockParam.builder()
                                    .text(stablePrefix)
                                    .cacheControl(systemCacheControl)
                                    .build(),
                            TextBlockParam.builder().text(volatileSuffix).build());
                }
            }
        }

        String systemMessage = String.join("\n", textBlocks);
        if (systemMessage.isEmpty()) {
            return List.of();
        }
        return List.of(
                TextBlockParam.builder()
                        .text(systemMessage)
                        .cacheControl(systemCacheControl)
                        .build());
    }

    /**
     * Format AgentScope messages using request-scoped generation options while accounting for
     * cache-control breakpoints already reserved on tools and system prompts.
     *
     * @param msgs list of AgentScope messages
     * @param options request-scoped generation options; may be {@code null}
     * @param reservedCacheMarkers number of cache breakpoints already placed outside messages
     * @return formatted Anthropic messages
     */
    public List<MessageParam> format(
            List<Msg> msgs, GenerateOptions options, int reservedCacheMarkers) {
        Integer previous = currentReservedCacheMarkers.get();
        currentReservedCacheMarkers.set(Math.max(0, reservedCacheMarkers));
        try {
            return format(msgs, options);
        } finally {
            if (previous == null) {
                currentReservedCacheMarkers.remove();
            } else {
                currentReservedCacheMarkers.set(previous);
            }
        }
    }

    int reservedCacheMarkers() {
        Integer reserved = currentReservedCacheMarkers.get();
        return reserved != null ? reserved : 0;
    }

    static Boolean cacheControlDirective(Msg msg) {
        return PromptCacheMetadata.directive(msg);
    }

    static Boolean messageCacheDirective(Msg msg) {
        Boolean directive = cacheControlDirective(msg);
        if (directive == null
                && msg != null
                && PromptCacheMetadata.isThinkingOnly(msg.getContent())) {
            return Boolean.FALSE;
        }
        return directive;
    }

    static Boolean lastExplicitCacheDirective(List<Msg> messages) {
        if (messages == null) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg msg = messages.get(i);
            if (msg == null || PromptCacheMetadata.isThinkingOnly(msg.getContent())) {
                continue;
            }
            Boolean directive = cacheControlDirective(msg);
            if (directive != null) {
                return directive;
            }
        }
        return null;
    }

    static boolean shouldCacheSystemMessage(List<Msg> messages, boolean cacheControlEnabled) {
        if (messages != null
                && !messages.isEmpty()
                && messages.get(0).getRole() == MsgRole.SYSTEM) {
            Boolean directive = cacheControlDirective(messages.get(0));
            if (directive != null) {
                return directive;
            }
        }
        return cacheControlEnabled;
    }

    /** Shared ephemeral cache control marker for prompt caching. */
    static final CacheControlEphemeral EPHEMERAL_CACHE_CONTROL =
            CacheControlEphemeral.builder().build();

    /** TTL for ephemeral cache control, set once at model construction. */
    private String cacheTtl;

    // Distinguish framework-managed automatic markers from explicit ones by object identity.
    private CacheControlEphemeral automaticPrefixCacheControl =
            CacheControlEphemeral.builder().build();

    CacheControlEphemeral automaticPrefixCacheControl() {
        return automaticPrefixCacheControl;
    }

    /** Configure the TTL applied to prompt-caching markers (e.g. {@code "1h"}). */
    public void cacheTtl(String cacheTtl) {
        this.cacheTtl = cacheTtl;
        this.automaticPrefixCacheControl = buildCacheControl(cacheTtl).toBuilder().build();
    }

    /**
     * Build a {@link CacheControlEphemeral} applying the configured TTL. When no TTL is set
     * the shared default ephemeral marker is returned.
     */
    static CacheControlEphemeral buildCacheControl(String cacheTtl) {
        if (cacheTtl == null || cacheTtl.isEmpty()) {
            return EPHEMERAL_CACHE_CONTROL;
        }
        return CacheControlEphemeral.builder().ttl(CacheControlEphemeral.Ttl.of(cacheTtl)).build();
    }

    /**
     * Apply the automatic cache control strategy to formatted messages.
     *
     * <p>Adds <code>cache_control: {"type": "ephemeral"}</code> to the last cacheable content
     * block of the last message. Anthropic caches everything up to and including the marked
     * block, so this caches the entire conversation prefix across turns.
     *
     * @param formattedMessages the formatted Anthropic messages
     * @return the messages with cache control applied
     */
    public List<MessageParam> applyCacheControl(List<MessageParam> formattedMessages) {
        if (formattedMessages == null || formattedMessages.isEmpty()) {
            return formattedMessages;
        }

        int lastIdx = formattedMessages.size() - 1;
        MessageParam last = formattedMessages.get(lastIdx);
        CacheControlEphemeral cacheControl = buildCacheControl(this.cacheTtl);
        MessageParam marked = markLastCacheableBlock(last, cacheControl);
        if (marked == last) {
            return formattedMessages;
        }

        List<MessageParam> result = new ArrayList<>(formattedMessages);
        result.set(lastIdx, marked);
        return result;
    }

    List<MessageParam> applyCacheControlPolicy(
            List<MessageParam> formattedMessages,
            List<Boolean> cacheDirectives,
            GenerateOptions options,
            int reservedMarkers) {
        if (formattedMessages == null || formattedMessages.isEmpty()) {
            return formattedMessages;
        }
        if (cacheDirectives == null || formattedMessages.size() != cacheDirectives.size()) {
            throw new IllegalStateException(
                    "Cache-control directives do not match formatted messages");
        }

        CacheControlEphemeral cacheControl = buildCacheControl(this.cacheTtl);
        List<MessageParam> result = new ArrayList<>(formattedMessages);
        boolean updated = false;
        for (int i = 0; i < result.size(); i++) {
            if (Boolean.TRUE.equals(cacheDirectives.get(i))) {
                MessageParam original = result.get(i);
                MessageParam marked = markLastCacheableBlock(original, cacheControl, true);
                if (marked != original) {
                    result.set(i, marked);
                    updated = true;
                }
            }
        }

        List<MessageParam> working = updated ? result : formattedMessages;
        return applyAutomaticCacheControl(working, cacheDirectives, options, reservedMarkers);
    }

    List<MessageParam> applyAutomaticCacheControl(
            List<MessageParam> formattedMessages,
            List<Boolean> cacheDirectives,
            GenerateOptions options,
            int reservedMarkers) {
        if (formattedMessages == null
                || formattedMessages.isEmpty()
                || options == null
                || !Boolean.TRUE.equals(options.getCacheControl())) {
            return formattedMessages;
        }
        if (cacheDirectives == null || formattedMessages.size() != cacheDirectives.size()) {
            throw new IllegalStateException(
                    "Cache-control directives do not match formatted messages");
        }

        int totalMarkers = Math.max(0, reservedMarkers) + countCacheMarkers(formattedMessages);
        if (totalMarkers >= MAX_CACHE_MARKERS) {
            return formattedMessages;
        }

        CacheControlEphemeral cacheControl = buildCacheControl(this.cacheTtl);
        for (int i = formattedMessages.size() - 1; i >= 0; i--) {
            Boolean directive = cacheDirectives.get(i);
            MessageParam original = formattedMessages.get(i);
            if (Boolean.TRUE.equals(directive) && countCacheMarkers(List.of(original)) > 0) {
                break;
            }
            if (directive != null) {
                continue;
            }
            MessageParam marked = markLastCacheableBlock(original, cacheControl, true);
            if (marked != original) {
                List<MessageParam> result = new ArrayList<>(formattedMessages);
                result.set(i, marked);
                return result;
            }
        }
        return formattedMessages;
    }

    static int countCacheMarkers(List<MessageParam> messages) {
        int count = 0;
        for (MessageParam message : messages) {
            MessageContentParam content = message.content();
            if (!content.isContentBlockParams()) {
                continue;
            }
            for (ContentBlockParam block : content.asContentBlockParams()) {
                if (block.cacheControl().isPresent()) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * Return a copy of the message whose last cacheable content block carries ephemeral
     * cache_control. String content is converted to a single text block so cache_control can be
     * attached. Returns the original instance when nothing can be marked.
     */
    private static MessageParam markLastCacheableBlock(
            MessageParam message, CacheControlEphemeral cacheControl) {
        return markLastCacheableBlock(message, cacheControl, false);
    }

    private static MessageParam markLastCacheableBlock(
            MessageParam message, CacheControlEphemeral cacheControl, boolean skipEmptyText) {
        if (!message.isUser() && !message.isAssistant() && !message.isSystem()) {
            return message;
        }
        MessageContentParam content = message.content();

        if (content.isString()) {
            if (skipEmptyText && content.asString().isEmpty()) {
                return message;
            }
            TextBlockParam text =
                    TextBlockParam.builder()
                            .text(content.asString())
                            .cacheControl(cacheControl)
                            .build();
            return withContentBlocks(message, List.of(ContentBlockParam.ofText(text)));
        }

        if (content.isContentBlockParams()) {
            List<ContentBlockParam> blocks = new ArrayList<>(content.asContentBlockParams());
            for (int i = blocks.size() - 1; i >= 0; i--) {
                ContentBlockParam block = blocks.get(i);
                if (skipEmptyText && block.isText() && block.asText().text().isEmpty()) {
                    continue;
                }
                if (skipEmptyText && block.cacheControl().isPresent()) {
                    return message;
                }
                ContentBlockParam marked = withCacheControl(block, cacheControl);
                if (marked == null) {
                    continue;
                }
                blocks.set(i, marked);
                return withContentBlocks(message, blocks);
            }
        }

        return message;
    }

    private static MessageParam withContentBlocks(
            MessageParam message, List<ContentBlockParam> blocks) {
        if (message.isUser()) {
            return MessageParam.ofUser(
                    message.asUser().toBuilder().contentOfContentBlockParams(blocks).build());
        }
        if (message.isAssistant()) {
            return MessageParam.ofAssistant(
                    message.asAssistant().toBuilder().contentOfContentBlockParams(blocks).build());
        }
        return MessageParam.ofSystem(
                message.asSystem().toBuilder()
                        .contentOfBlocks(blocks.stream().map(ContentBlockParam::asText).toList())
                        .build());
    }

    /**
     * Return a copy of the block with ephemeral cache_control attached, or {@code null} when the
     * block type does not support cache_control (e.g. thinking blocks).
     */
    private static ContentBlockParam withCacheControl(
            ContentBlockParam block, CacheControlEphemeral cacheControl) {
        if (block.isText()) {
            return ContentBlockParam.ofText(
                    block.asText().toBuilder().cacheControl(cacheControl).build());
        }
        if (block.isDocument()) {
            return ContentBlockParam.ofDocument(
                    block.asDocument().toBuilder().cacheControl(cacheControl).build());
        }
        if (block.isImage()) {
            return ContentBlockParam.ofImage(
                    block.asImage().toBuilder().cacheControl(cacheControl).build());
        }
        if (block.isToolUse()) {
            return ContentBlockParam.ofToolUse(
                    block.asToolUse().toBuilder().cacheControl(cacheControl).build());
        }
        if (block.isToolResult()) {
            return ContentBlockParam.ofToolResult(
                    block.asToolResult().toBuilder().cacheControl(cacheControl).build());
        }
        return null;
    }
}
