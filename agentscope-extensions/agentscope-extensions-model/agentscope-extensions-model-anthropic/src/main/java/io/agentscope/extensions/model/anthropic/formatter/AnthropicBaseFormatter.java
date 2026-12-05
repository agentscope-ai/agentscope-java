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
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.model.anthropic.tool.AnthropicServerTool;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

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

    protected final AnthropicMessageConverter messageConverter;

    /** Thread-local storage for generation options (passed from applyOptions to applyTools). */
    private final ThreadLocal<GenerateOptions> currentOptions = new ThreadLocal<>();

    /** Per-request TTL scoped to doFormat(msgs, options) so doFormat(msgs) overrides still see it. */
    private final ThreadLocal<String> requestCacheTtl = new ThreadLocal<>();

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
        GenerateOptions effective = GenerateOptions.mergeOptions(options, defaultOptions);
        validateCacheOptions(effective);
        AnthropicToolsHelper.applyOptions(
                paramsBuilder, options, defaultOptions, resolveCacheTtl(effective));
        // Save effective options for applyTools only after request option validation succeeds.
        currentOptions.set(effective);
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
        GenerateOptions options = currentOptions.get();

        try {
            AnthropicToolsHelper.applyTools(
                    paramsBuilder, tools, serverTools, options, resolveCacheTtl(options));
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
     * without a cache breakpoint so volatile updates do not invalidate the cached prefix.
     *
     * @param paramsBuilder Anthropic request parameters builder
     * @param messages All messages including potential system message
     * @param cacheControlEnabled whether prompt caching is enabled
     */
    public void applySystemMessage(
            MessageCreateParams.Builder paramsBuilder,
            List<Msg> messages,
            boolean cacheControlEnabled) {
        if (!cacheControlEnabled) {
            String systemMessage = messageConverter.extractSystemMessage(messages);
            if (systemMessage == null || systemMessage.isEmpty()) {
                return;
            }
            paramsBuilder.system(systemMessage);
            return;
        }

        List<TextBlockParam> systemBlocks = buildCachedSystemBlocks(messages, this.cacheTtl);
        if (!systemBlocks.isEmpty()) {
            paramsBuilder.systemOfTextBlockParams(systemBlocks);
        }
    }

    /**
     * Extract and apply the leading system message honoring per-request TTL, manual block
     * breakpoints ({@link MessageMetadataKeys#CACHE_BREAKPOINT_BLOCKS}), message directives
     * ({@link MessageMetadataKeys#CACHE_CONTROL}), and legacy automatic {@code cacheControl(true)}.
     *
     * @param paramsBuilder Anthropic request parameters builder
     * @param messages all messages including potential leading system message
     * @param options effective generation options (may be null)
     */
    public void applySystemMessage(
            MessageCreateParams.Builder paramsBuilder,
            List<Msg> messages,
            GenerateOptions options) {
        validateCacheOptions(options);
        boolean legacyAutoCache = options != null && Boolean.TRUE.equals(options.getCacheControl());
        Msg first = messages == null || messages.isEmpty() ? null : messages.get(0);
        if (first == null || first.getRole() != MsgRole.SYSTEM) {
            applySystemMessage(paramsBuilder, messages, legacyAutoCache);
            return;
        }
        Boolean directive = cacheControlDirective(first);
        Set<Integer> breakpointBlocks = resolveBreakpointBlocks(first);
        if (breakpointBlocks.isEmpty() && !Boolean.TRUE.equals(directive)) {
            applySystemMessage(
                    paramsBuilder, messages, legacyAutoCache && !Boolean.FALSE.equals(directive));
            return;
        }
        boolean markEnd =
                Boolean.TRUE.equals(directive)
                        || (legacyAutoCache && !Boolean.FALSE.equals(directive));
        String effectiveTtl = resolveCacheTtl(options);

        if (!breakpointBlocks.isEmpty()) {
            CacheControlEphemeral cc = buildCacheControl(effectiveTtl);
            List<TextBlockParam> systemBlocks = new ArrayList<>();
            List<ContentBlock> rawBlocks = first.getContent();
            int lastTextIdx = -1;
            if (rawBlocks != null) {
                for (int i = 0; i < rawBlocks.size(); i++) {
                    if (rawBlocks.get(i) instanceof TextBlock tb) {
                        TextBlockParam.Builder tbBuilder =
                                TextBlockParam.builder().text(tb.getText());
                        if (breakpointBlocks.contains(i)) {
                            tbBuilder.cacheControl(cc);
                        }
                        systemBlocks.add(tbBuilder.build());
                        lastTextIdx = systemBlocks.size() - 1;
                    }
                }
            }
            if (markEnd && lastTextIdx >= 0) {
                TextBlockParam last = systemBlocks.get(lastTextIdx);
                if (last.cacheControl().isEmpty()) {
                    systemBlocks.set(lastTextIdx, last.toBuilder().cacheControl(cc).build());
                }
            }
            if (!systemBlocks.isEmpty()) {
                paramsBuilder.systemOfTextBlockParams(systemBlocks);
            }
            return;
        }

        String systemMessage = messageConverter.extractSystemMessage(messages);
        if (systemMessage != null && !systemMessage.isEmpty()) {
            paramsBuilder.systemOfTextBlockParams(
                    List.of(
                            TextBlockParam.builder()
                                    .text(systemMessage)
                                    .cacheControl(buildCacheControl(effectiveTtl))
                                    .build()));
        }
    }

    private List<TextBlockParam> buildCachedSystemBlocks(List<Msg> messages, String effectiveTtl) {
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
                                    .cacheControl(buildCacheControl(effectiveTtl))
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
                        .cacheControl(buildCacheControl(effectiveTtl))
                        .build());
    }

    /** Shared ephemeral cache control marker for prompt caching. */
    static final CacheControlEphemeral EPHEMERAL_CACHE_CONTROL =
            CacheControlEphemeral.builder().build();

    /** TTL for ephemeral cache control, set once at model construction. */
    private String cacheTtl;

    /** Configure the TTL applied to prompt-caching markers (e.g. {@code "1h"}). */
    public void cacheTtl(String cacheTtl) {
        this.cacheTtl = cacheTtl;
    }

    public static void validateCacheOptions(GenerateOptions options) {
        if (options != null
                && Boolean.TRUE.equals(options.getCacheControl())
                && options.getPromptCache() != null
                && !options.getPromptCache().isEmpty()) {
            throw new IllegalArgumentException(
                    "GenerateOptions.cacheControl(true) cannot be combined with"
                            + " GenerateOptions.promptCache(...)");
        }
    }

    @Override
    public List<MessageParam> format(List<Msg> msgs) {
        return withCacheTtl(this.cacheTtl, () -> super.format(msgs));
    }

    @Override
    protected List<MessageParam> doFormat(List<Msg> msgs, GenerateOptions options) {
        validateCacheOptions(options);
        return withCacheTtl(resolveCacheTtl(options), () -> doFormat(msgs));
    }

    private List<MessageParam> withCacheTtl(String ttl, Supplier<List<MessageParam>> format) {
        String previousTtl = requestCacheTtl.get();
        if (ttl != null) {
            requestCacheTtl.set(ttl);
        } else {
            requestCacheTtl.remove();
        }
        try {
            return format.get();
        } finally {
            if (previousTtl == null) {
                requestCacheTtl.remove();
            } else {
                requestCacheTtl.set(previousTtl);
            }
        }
    }

    private String resolveCacheTtl(GenerateOptions options) {
        if (options != null
                && options.getPromptCache() != null
                && options.getPromptCache().getTtl() != null) {
            return options.getPromptCache().getTtl().getValue();
        }
        return this.cacheTtl;
    }

    String formattingCacheTtl() {
        String ttl = requestCacheTtl.get();
        return ttl != null ? ttl : this.cacheTtl;
    }

    static Boolean cacheControlDirective(Msg msg) {
        if (msg == null || msg.getMetadata() == null) {
            return null;
        }
        Object directive = msg.getMetadata().get(MessageMetadataKeys.CACHE_CONTROL);
        return directive instanceof Boolean value ? value : null;
    }

    static Set<Integer> resolveBreakpointBlocks(Msg msg) {
        if (msg == null || msg.getMetadata() == null) {
            return Set.of();
        }
        Object raw = msg.getMetadata().get(MessageMetadataKeys.CACHE_BREAKPOINT_BLOCKS);
        int size = msg.getContent() == null ? 0 : msg.getContent().size();
        if (raw instanceof Number num) {
            int index = num.intValue();
            return index >= 0 && index < size && num.doubleValue() == index
                    ? Set.of(index)
                    : Set.of();
        }
        if (raw instanceof Collection<?> values && !values.isEmpty()) {
            Set<Integer> indices = new LinkedHashSet<>();
            for (Object value : values) {
                if (value instanceof Number num) {
                    int index = num.intValue();
                    if (index >= 0 && index < size && num.doubleValue() == index) {
                        indices.add(index);
                    }
                }
            }
            return indices.isEmpty() ? Set.of() : indices;
        }
        return Set.of();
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
        return applyCacheControl(formattedMessages, (GenerateOptions) null);
    }

    /**
     * Apply the automatic cache control strategy using per-request TTL resolution when present.
     *
     * @param formattedMessages the formatted Anthropic messages
     * @param options effective generation options
     * @return the messages with cache control applied
     */
    public List<MessageParam> applyCacheControl(
            List<MessageParam> formattedMessages, GenerateOptions options) {
        if (formattedMessages == null || formattedMessages.isEmpty()) {
            return formattedMessages;
        }

        int lastIdx = formattedMessages.size() - 1;
        MessageParam last = formattedMessages.get(lastIdx);
        CacheControlEphemeral cacheControl = buildCacheControl(resolveCacheTtl(options));
        MessageParam marked = markLastCacheableBlock(last, cacheControl);
        if (marked == last) {
            return formattedMessages;
        }

        List<MessageParam> result = new ArrayList<>(formattedMessages);
        result.set(lastIdx, marked);
        return result;
    }

    /**
     * Return a copy of the message whose last cacheable content block carries ephemeral
     * cache_control. String content is converted to a single text block so cache_control can be
     * attached. Returns the original instance when nothing can be marked.
     */
    private static MessageParam markLastCacheableBlock(
            MessageParam message, CacheControlEphemeral cacheControl) {
        if (!message.isUser() && !message.isAssistant() && !message.isSystem()) {
            return message;
        }
        MessageContentParam content = message.content();

        if (content.isString()) {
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
                ContentBlockParam marked = withCacheControl(blocks.get(i), cacheControl);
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
    static ContentBlockParam withCacheControl(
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
