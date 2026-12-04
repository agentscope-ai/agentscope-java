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
package io.agentscope.extensions.model.gemini.interactions;

import com.google.genai.gaos.models.interactions.Content;
import com.google.genai.gaos.models.interactions.Step;
import com.google.genai.gaos.models.interactions.TextContent;
import com.google.genai.gaos.models.interactions.UserInputStep;
import io.agentscope.core.formatter.DocumentReferenceRenderer;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import java.util.ArrayList;
import java.util.List;

/**
 * Multi-agent conversation formatter for Gemini Interactions API. Merges consecutive dialogue
 * turns from named agents into {@code <history>...</history>} {@link UserInputStep}s while
 * preserving native {@code ThoughtStep}, {@code FunctionCallStep}, and {@code FunctionResultStep}
 * sequences intact.
 */
public class InteractionsMultiAgentFormatter {

    private static final String DEFAULT_CONVERSATION_HISTORY_PROMPT =
            "# Conversation History\n"
                    + "The content between <history></history> contains your conversation"
                    + " history\n";

    private final String conversationHistoryPrompt;

    /** Creates an {@link InteractionsMultiAgentFormatter} with the default history header. */
    public InteractionsMultiAgentFormatter() {
        this(DEFAULT_CONVERSATION_HISTORY_PROMPT);
    }

    /**
     * Creates an {@link InteractionsMultiAgentFormatter} with a custom history header prompt.
     *
     * @param conversationHistoryPrompt prompt prepended before {@code <history>}
     */
    public InteractionsMultiAgentFormatter(String conversationHistoryPrompt) {
        this.conversationHistoryPrompt =
                conversationHistoryPrompt != null
                        ? conversationHistoryPrompt
                        : DEFAULT_CONVERSATION_HISTORY_PROMPT;
    }

    /**
     * Formats AgentScope messages into an optional {@code systemInstruction} and ordered {@link
     * Step} list.
     *
     * @param messages conversation messages
     * @return formatted system instruction and Interactions steps
     */
    public FormattedSteps format(List<Msg> messages) {
        if (messages == null || messages.isEmpty()) {
            return new FormattedSteps(null, List.of());
        }

        StringBuilder systemBuilder = new StringBuilder();
        List<Step> steps = new ArrayList<>();
        int index = 0;

        while (index < messages.size() && messages.get(index).getRole() == MsgRole.SYSTEM) {
            Msg sysMsg = messages.get(index);
            InteractionsRequestMapper.appendSystemText(systemBuilder, sysMsg);
            List<Content> spilloverMedia =
                    InteractionsRequestMapper.extractLeadingSystemMedia(sysMsg);
            if (!spilloverMedia.isEmpty()) {
                steps.add(UserInputStep.builder().content(spilloverMedia).build());
            }
            index++;
        }

        List<Msg> dialogueBuffer = new ArrayList<>();
        for (; index < messages.size(); index++) {
            Msg msg = messages.get(index);
            if (isToolOrThoughtMessage(msg)) {
                flushDialogueBuffer(steps, dialogueBuffer);
                steps.addAll(InteractionsRequestMapper.mapNonLeadingMessageSteps(msg, null));
            } else {
                dialogueBuffer.add(msg);
            }
        }
        flushDialogueBuffer(steps, dialogueBuffer);

        String systemInstruction = systemBuilder.length() > 0 ? systemBuilder.toString() : null;
        return new FormattedSteps(systemInstruction, steps);
    }

    private void flushDialogueBuffer(List<Step> steps, List<Msg> dialogueBuffer) {
        if (dialogueBuffer.isEmpty()) {
            return;
        }
        StringBuilder historyText = new StringBuilder(conversationHistoryPrompt);
        historyText.append("<history>\n");
        List<Content> mediaContents = new ArrayList<>();

        for (Msg msg : dialogueBuffer) {
            String speaker = resolveSpeaker(msg);
            boolean allowNativeDoc = msg.getRole() == MsgRole.USER;
            StringBuilder msgText = new StringBuilder();
            List<ContentBlock> blocks = msg.getContent() != null ? msg.getContent() : List.of();
            for (ContentBlock block : blocks) {
                String txt = InteractionsRequestMapper.extractTextOrHint(block);
                if (txt != null) {
                    if (msgText.length() > 0) {
                        msgText.append('\n');
                    }
                    msgText.append(txt);
                } else if (block instanceof DocumentBlock doc && !allowNativeDoc) {
                    String rendered = DocumentReferenceRenderer.render(doc);
                    if (rendered != null) {
                        if (msgText.length() > 0) {
                            msgText.append('\n');
                        }
                        msgText.append(rendered);
                    }
                } else {
                    mediaContents.add(InteractionsMediaConverter.toContent(block));
                }
            }
            historyText.append(speaker).append(": ").append(msgText).append('\n');
        }
        historyText.append("</history>");

        List<Content> stepContents = new ArrayList<>(1 + mediaContents.size());
        stepContents.add(new TextContent(historyText.toString()));
        stepContents.addAll(mediaContents);
        steps.add(UserInputStep.builder().content(stepContents).build());
        dialogueBuffer.clear();
    }

    private static boolean isToolOrThoughtMessage(Msg msg) {
        if (msg == null) {
            return false;
        }
        if (msg.getRole() == MsgRole.TOOL) {
            return true;
        }
        List<ContentBlock> blocks = msg.getContent();
        if (blocks == null) {
            return false;
        }
        for (ContentBlock block : blocks) {
            if (block instanceof ThinkingBlock
                    || block instanceof ToolUseBlock
                    || block instanceof ToolResultBlock) {
                return true;
            }
        }
        return false;
    }

    private static String resolveSpeaker(Msg msg) {
        if (msg.getName() != null && !msg.getName().isBlank()) {
            return msg.getName();
        }
        return msg.getRole() != null ? msg.getRole().name() : "UNKNOWN";
    }

    /** Formatted Interactions request components produced by {@link #format(List)}. */
    public record FormattedSteps(String systemInstruction, List<Step> steps) {
        public FormattedSteps {
            steps = steps != null ? List.copyOf(steps) : List.of();
        }
    }
}
