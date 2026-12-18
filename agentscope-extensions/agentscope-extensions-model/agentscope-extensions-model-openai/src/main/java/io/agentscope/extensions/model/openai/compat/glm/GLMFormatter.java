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
package io.agentscope.extensions.model.openai.compat.glm;

import io.agentscope.core.message.Msg;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.extensions.model.openai.dto.OpenAIMessage;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import io.agentscope.extensions.model.openai.formatter.OpenAIChatFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Formatter for Zhipu AI (Z.ai) GLM models (glm-5.2, glm-5.1, glm-5, glm-4.7, glm-4.6, etc.).
 *
 * <p>Adapted to the latest Zhipu open platform Chat Completions API
 * ({@code https://open.bigmodel.cn/api/paas/v4/chat/completions}):
 * <ul>
 *   <li>At least one user message is required (error 1214 otherwise)</li>
 *   <li>Does NOT support the {@code name} parameter in messages</li>
 *   <li>{@code tool_choice} only supports {@code "auto"}; forced choices are degraded, while
 *       {@code none} removes tools to preserve the no-tool-call contract</li>
 *   <li>Does NOT support the {@code strict} parameter in tool definitions</li>
 *   <li>Does NOT support {@code frequency_penalty} / {@code presence_penalty} /
 *       {@code thinking_budget}; they are stripped from the request</li>
 *   <li>Only supports {@code max_tokens}; {@code max_completion_tokens} is mapped to
 *       {@code max_tokens} when the latter is not set</li>
 *   <li>{@code temperature} range is [0.0, 1.0] (OpenAI allows up to 2.0) and {@code top_p}
 *       range is [0.01, 1.0]; out-of-range values are clamped</li>
 * </ul>
 *
 * <p>Thinking mode: GLM-4.5 and later models accept a {@code thinking} object (e.g.
 * {@code {"type": "enabled"}}). GLM-4.7 and GLM-5 series enable thinking by default. It can be
 * controlled through {@code GenerateOptions.additionalBodyParam("thinking", Map.of("type",
 * "disabled"))}, which is passed through to the request body as-is. Thinking support is version
 * gated: models before GLM-4.5 do not support {@code thinking} (the parameter is stripped),
 * GLM-5.3 and GLM-5.4 always think and reject explicit disabling, and other versions keep the
 * caller-provided value. GLM-5.2 and later support the standard {@code reasoning_effort} option
 * ({@code GenerateOptions.reasoningEffort}, default {@code max}); it is stripped on earlier or
 * unrecognized versions. Streaming tool-call arguments can be enabled via
 * {@code GenerateOptions.additionalBodyParam("tool_stream", true)}.
 *
 * <p>Usage:
 * <pre>{@code
 * OpenAIChatModel.builder()
 *     .formatter(new GLMFormatter())
 *     .modelName("glm-5.2")
 *     .baseUrl("https://open.bigmodel.cn/api/paas/v4")
 *     .apiKey(apiKey)
 *     .build();
 * }</pre>
 *
 * @see <a href="https://docs.bigmodel.cn/cn/api/introduction">Zhipu AI API reference</a>
 * @see <a href="https://docs.bigmodel.cn/cn/guide/capabilities/function-calling">Zhipu AI tool
 *     calling guide</a>
 * @see <a href="https://docs.bigmodel.cn/cn/guide/develop/openai/introduction">Zhipu AI OpenAI
 *     compatibility guide</a>
 */
public class GLMFormatter extends OpenAIChatFormatter {

    private static final Logger log = LoggerFactory.getLogger(GLMFormatter.class);

    private static final Pattern GLM_VERSION_PATTERN = Pattern.compile("^glm-(\\d+)(?:\\.(\\d+))?");

    /** Version-dependent thinking capability of a GLM model. */
    enum ThinkingSupport {
        UNSUPPORTED,
        OPTIONAL,
        REQUIRED
    }

    public GLMFormatter() {
        super();
    }

    @Override
    protected List<OpenAIMessage> doFormat(List<Msg> msgs) {
        return doFormat(msgs, null);
    }

    @Override
    protected List<OpenAIMessage> doFormat(List<Msg> msgs, GenerateOptions options) {
        List<OpenAIMessage> messages = super.doFormat(msgs, options);
        return ensureUserMessage(messages);
    }

    @Override
    protected OpenAIMessage convertMessage(Msg msg, boolean hasMedia) {
        OpenAIMessage message = super.convertMessage(msg, hasMedia);
        if (message != null) {
            message.setName(null);
        }
        return message;
    }

    @Override
    protected boolean supportsStrict() {
        return false;
    }

    @Override
    public void applyOptions(
            OpenAIRequest request, GenerateOptions options, GenerateOptions defaultOptions) {
        super.applyOptions(request, options, defaultOptions);
        stripUnsupportedSamplingParams(request);
        applyGLMThinkingPolicy(
                request,
                getOptionOrDefault(options, defaultOptions, GenerateOptions::getIncludeThoughts));
    }

    @Override
    protected void applyMaxTokens(
            OpenAIRequest request, GenerateOptions options, GenerateOptions defaultOptions) {
        applyGLMMaxTokens(
                request,
                getOptionOrDefault(options, defaultOptions, GenerateOptions::getMaxTokens),
                getOptionOrDefault(
                        options, defaultOptions, GenerateOptions::getMaxCompletionTokens));
    }

    @Override
    public void applyToolChoice(OpenAIRequest request, ToolChoice toolChoice) {
        applyGLMToolChoice(request, toolChoice);
    }

    /**
     * Ensure at least one user message exists in the conversation.
     *
     * <p>GLM API requires at least one user message. If no user message exists, a placeholder is
     * added at the end (error 1214 otherwise).
     *
     * <p>This method is static to allow sharing with {@link GLMMultiAgentFormatter}.
     *
     * @param messages the messages to check
     * @return messages with a user message ensured
     */
    protected static List<OpenAIMessage> ensureUserMessage(List<OpenAIMessage> messages) {
        boolean hasUserMessage = messages.stream().anyMatch(msg -> "user".equals(msg.getRole()));

        if (hasUserMessage) {
            return messages;
        }

        // GLM API returns error 1214 if there's no user message
        log.debug("GLM: adding placeholder user message to satisfy API requirement");
        List<OpenAIMessage> result = new ArrayList<>(messages);
        result.add(OpenAIMessage.builder().role("user").content("").build());
        return result;
    }

    /**
     * Apply GLM-specific tool choice handling.
     *
     * <p>Per the latest Zhipu API reference, {@code tool_choice} defaults to and only supports
     * {@code "auto"}. Unsupported forced choices are degraded to {@code "auto"}. For
     * {@link ToolChoice.None}, tools are removed instead.
     *
     * <p>This method is static to allow sharing with {@link GLMMultiAgentFormatter}.
     *
     * @param request the request to apply tool choice to
     * @param toolChoice the requested tool choice
     */
    protected static void applyGLMToolChoice(OpenAIRequest request, ToolChoice toolChoice) {
        if (request.getTools() == null || request.getTools().isEmpty()) {
            return;
        }

        if (toolChoice instanceof ToolChoice.None) {
            log.info("GLM does not support tool_choice='none', removing tools from the request");
            request.setTools(null);
            request.setToolChoice(null);
            return;
        }

        if (toolChoice != null && !(toolChoice instanceof ToolChoice.Auto)) {
            log.info(
                    "GLM only supports tool_choice='auto', degrading from '{}'",
                    toolChoice.getClass().getSimpleName());
        }

        request.setToolChoice("auto");
    }

    /**
     * Parses the GLM family version from a model name, including names such as
     * {@code glm-4-flash}.
     *
     * @param model the model name (may be null)
     * @return {@code {major, minor}}, or null when the version cannot be recognized
     */
    private static int[] glmVersion(String model) {
        if (model == null) {
            return null;
        }
        Matcher matcher = GLM_VERSION_PATTERN.matcher(model.toLowerCase(Locale.ROOT));
        if (!matcher.find()) {
            return null;
        }
        int major = Integer.parseInt(matcher.group(1));
        int minor = matcher.group(2) != null ? Integer.parseInt(matcher.group(2)) : 0;
        return new int[] {major, minor};
    }

    /**
     * Resolves the thinking capability of a GLM model. Unknown custom deployment aliases remain
     * configurable.
     *
     * @param model the model name (may be null)
     * @return the version-dependent thinking support
     */
    static ThinkingSupport thinkingSupport(String model) {
        int[] version = glmVersion(model);
        if (version == null) {
            return ThinkingSupport.OPTIONAL;
        }
        if (version[0] == 5 && (version[1] == 3 || version[1] == 4)) {
            return ThinkingSupport.REQUIRED;
        }
        if (version[0] < 4 || (version[0] == 4 && version[1] < 5)) {
            return ThinkingSupport.UNSUPPORTED;
        }
        return ThinkingSupport.OPTIONAL;
    }

    /**
     * Whether the configured model accepts the top-level {@code reasoning_effort} parameter.
     *
     * @param model the model name (may be null)
     * @return true for GLM-5.2 and later
     */
    static boolean acceptsReasoningEffort(String model) {
        int[] version = glmVersion(model);
        return version != null && (version[0] > 5 || (version[0] == 5 && version[1] >= 2));
    }

    /**
     * Applies GLM version-specific thinking and {@code reasoning_effort} gating.
     *
     * <p>Models before GLM-4.5 strip the {@code thinking} body parameter; GLM-5.3 and GLM-5.4
     * always think and reject explicit disabling via {@code thinking.type=disabled} or
     * {@code includeThoughts=false}. When {@code includeThoughts} is set, it is translated into
     * {@code thinking.type=enabled/disabled} while preserving any other fields already present in
     * the caller-provided {@code thinking} object. {@code reasoning_effort} is stripped on
     * versions earlier than GLM-5.2 (and on unrecognized custom aliases).
     *
     * <p>This method is static to allow sharing with {@link GLMMultiAgentFormatter}.
     *
     * @param request the request to sanitize
     * @param includeThoughts the effective tri-state thinking toggle, or null when unset
     */
    protected static void applyGLMThinkingPolicy(OpenAIRequest request, Boolean includeThoughts) {
        String model = request.getModel();
        ThinkingSupport support = thinkingSupport(model);

        if (support == ThinkingSupport.UNSUPPORTED) {
            Map<String, Object> extraParams = request.getExtraParams();
            if (extraParams != null && extraParams.remove("thinking") != null) {
                log.debug(
                        "GLM model {} does not support thinking, removing the thinking body"
                                + " parameter",
                        model);
            }
        } else {
            if (support == ThinkingSupport.REQUIRED
                    && isThinkingDisabled(request, includeThoughts)) {
                throw new IllegalArgumentException(
                        "Model '"
                                + model
                                + "' always thinks and does not support disabling it. Do not"
                                + " set includeThoughts=false or thinking.type=disabled; use"
                                + " reasoning_effort to control the thinking depth instead.");
            }
            if (includeThoughts != null) {
                applyIncludeThoughts(request, includeThoughts);
            }
        }

        if (request.getReasoningEffort() != null && !acceptsReasoningEffort(model)) {
            log.debug(
                    "GLM model {} does not support reasoning_effort (GLM-5.2 and later),"
                            + " removing it",
                    model);
            request.setReasoningEffort(null);
        }
    }

    private static void applyIncludeThoughts(OpenAIRequest request, boolean includeThoughts) {
        Map<String, Object> thinking = new LinkedHashMap<>();
        thinking.put("type", includeThoughts ? "enabled" : "disabled");
        Map<String, Object> extraParams = request.getExtraParams();
        if (extraParams != null) {
            Object existing = extraParams.get("thinking");
            if (existing instanceof Map<?, ?> existingMap) {
                // Explicit thinking fields override the synthesized type, matching the escape
                // hatch behavior of additionalBodyParams.
                for (Map.Entry<?, ?> entry : existingMap.entrySet()) {
                    if (entry.getKey() != null) {
                        thinking.put(entry.getKey().toString(), entry.getValue());
                    }
                }
            }
        }
        request.addExtraParam("thinking", thinking);
    }

    private static boolean isThinkingDisabled(OpenAIRequest request, Boolean includeThoughts) {
        if (Boolean.FALSE.equals(includeThoughts)) {
            return true;
        }
        Map<String, Object> extraParams = request.getExtraParams();
        if (extraParams == null) {
            return false;
        }
        Object thinking = extraParams.get("thinking");
        return thinking instanceof Map<?, ?> thinkingMap
                && "disabled".equals(thinkingMap.get("type"));
    }

    /**
     * Applies GLM token-limit mapping: GLM only supports {@code max_tokens}, and
     * {@code maxTokens} takes precedence over {@code maxCompletionTokens}.
     *
     * <p>This method is static to allow sharing with {@link GLMMultiAgentFormatter}.
     *
     * @param request the request to update
     * @param maxTokens the resolved {@code maxTokens} option, or null
     * @param maxCompletionTokens the resolved {@code maxCompletionTokens} option, or null
     */
    protected static void applyGLMMaxTokens(
            OpenAIRequest request, Integer maxTokens, Integer maxCompletionTokens) {
        if (maxTokens != null) {
            request.setMaxTokens(maxTokens);
        } else if (maxCompletionTokens != null) {
            request.setMaxTokens(maxCompletionTokens);
        }
    }

    /**
     * Sanitize the request according to the GLM Chat Completions API reference.
     *
     * <p>Applied adaptations:
     * <ul>
     *   <li>{@code frequency_penalty} / {@code presence_penalty} / {@code thinking_budget} are
     *       not supported and removed</li>
     *   <li>{@code max_completion_tokens} is not supported; it is mapped to {@code max_tokens}
     *       when {@code max_tokens} is not set</li>
     *   <li>{@code temperature} is clamped to [0.0, 1.0] and {@code top_p} to [0.01, 1.0]</li>
     * </ul>
     *
     * <p>This method is static to allow sharing with {@link GLMMultiAgentFormatter}.
     *
     * @param request the request to sanitize
     */
    protected static void stripUnsupportedSamplingParams(OpenAIRequest request) {
        if (request.getFrequencyPenalty() != null) {
            log.debug("GLM does not support frequency_penalty, removing it from the request");
            request.setFrequencyPenalty(null);
        }
        if (request.getPresencePenalty() != null) {
            log.debug("GLM does not support presence_penalty, removing it from the request");
            request.setPresencePenalty(null);
        }
        if (request.getThinkingBudget() != null) {
            log.debug(
                    "GLM does not support thinking_budget, removing it from the request; use the"
                        + " 'thinking' body param or reasoning_effort (GLM-5.2 and later) instead");
            request.setThinkingBudget(null);
        }
        if (request.getStreamOptions() != null) {
            log.debug("GLM does not support stream_options, removing it from the request");
            request.setStreamOptions(null);
        }

        // GLM only supports max_tokens; map OpenAI-style max_completion_tokens onto it
        if (request.getMaxCompletionTokens() != null) {
            if (request.getMaxTokens() == null) {
                log.debug("GLM only supports max_tokens, mapping max_completion_tokens to it");
                request.setMaxTokens(request.getMaxCompletionTokens());
            }
            request.setMaxCompletionTokens(null);
        }

        normalizeSamplingRanges(request);
    }

    /**
     * Clamp sampling parameters to the ranges accepted by the GLM API and translate
     * {@code temperature = 0} to {@code do_sample = false}.
     *
     * @param request the request to normalize
     */
    private static void normalizeSamplingRanges(OpenAIRequest request) {
        Double temperature = request.getTemperature();
        if (temperature != null) {
            if (temperature < 0.0) {
                log.warn("GLM temperature range is [0.0, 1.0], clamping {} to 0.0", temperature);
                request.setTemperature(0.0);
            } else if (temperature > 1.0) {
                log.warn("GLM temperature range is [0.0, 1.0], clamping {} to 1.0", temperature);
                request.setTemperature(1.0);
            }
        }

        Double topP = request.getTopP();
        if (topP != null) {
            if (topP < 0.01) {
                log.warn("GLM top_p range is [0.01, 1.0], clamping {} to 0.01", topP);
                request.setTopP(0.01);
            } else if (topP > 1.0) {
                log.warn("GLM top_p range is [0.01, 1.0], clamping {} to 1.0", topP);
                request.setTopP(1.0);
            }
        }
    }
}
