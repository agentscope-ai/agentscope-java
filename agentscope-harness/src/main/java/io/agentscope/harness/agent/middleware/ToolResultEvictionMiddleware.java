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
package io.agentscope.harness.agent.middleware;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.memory.compaction.ToolResultEvictionConfig;
import io.agentscope.harness.agent.memory.compaction.ToolResultPreview;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

/**
 * Middleware that evicts oversized tool results to the {@link AbstractFilesystem} before
 * downstream reasoning sees the bloated message list.
 *
 * <p>When the text content of a {@link ToolResultBlock} in canonical agent state or the current
 * reasoning view exceeds {@link ToolResultEvictionConfig#getMaxResultChars()}, this middleware:
 * <ol>
 *   <li>Writes the full result to
 *       {@code {evictionPath}/{agentName}/{sanitized-toolCallId}-{contentHash}} in the
 *       filesystem.</li>
 *   <li>Compacts {@link AgentState#contextMutable()} first, so legacy pre-reasoning hooks cannot
 *       hide an original result from persistence cleanup.</li>
 *   <li>Rebuilds the current {@link ReasoningInput}, preserving hook deletions and rewrites while
 *       replacing results that remain visible to the immediate model call.</li>
 *   <li>Marks compacted results in metadata so they are not recursively evicted on later turns.</li>
 * </ol>
 *
 * <p>Tools that declare {@code @Tool(evictable = false)} are never evicted (e.g. {@code
 * read_file} — evicting would cause re-read loops), as are tool names listed in {@link
 * ToolResultEvictionConfig#getExcludedToolNames()}.
 */
public class ToolResultEvictionMiddleware implements HarnessRuntimeMiddleware {

    private static final Logger log = LoggerFactory.getLogger(ToolResultEvictionMiddleware.class);
    static final String EVICTED_METADATA_KEY = "agentscope.tool_result_evicted";

    private final AbstractFilesystem filesystem;
    private final ToolResultEvictionConfig config;

    public ToolResultEvictionMiddleware(
            AbstractFilesystem filesystem, ToolResultEvictionConfig config) {
        this.filesystem = filesystem;
        this.config = config;
    }

    /** Narrow declaration: subclasses overriding more hooks must extend this set. */
    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(ExtensionPoint.ON_REASONING);
    }

    @Override
    public Flux<AgentEvent> onReasoning(
            Agent agent,
            RuntimeContext ctx,
            ReasoningInput input,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        return next.apply(prepare(agent, ctx, input));
    }

    /** Reusable final-boundary offload pass. Successful writes precede replacement. */
    public ReasoningInput prepare(Agent agent, RuntimeContext ctx, ReasoningInput input) {
        RuntimeContext rc = ctx != null ? ctx : RuntimeContext.empty();
        AgentState state = RuntimeContext.resolveAgentState(rc, agent);
        List<Msg> original = state == null ? List.of() : List.copyOf(state.contextMutable());
        Candidate candidate = prepareCandidate(agent, rc, input, original);
        if (state != null
                && state.contextMutable().equals(original)
                && !original.equals(candidate.history())) {
            state.contextMutable().clear();
            state.contextMutable().addAll(candidate.history());
        }
        return candidate.input();
    }

    public record Candidate(ReasoningInput input, List<Msg> history) {
        public Candidate {
            history = List.copyOf(history);
        }
    }

    /** Offload files before producing candidates; do not replace active history here. */
    public Candidate prepareCandidate(
            Agent agent, RuntimeContext ctx, ReasoningInput input, List<Msg> history) {
        final RuntimeContext rc = ctx != null ? ctx : RuntimeContext.empty();
        Map<ToolResultFingerprint, String> replacements = new HashMap<>();
        Set<String> neverEvict = neverEvict(agent);

        // PreReasoning hooks run before middleware and may remove or rewrite messages. Evict the
        // canonical state first so hook behavior cannot prevent the original result from being
        // compacted before persistence.
        EvictionResult canonical =
                evictMessages(history, agent.getName(), rc, replacements, neverEvict);

        // Preserve the hook-produced model view, compacting only results that remain (or were
        // newly added) in that view. Reuse canonical replacements to avoid duplicate writes.
        EvictionResult result =
                evictMessages(input.messages(), agent.getName(), rc, replacements, neverEvict);
        if (!result.changed()) {
            return new Candidate(input, canonical.messages());
        }

        return new Candidate(
                new ReasoningInput(result.messages(), input.tools(), input.options()),
                canonical.messages());
    }

    /**
     * Names that must never be evicted: the user-configured exclusions plus every registered
     * tool declaring {@link AgentTool#isEvictable()} false. Exclusion follows the tool's own
     * declaration instead of its name, so a custom tool sharing a built-in name is not silently
     * exempt.
     */
    private Set<String> neverEvict(Agent agent) {
        Set<String> names = new HashSet<>(config.getExcludedToolNames());
        Toolkit toolkit = agent.getToolkit();
        if (toolkit != null) {
            for (String name : toolkit.getToolNames()) {
                AgentTool tool = toolkit.getTool(name);
                if (tool != null && !tool.isEvictable()) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    /** Uses the same policy for completion hints, without modifying active agent history. */
    String prepareBackgroundResult(
            Agent agent, RuntimeContext ctx, ToolUseBlock call, String fullText) {
        if (fullText.length() <= config.getMaxResultChars()) return fullText;
        ToolResultBlock result =
                ToolResultBlock.text(fullText).withIdAndName(call.getId(), call.getName());
        String scope =
                "background/"
                        + contentHash(Objects.requireNonNullElse(ctx.getUserId(), ""))
                        + "/"
                        + contentHash(ctx.getSessionId())
                        + "/";
        String placeholder = maybeEvict(result, agent.getName(), ctx, neverEvict(agent), scope);
        return placeholder == null ? fullText : extractText(withPlaceholder(result, placeholder));
    }

    private EvictionResult evictMessages(
            List<Msg> messages,
            String agentName,
            RuntimeContext rc,
            Map<ToolResultFingerprint, String> replacements,
            Set<String> neverEvict) {
        if (messages == null || messages.isEmpty()) {
            return new EvictionResult(messages, false);
        }

        List<Msg> rebuiltMessages = new ArrayList<>(messages.size());
        boolean changed = false;
        for (Msg msg : messages) {
            Msg rebuilt = evictMessage(msg, agentName, rc, replacements, neverEvict);
            rebuiltMessages.add(rebuilt);
            if (rebuilt != msg) {
                changed = true;
            }
        }

        return new EvictionResult(changed ? rebuiltMessages : messages, changed);
    }

    private Msg evictMessage(
            Msg msg,
            String agentName,
            RuntimeContext rc,
            Map<ToolResultFingerprint, String> replacements,
            Set<String> neverEvict) {
        if (msg == null) {
            return null;
        }
        List<ContentBlock> contentBlocks = msg.getContent();
        if (contentBlocks == null || contentBlocks.isEmpty()) {
            return msg;
        }
        boolean changed = false;
        List<ContentBlock> rebuilt = new ArrayList<>(contentBlocks.size());
        for (ContentBlock block : contentBlocks) {
            if (block instanceof ToolResultBlock tr) {
                if (isEvicted(tr)) {
                    rebuilt.add(block);
                    continue;
                }
                ToolResultFingerprint original = fingerprint(tr);
                String placeholder = replacements.get(original);
                if (placeholder == null) {
                    placeholder = maybeEvict(tr, agentName, rc, neverEvict, "");
                    if (placeholder != null) {
                        replacements.put(original, placeholder);
                    }
                }
                if (placeholder != null) {
                    changed = true;
                    rebuilt.add(withPlaceholder(tr, placeholder));
                    continue;
                }
            }
            rebuilt.add(block);
        }
        if (!changed) {
            return msg;
        }
        return rebuildMessage(msg, rebuilt);
    }

    private Msg rebuildMessage(Msg msg, List<ContentBlock> content) {
        return Msg.builderForRole(msg.getRole())
                .id(msg.getId())
                .name(msg.getName())
                .content(content)
                .metadata(msg.getMetadata())
                .timestamp(msg.getTimestamp())
                .usage(msg.getUsage())
                .build();
    }

    private String maybeEvict(
            ToolResultBlock toolResult,
            String agentName,
            RuntimeContext rc,
            Set<String> neverEvict,
            String scope) {
        String toolName = toolResult.getName();
        if (toolName != null && neverEvict.contains(toolName)) {
            return null;
        }
        String fullText = extractText(toolResult);
        if (fullText.length() <= config.getMaxResultChars()) {
            return null;
        }
        String toolCallId = toolResult.getId();
        try {
            String evictionPath = buildEvictionPath(agentName, toolCallId, fullText, scope);
            WriteResult writeResult = filesystem.write(rc, evictionPath, fullText);
            if (!writeResult.isSuccess()) {
                log.warn(
                        "[{}] Failed to evict tool result [tool={}, id={}]: {}",
                        agentName,
                        toolName,
                        toolCallId,
                        writeResult.error());
                return null;
            }
            String placeholder = buildPlaceholder(fullText, evictionPath);
            log.info(
                    "[{}] Evicted large tool result [tool={}, id={}, chars={} -> {}]",
                    agentName,
                    toolName,
                    toolCallId,
                    fullText.length(),
                    evictionPath);
            return placeholder;
        } catch (Exception e) {
            log.warn(
                    "[{}] Exception evicting tool result [tool={}, id={}]: {}",
                    agentName,
                    toolName,
                    toolCallId,
                    e.getMessage());
            return null;
        }
    }

    private boolean isEvicted(ToolResultBlock toolResult) {
        return Boolean.TRUE.equals(toolResult.getMetadata().get(EVICTED_METADATA_KEY));
    }

    private ToolResultBlock withPlaceholder(ToolResultBlock toolResult, String placeholder) {
        Map<String, Object> metadata = new LinkedHashMap<>(toolResult.getMetadata());
        metadata.put(EVICTED_METADATA_KEY, true);
        int charsPerEnd =
                Math.min(
                        config.getPreviewChars(),
                        ToolResultPreview.textLength(toolResult.getOutput()) / 2);
        return new ToolResultBlock(
                toolResult.getId(),
                toolResult.getName(),
                ToolResultPreview.create(
                        toolResult.getOutput(), charsPerEnd, placeholder, "\n\n...\n\n"),
                metadata,
                toolResult.getState(),
                toolResult.getExecutionDetails());
    }

    private String extractText(ToolResultBlock toolResult) {
        if (toolResult.getOutput() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ContentBlock block : toolResult.getOutput()) {
            if (block instanceof TextBlock tb && tb.getText() != null) {
                sb.append(tb.getText());
            }
        }
        return sb.toString();
    }

    private String buildEvictionPath(
            String agentName, String toolCallId, String fullText, String scope) {
        String base = config.getEvictionPath();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        String safeAgent = agentName.replaceAll("[^a-zA-Z0-9_-]", "_");
        String safeId = toolCallId.replaceAll("[^a-zA-Z0-9_-]", "_");
        return base + "/" + safeAgent + "/" + scope + safeId + "-" + contentHash(fullText);
    }

    private String contentHash(String content) {
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private String buildPlaceholder(String fullText, String evictionPath) {
        int len = fullText.length();
        int pLen = Math.min(config.getPreviewChars(), len / 2);

        StringBuilder sb = new StringBuilder();
        sb.append(
                String.format(
                        "Tool output was too large (%,d chars) and has been saved to `%s`.%n"
                                + "To read the full output, use `read_file` with path `%s`.%n%n",
                        len, evictionPath, evictionPath));

        if (pLen > 0) {
            sb.append(String.format("Preview (first and last %,d chars):%n", pLen));
        }

        return sb.toString();
    }

    private ToolResultFingerprint fingerprint(ToolResultBlock block) {
        return new ToolResultFingerprint(block.getId(), block.getName(), extractText(block));
    }

    private record ToolResultFingerprint(String id, String name, String text) {

        private ToolResultFingerprint {
            text = Objects.requireNonNullElse(text, "");
        }
    }

    private record EvictionResult(List<Msg> messages, boolean changed) {}
}
