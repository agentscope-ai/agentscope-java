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
package io.agentscope.harness.agent.memory.compaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.journal.JournalException;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelException;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.harness.agent.memory.MemoryFlushManager;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** Tests message routing between summarization, memory flushing, and the preserved tail. */
class ConversationCompactorTest {

    /**
     * Padding that keeps prefix fixtures well above the fixed summary-wrapper cost, so a real
     * summary candidate genuinely shrinks the conversation and passes the size gate.
     */
    private static final String PAD = " earlier conversation detail".repeat(40);

    @Test
    void optedOutSyntheticMessageIsNotSentToSummaryOrMemoryFlush() {
        Fixture fixture = new Fixture();
        Msg excluded = excludedMessage();
        Msg reminder =
                message("ordinary synthetic reminder")
                        .withMetadata(Map.of(Msg.METADATA_SYNTHETIC, true));
        Msg human =
                padded("user said <temporary-state> literally")
                        .withMetadata(
                                Map.of(
                                        ConversationCompactor.EXCLUDE_FROM_MODEL_INPUT_METADATA_KEY,
                                        true));

        fixture.compact(List.of(excluded, reminder, human, message("TAIL_1"), message("TAIL_2")));

        String prompt = fixture.model.prompt(0);
        assertFalse(prompt.contains("private temporary material"));
        assertTrue(prompt.contains("FrameworkMessage: ordinary synthetic reminder"));
        assertTrue(prompt.contains("Human: user said <temporary-state> literally"));
        assertEquals(List.of(List.of(reminder, human)), fixture.flushInputs);
    }

    @Test
    void prefixContainingOnlyExcludedMessagesDoesNotInvokeAuxiliaryModels() {
        Fixture fixture = new Fixture();

        List<Msg> compacted =
                fixture.compact(List.of(excludedMessage(), message("TAIL_1"), message("TAIL_2")));

        assertTrue(fixture.model.inputs.isEmpty());
        assertTrue(fixture.flushInputs.isEmpty());
        assertEquals(List.of("TAIL_1", "TAIL_2"), texts(compacted.subList(1, compacted.size())));
    }

    private static Msg excludedMessage() {
        return message("private temporary material" + PAD)
                .withMetadata(
                        Map.of(
                                Msg.METADATA_SYNTHETIC,
                                true,
                                ConversationCompactor.EXCLUDE_FROM_MODEL_INPUT_METADATA_KEY,
                                true));
    }

    /** Verifies that a prior summary is summarized again but is neither flushed nor retained. */
    @Test
    void compactIfNeeded_routesPriorSummaryToSummaryInputButNotFlushOrTail() {
        Fixture fixture = new Fixture();

        List<Msg> compacted =
                fixture.compact(
                        List.of(
                                summary("S1" + PAD),
                                padded("M2"),
                                message("TAIL_1"),
                                message("TAIL_2")));

        assertTrue(fixture.model.prompt(0).contains("S1"));
        assertTrue(fixture.model.prompt(0).contains("M2"));
        assertEquals(1, fixture.flushInputs.get(0).size());
        assertTrue(text(fixture.flushInputs.get(0).get(0)).startsWith("M2"));
        assertEquals(3, compacted.size());
        assertTrue(compacted.get(0).getId().startsWith(ConversationCompactor.SUMMARY_MSG_NAME));
        assertEquals(ConversationCompactor.SUMMARY_MSG_NAME, compacted.get(0).getName());
        assertEquals(List.of("TAIL_1", "TAIL_2"), texts(compacted.subList(1, compacted.size())));
    }

    /** Verifies that multiple prior summaries in the prefix are replaced by one new summary. */
    @Test
    void compactIfNeeded_mergesMultiplePriorSummariesIntoOneReplacement() {
        Fixture fixture = new Fixture();

        List<Msg> compacted =
                fixture.compact(
                        List.of(
                                summary("S0" + PAD),
                                padded("M1"),
                                summary("S1" + PAD),
                                padded("M2"),
                                message("TAIL_1"),
                                message("TAIL_2")));

        String prompt = fixture.model.prompt(0);
        assertTrue(prompt.contains("S0"));
        assertTrue(prompt.contains("S1"));
        assertEquals(2, fixture.flushInputs.get(0).size());
        assertTrue(text(fixture.flushInputs.get(0).get(0)).startsWith("M1"));
        assertTrue(text(fixture.flushInputs.get(0).get(1)).startsWith("M2"));
        assertEquals(
                1,
                compacted.stream()
                        .filter(msg -> ConversationCompactor.SUMMARY_MSG_NAME.equals(msg.getName()))
                        .count());
    }

    /** Verifies that a summary-only prefix is not treated as empty conversation history. */
    @Test
    void compactIfNeeded_summaryOnlyPrefixDoesNotBecomeEmptyHistory() {
        Fixture fixture = new Fixture();

        List<Msg> compacted =
                fixture.compact(
                        List.of(
                                summary("ONLY_OLD_SUMMARY" + PAD),
                                message("TAIL_1"),
                                message("TAIL_2")));

        assertTrue(fixture.model.prompt(0).contains("ONLY_OLD_SUMMARY"));
        assertTrue(fixture.flushInputs.isEmpty());
        assertTrue(text(compacted.get(0)).contains("ROUND_1"));
        assertFalse(text(compacted.get(0)).contains("No previous conversation history."));
    }

    /** Verifies that chained compaction summarizes the prior summary with the new prefix. */
    @Test
    void compactIfNeeded_chainedCompactionUsesPreviousSummaryAndNewPrefix() {
        Fixture fixture = new Fixture();
        List<Msg> first =
                fixture.compact(
                        List.of(
                                summary("S1" + PAD),
                                padded("M2"),
                                message("TAIL_1"),
                                message("TAIL_2")));
        List<Msg> secondInput = new ArrayList<>(first);
        secondInput.add(padded("M3"));
        secondInput.add(message("TAIL_3"));
        secondInput.add(message("TAIL_4"));

        List<Msg> second = fixture.compact(secondInput);

        assertTrue(fixture.model.prompt(1).contains("ROUND_1"));
        assertTrue(fixture.model.prompt(1).contains("M3"));
        assertFalse(text(second.get(0)).contains("ROUND_1"));
        assertTrue(text(second.get(0)).contains("ROUND_2"));
        List<Msg> flushed = fixture.flushInputs.get(1);
        assertEquals(3, flushed.size());
        assertEquals("TAIL_1", text(flushed.get(0)));
        assertEquals("TAIL_2", text(flushed.get(1)));
        assertTrue(text(flushed.get(2)).startsWith("M3"));
    }

    /** Verifies that disabling memory flush does not remove the prior summary from summarization. */
    @Test
    void compactIfNeeded_skipsFlushWhenDisabledAndStillUsesPriorSummary() {
        Fixture fixture = new Fixture(false);

        fixture.compact(
                List.of(summary("S1" + PAD), padded("M2"), message("TAIL_1"), message("TAIL_2")));

        assertTrue(fixture.model.prompt(0).contains("S1"));
        assertTrue(fixture.model.prompt(0).contains("M2"));
        assertTrue(fixture.flushInputs.isEmpty());
    }

    /**
     * Verifies that carrying the latest user input forward into the tail keeps it in the
     * summarization transcript before its AI/Tool follow-ups, while excluding it from memory
     * flushing and replaced-message coverage.
     */
    @Test
    void compactIfNeeded_keepsCarriedLatestUserInSummaryInputWithoutFlushingOrCoveringIt() {
        Fixture fixture = new Fixture();
        Msg earlierUser = message("OLD_REQUEST" + PAD);
        Msg earlierReply = assistant("OLD_DONE" + PAD);
        Msg latestUser = message("NEW_REQUEST workspace=project-b target=service-2");
        Msg turnAssistant =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        TextBlock.builder()
                                                .text("Acknowledged switch to service-2.")
                                                .build(),
                                        ToolUseBlock.builder()
                                                .id("call-target")
                                                .name("fetch_config")
                                                .input(Map.of("target", "service-2"))
                                                .build()))
                        .build();
        Msg turnTool =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                ToolResultBlock.builder()
                                        .id("call-target")
                                        .name("fetch_config")
                                        .output(TextBlock.builder().text("config" + PAD).build())
                                        .build())
                        .build();
        Msg tailAssistant = assistant("TAIL_STEP_1");
        Msg tailAssistant2 = assistant("TAIL_STEP_2");

        List<Msg> compacted =
                fixture.compact(
                        List.of(
                                earlierUser,
                                earlierReply,
                                latestUser,
                                turnAssistant,
                                turnTool,
                                tailAssistant,
                                tailAssistant2));

        String prompt = fixture.model.prompt(0);
        int userPos = prompt.indexOf("Human: NEW_REQUEST workspace=project-b target=service-2");
        int aiPos = prompt.indexOf("AI: Acknowledged switch to service-2.");
        assertTrue(userPos >= 0, "summary input must retain the carried latest Human turn");
        assertTrue(aiPos > userPos, "carried Human turn must precede its AI follow-up");

        assertEquals(latestUser.getId(), compacted.get(1).getId());
        assertEquals(
                List.of(
                        "NEW_REQUEST workspace=project-b target=service-2",
                        "TAIL_STEP_1",
                        "TAIL_STEP_2"),
                texts(compacted.subList(1, compacted.size())));
        assertTrue(
                text(compacted.get(0)).contains("already included in the summary above"),
                "summary footer must clarify the carried user input was already summarized");

        List<String> flushedIds = fixture.flushInputs.get(0).stream().map(Msg::getId).toList();
        assertFalse(flushedIds.contains(latestUser.getId()));
        assertTrue(flushedIds.contains(turnAssistant.getId()));
        assertTrue(flushedIds.contains(turnTool.getId()));

        List<?> coveredIds =
                (List<?>) compacted.get(0).getMetadata().get("context.covered_messages");
        assertFalse(coveredIds.contains(latestUser.getId()));
        assertTrue(coveredIds.contains(earlierUser.getId()));
        assertTrue(coveredIds.contains(turnAssistant.getId()));
        assertTrue(coveredIds.contains(turnTool.getId()));
        assertEquals(
                latestUser.getId(),
                compacted
                        .get(0)
                        .getMetadata()
                        .get(ConversationCompactor.CARRIED_LATEST_USER_ID_METADATA_KEY));
    }

    /**
     * Verifies that when the latest user message sits immediately before the cutoff (with no
     * subsequent prefix turns), moving it to the tail shifts the split boundary cleanly without
     * duplicating it in the summary input.
     */
    @Test
    void compactIfNeeded_shiftsSplitCleanlyWhenLatestUserIsAdjacentToCutoff() {
        Fixture fixture = new Fixture();
        Msg earlierUser = message("OLD_REQUEST" + PAD);
        Msg earlierReply = assistant("OLD_DONE" + PAD);
        Msg latestUser = message("BRAND_NEW_REQUEST");
        Msg tail1 = assistant("STEP_1");
        Msg tail2 = assistant("STEP_2");

        List<Msg> compacted =
                fixture.compact(List.of(earlierUser, earlierReply, latestUser, tail1, tail2));

        String prompt = fixture.model.prompt(0);
        assertTrue(prompt.contains("Human: OLD_REQUEST"));
        assertFalse(prompt.contains("BRAND_NEW_REQUEST"));
        assertEquals(latestUser.getId(), compacted.get(1).getId());
        assertTrue(
                text(compacted.get(0)).contains("The summary was written without seeing them"),
                "adjacent boundary shift should keep the standard unseen-tail footer");
        assertFalse(
                compacted
                        .get(0)
                        .getMetadata()
                        .containsKey(ConversationCompactor.CARRIED_LATEST_USER_ID_METADATA_KEY));
    }

    /**
     * Verifies that when the only message before the cutoff is the latest user message,
     * summarization is skipped rather than summarizing a message that survives verbatim in tail.
     */
    @Test
    void compactIfNeeded_skipsSummarizationWhenPrefixContainsOnlyLatestUser() {
        Fixture fixture = new Fixture();

        Optional<List<Msg>> result =
                fixture.compactor
                        .compactIfNeeded(
                                fixture.runtimeContext,
                                List.of(
                                        message("ONLY_USER" + PAD),
                                        assistant("STEP_1"),
                                        assistant("STEP_2")),
                                fixture.config,
                                "agent-id",
                                "session-id")
                        .block();

        assertTrue(result.isEmpty());
        assertTrue(fixture.model.inputs.isEmpty());
        assertTrue(fixture.flushInputs.isEmpty());
    }

    /**
     * Verifies that chained compaction across a long single turn keeps the carried latest user
     * message in both the second summary transcript and the tail without duplicating memory flush.
     */
    @Test
    void compactIfNeeded_chainedSingleTurnCompactionPreservesCarriedLatestUser() {
        Fixture fixture = new Fixture();
        Msg latestUser = message("LONG_TASK_REQUEST");
        List<Msg> first =
                fixture.compact(
                        List.of(
                                padded("OLDER"),
                                latestUser,
                                assistant("STEP_1" + PAD),
                                assistant("STEP_2"),
                                assistant("STEP_3")));

        List<Msg> secondInput = new ArrayList<>(first);
        secondInput.add(assistant("STEP_4" + PAD));
        secondInput.add(assistant("STEP_5"));
        secondInput.add(assistant("STEP_6"));

        List<Msg> second = fixture.compact(secondInput);

        String secondPrompt = fixture.model.prompt(1);
        int userPos = secondPrompt.indexOf("Human: LONG_TASK_REQUEST");
        int stepPos = secondPrompt.indexOf("AI: STEP_2");
        assertTrue(secondPrompt.contains("PriorSummary:"));
        assertTrue(userPos >= 0, "second compaction must still include the carried Human turn");
        assertTrue(stepPos > userPos, "carried Human turn must precede retained steps in prompt");
        assertEquals(latestUser.getId(), second.get(1).getId());
        assertEquals(
                latestUser.getId(),
                first.get(0)
                        .getMetadata()
                        .get(ConversationCompactor.CARRIED_LATEST_USER_ID_METADATA_KEY));
        assertEquals(
                latestUser.getId(),
                second.get(0)
                        .getMetadata()
                        .get(ConversationCompactor.CARRIED_LATEST_USER_ID_METADATA_KEY));
        assertFalse(
                fixture.flushInputs.get(1).stream()
                        .map(Msg::getId)
                        .toList()
                        .contains(latestUser.getId()));
    }

    /**
     * Verifies that after a carried compaction, re-triggering compaction when no new non-summary
     * messages fall before the cutoff (both {@code latestUser == cutoff - 1} via tool-pair
     * adjustment and {@code latestUser == cutoff}) skips summarization instead of re-summarizing
     * only the prior summary with a degraded footer.
     */
    @Test
    void compactIfNeeded_skipsNoOpReCompactionWhenPriorSummaryAlreadyCarriedLatestUser() {
        Fixture fixture = new Fixture();
        Msg latestUser = message("LONG_TASK_REQUEST");
        Msg tailCall =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                ToolUseBlock.builder()
                                        .id("call-tail")
                                        .name("inspect")
                                        .input(Map.of())
                                        .build())
                        .build();
        Msg tailResult =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                ToolResultBlock.builder()
                                        .id("call-tail")
                                        .name("inspect")
                                        .output(TextBlock.builder().text("large result").build())
                                        .build())
                        .build();

        List<Msg> first =
                fixture.compact(
                        List.of(
                                padded("OLDER"),
                                latestUser,
                                assistant("STEP_1" + PAD),
                                tailCall,
                                tailResult));
        assertEquals(4, first.size());
        assertEquals(1, fixture.model.inputs.size());
        assertEquals(1, fixture.flushInputs.size());

        // keepMessages=1 => rawCutoff=3 (TOOL) -> findSafeCutoffPoint adjusts cutoff to 2
        // (latestUser == cutoff - 1), leaving only the prior summary in replacedPrefix.
        CompactionConfig adjacentConfig =
                CompactionConfig.builder()
                        .triggerMessages(3)
                        .triggerTokens(0)
                        .keepMessages(1)
                        .keepTokens(0)
                        .summaryPrompt("SUMMARY_INPUT:\n{messages}")
                        .flushBeforeCompact(true)
                        .truncateArgs(null)
                        .prune(null)
                        .build();
        Optional<List<Msg>> adjacentRetry =
                fixture.compactor
                        .compactIfNeeded(
                                fixture.runtimeContext, first, adjacentConfig, "agent-id", "s")
                        .block();
        assertTrue(adjacentRetry.isEmpty());
        assertEquals(1, fixture.model.inputs.size());
        assertEquals(1, fixture.flushInputs.size());

        // keepMessages=3 => cutoff=1 (latestUser == cutoff), also leaving only the prior summary.
        CompactionConfig atCutoffConfig =
                CompactionConfig.builder()
                        .triggerMessages(3)
                        .triggerTokens(0)
                        .keepMessages(3)
                        .keepTokens(0)
                        .summaryPrompt("SUMMARY_INPUT:\n{messages}")
                        .flushBeforeCompact(true)
                        .truncateArgs(null)
                        .prune(null)
                        .build();
        Optional<List<Msg>> atCutoffRetry =
                fixture.compactor
                        .compactIfNeeded(
                                fixture.runtimeContext, first, atCutoffConfig, "agent-id", "s")
                        .block();
        assertTrue(atCutoffRetry.isEmpty());
        assertEquals(1, fixture.model.inputs.size());
        assertEquals(1, fixture.flushInputs.size());
    }

    /**
     * Verifies that once a new genuine user turn arrives after a carried compaction, the previous
     * carried user message is retired into memory flush and covered_messages and the new summary
     * clears the carried marker when the new user shifts cleanly into the tail.
     */
    @Test
    void compactIfNeeded_clearsCarriedMarkerAndRetiresOldUserOnNewUserTurn() {
        Fixture fixture = new Fixture();
        Msg firstUser = message("FIRST_TASK");
        List<Msg> first =
                fixture.compact(
                        List.of(
                                padded("OLDER"),
                                firstUser,
                                assistant("STEP_1" + PAD),
                                assistant("STEP_2"),
                                assistant("STEP_3")));

        Msg secondUser = message("BRAND_NEW_TASK");
        List<Msg> secondInput = new ArrayList<>(first);
        secondInput.add(assistant("STEP_4" + PAD));
        secondInput.add(secondUser);
        secondInput.add(assistant("NEXT_1"));
        secondInput.add(assistant("NEXT_2"));

        List<Msg> second = fixture.compact(secondInput);

        String secondPrompt = fixture.model.prompt(1);
        assertTrue(secondPrompt.contains("Human: FIRST_TASK"));
        assertFalse(secondPrompt.contains("BRAND_NEW_TASK"));
        assertEquals(secondUser.getId(), second.get(1).getId());
        assertTrue(
                text(second.get(0)).contains("The summary was written without seeing them"),
                "new adjacent user turn should restore the standard unseen-tail footer");
        assertFalse(
                second.get(0)
                        .getMetadata()
                        .containsKey(ConversationCompactor.CARRIED_LATEST_USER_ID_METADATA_KEY));

        List<String> secondFlushedIds =
                fixture.flushInputs.get(1).stream().map(Msg::getId).toList();
        assertTrue(secondFlushedIds.contains(firstUser.getId()));
        assertFalse(secondFlushedIds.contains(secondUser.getId()));

        List<?> secondCoveredIds =
                (List<?>) second.get(0).getMetadata().get("context.covered_messages");
        assertTrue(secondCoveredIds.contains(firstUser.getId()));
        assertFalse(secondCoveredIds.contains(secondUser.getId()));
    }

    /**
     * Verifies that a pure single-turn session (with {@code latestUser == 0} and no earlier
     * conversation prefix) keeps the user message in both the summarization input and tail.
     */
    @Test
    void compactIfNeeded_singleTurnWithoutEarlierHistoryKeepsLatestUserInSummaryAndTail() {
        Fixture fixture = new Fixture();
        Msg onlyUser = message("SINGLE_TURN_GOAL");
        Msg step1 = assistant("STEP_1" + PAD);

        List<Msg> compacted =
                fixture.compact(List.of(onlyUser, step1, assistant("STEP_2"), assistant("STEP_3")));

        String prompt = fixture.model.prompt(0);
        int userPos = prompt.indexOf("Human: SINGLE_TURN_GOAL");
        int stepPos = prompt.indexOf("AI: STEP_1");
        assertTrue(userPos >= 0);
        assertTrue(stepPos > userPos);
        assertEquals(onlyUser.getId(), compacted.get(1).getId());
        assertEquals(
                onlyUser.getId(),
                compacted
                        .get(0)
                        .getMetadata()
                        .get(ConversationCompactor.CARRIED_LATEST_USER_ID_METADATA_KEY));
        assertEquals(
                List.of(step1.getId()),
                fixture.flushInputs.get(0).stream().map(Msg::getId).toList());
        assertEquals(
                List.of(step1.getId()),
                compacted.get(0).getMetadata().get("context.covered_messages"));
    }

    /**
     * Verifies that when {@code findSafeCutoffPoint} advances past trailing orphaned TOOL messages
     * to {@code messages.size()}, carrying the latest user message produces the carried-only footer
     * without claiming unseen post-cutoff messages follow.
     */
    @Test
    void compactIfNeeded_usesCarriedOnlyFooterWhenCutoffReachesEndOfMessages() {
        Fixture fixture = new Fixture();
        Msg latestUser = message("CURRENT_REQUEST");
        CompactionConfig singleTailConfig =
                CompactionConfig.builder()
                        .triggerMessages(3)
                        .triggerTokens(0)
                        .keepMessages(1)
                        .keepTokens(0)
                        .summaryPrompt("SUMMARY_INPUT:\n{messages}")
                        .flushBeforeCompact(true)
                        .truncateArgs(null)
                        .prune(null)
                        .build();

        List<Msg> compacted =
                fixture.compactor
                        .compactIfNeeded(
                                fixture.runtimeContext,
                                List.of(
                                        padded("OLDER"),
                                        latestUser,
                                        assistant("WORK" + PAD),
                                        toolResult("orphan_tool", "output")),
                                singleTailConfig,
                                "agent-id",
                                "session-id")
                        .block()
                        .orElseThrow();

        assertEquals(2, compacted.size());
        assertEquals(latestUser.getId(), compacted.get(1).getId());
        String summaryText = text(compacted.get(0));
        assertTrue(summaryText.contains("The user message that follows this summary"));
        assertTrue(summaryText.contains("already included in the summary above"));
        assertFalse(summaryText.contains("remaining messages that follow it"));
    }

    /**
     * Verifies that when the safe cutoff is zero (nothing may be summarized) the lightweight
     * prune/truncate result is still returned instead of being discarded.
     */
    @Test
    void compactIfNeeded_returnsLightweightResultWhenCutoffIsZero() {
        RecordingModel model = new RecordingModel();
        ConversationCompactor compactor =
                new ConversationCompactor(model, new MemoryFlushManager(null, null));
        List<Msg> input = List.of(message("hello"), toolResult("bash", "x".repeat(100_000)));
        CompactionConfig config =
                CompactionConfig.builder()
                        .triggerTokens(1)
                        .keepTokens(1_000_000)
                        .keepMessages(0)
                        .flushBeforeCompact(false)
                        .truncateArgs(null)
                        .prune(
                                CompactionConfig.PruneConfig.builder()
                                        .protectTokens(0)
                                        .minimumTokens(1)
                                        .maxOutputChars(10)
                                        .excludedTools(Set.of())
                                        .build())
                        .build();

        Optional<List<Msg>> result =
                compactor
                        .compactIfNeeded(mock(RuntimeContext.class), input, config, "agent", "s")
                        .block();

        assertTrue(result.isPresent());
        assertTrue(
                TokenCounterUtil.calculateToken(result.orElseThrow())
                        < TokenCounterUtil.calculateToken(input));
    }

    /** Verifies the empty result is preserved when the cutoff is zero and nothing changed. */
    @Test
    void compactIfNeeded_keepsEmptyWhenCutoffZeroAndNothingChanged() {
        RecordingModel model = new RecordingModel();
        ConversationCompactor compactor =
                new ConversationCompactor(model, new MemoryFlushManager(null, null));
        List<Msg> input = List.of(message("M1"), message("M2"));
        CompactionConfig config =
                CompactionConfig.builder()
                        .triggerTokens(1)
                        .keepTokens(1_000_000)
                        .keepMessages(0)
                        .flushBeforeCompact(false)
                        .truncateArgs(null)
                        .prune(null)
                        .build();

        Optional<List<Msg>> result =
                compactor
                        .compactIfNeeded(mock(RuntimeContext.class), input, config, "agent", "s")
                        .block();

        assertTrue(result.isEmpty());
    }

    /** Verifies that a complete stop-reason summary larger than the conversation is rejected. */
    @Test
    void compactIfNeeded_rejectsCompleteSummaryThatDoesNotShrinkConversation() {
        Model model = scriptedSummary("STOP_BIG_SUMMARY " + "x".repeat(3_000), "stop");
        ConversationCompactor compactor =
                new ConversationCompactor(model, new MemoryFlushManager(null, null));

        Optional<List<Msg>> result =
                compactor
                        .compactIfNeeded(
                                mock(RuntimeContext.class),
                                compactableMessages(),
                                config(true),
                                "agent",
                                "s")
                        .block();

        assertTrue(result.isEmpty());
    }

    /** Verifies that summaries stopped at an explicit provider output limit are rejected. */
    @Test
    void compactIfNeeded_rejectsSummariesStoppedAtProviderOutputLimit() {
        assertSummaryRejected("PARTIAL_SUMMARY", "length", Map.of());
        assertSummaryRejected("PARTIAL_SUMMARY", "MAX_TOKENS", Map.of());
        assertSummaryRejected("PARTIAL_SUMMARY", "max_tokens", Map.of());
        assertSummaryRejected(
                "PARTIAL_SUMMARY",
                "incomplete",
                Map.of("openai.response.incomplete_reason", "max_output_tokens"));
    }

    /** Verifies that an explicitly incomplete summary cannot replace earlier messages. */
    @Test
    void compactIfNeeded_rejectsIncompleteSummaryWithoutOutputLimitCause() {
        assertSummaryRejected("INCOMPLETE_SUMMARY", "incomplete", Map.of());
        assertSummaryRejected(
                "FILTERED_SUMMARY",
                "incomplete",
                Map.of("openai.response.incomplete_reason", "content_filter"));
    }

    /** Verifies that an explicit content-filter stop is also rejected. */
    @Test
    void compactIfNeeded_rejectsDirectContentFilterSummary() {
        assertSummaryRejected("FILTERED_SUMMARY", "content_filter", Map.of());
        assertSummaryRejected("FILTERED_SUMMARY", "CONTENT_FILTER", Map.of());
    }

    /**
     * Verifies that rejecting an incomplete summary keeps lightweight reductions instead of
     * replacing the conversation with partial text.
     */
    @Test
    void compactIfNeeded_keepsLightweightReductionsWhenSummaryIsIncomplete() {
        Model model = scriptedSummary("PARTIAL_SUMMARY", "incomplete", Map.of());
        ConversationCompactor compactor =
                new ConversationCompactor(model, new MemoryFlushManager(null, null));
        CompactionConfig config =
                CompactionConfig.builder()
                        .triggerTokens(1)
                        .keepMessages(1)
                        .keepTokens(0)
                        .flushBeforeCompact(false)
                        .truncateArgs(null)
                        .prune(
                                CompactionConfig.PruneConfig.builder()
                                        .protectTokens(0)
                                        .minimumTokens(1)
                                        .maxOutputChars(10)
                                        .excludedTools(Set.of())
                                        .build())
                        .build();
        List<Msg> input =
                List.of(
                        padded("M1"),
                        padded("M2"),
                        toolResult("bash", "x".repeat(100_000)),
                        message("TAIL_1"));

        List<Msg> kept =
                compactor
                        .compactIfNeeded(mock(RuntimeContext.class), input, config, "agent", "s")
                        .block()
                        .orElseThrow();

        assertTrue(
                kept.stream()
                        .noneMatch(
                                msg ->
                                        ConversationCompactor.SUMMARY_MSG_NAME.equals(
                                                msg.getName())));
        assertEquals(4, kept.size());
        assertTrue(text(kept.get(0)).startsWith("M1"));
        assertTrue(text(kept.get(1)).startsWith("M2"));
        assertEquals("TAIL_1", text(kept.get(3)));
        assertTrue(TokenCounterUtil.calculateToken(kept) < TokenCounterUtil.calculateToken(input));
    }

    /** Verifies that providers which omit the finish reason keep working as before. */
    @Test
    void compactIfNeeded_acceptsSummaryWithoutFinishReason() {
        Model model = scriptedSummary("VALID_SUMMARY", null);
        ConversationCompactor compactor =
                new ConversationCompactor(model, new MemoryFlushManager(null, null));
        List<Msg> compacted =
                compactor
                        .compactIfNeeded(
                                mock(RuntimeContext.class),
                                compactableMessages(),
                                config(true),
                                "agent",
                                "s")
                        .block()
                        .orElseThrow();
        assertEquals(ConversationCompactor.SUMMARY_MSG_NAME, compacted.get(0).getName());
        assertTrue(text(compacted.get(0)).contains("VALID_SUMMARY"));
        assertEquals(List.of("TAIL_1", "TAIL_2"), texts(compacted.subList(1, compacted.size())));
    }

    /** Verifies that summary output containing tool calls is rejected as a summary. */
    @Test
    void compactIfNeeded_rejectsSummaryOutputContainingToolCalls() {
        Model model =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                ChatResponse.builder()
                                        .id("tool-summary")
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("CALLING_TOOL_SUMMARY")
                                                                .build(),
                                                        ToolUseBlock.builder()
                                                                .id("call-9")
                                                                .name("search")
                                                                .input(Map.of())
                                                                .build()))
                                        .finishReason("tool_calls")
                                        .build());
                    }

                    @Override
                    public String getModelName() {
                        return "tool-summary";
                    }
                };
        ConversationCompactor compactor =
                new ConversationCompactor(model, new MemoryFlushManager(null, null));

        Optional<List<Msg>> result =
                compactor
                        .compactIfNeeded(
                                mock(RuntimeContext.class),
                                compactableMessages(),
                                config(true),
                                "agent",
                                "s")
                        .block();

        assertTrue(result.isEmpty());
    }

    /** Verifies that blank summary text is rejected instead of replacing history or failing. */
    @Test
    void compactIfNeeded_rejectsBlankSummaryText() {
        Model model = scriptedSummary("   ", "stop");
        ConversationCompactor compactor =
                new ConversationCompactor(model, new MemoryFlushManager(null, null));

        Optional<List<Msg>> result =
                compactor
                        .compactIfNeeded(
                                mock(RuntimeContext.class),
                                compactableMessages(),
                                config(true),
                                "agent",
                                "s")
                        .block();

        assertTrue(result.isEmpty());
    }

    /** Verifies that a complete smaller stop-reason summary replaces the conversation. */
    @Test
    void compactIfNeeded_acceptsCompleteSmallerSummaryWithStopReason() {
        Model model = scriptedSummary("VALID_STOP_SUMMARY", "stop");
        ConversationCompactor compactor =
                new ConversationCompactor(model, new MemoryFlushManager(null, null));
        List<Msg> input = compactableMessages();

        List<Msg> compacted =
                compactor
                        .compactIfNeeded(
                                mock(RuntimeContext.class), input, config(true), "agent", "s")
                        .block()
                        .orElseThrow();

        assertEquals(ConversationCompactor.SUMMARY_MSG_NAME, compacted.get(0).getName());
        assertTrue(text(compacted.get(0)).contains("VALID_STOP_SUMMARY"));
        assertEquals(List.of("TAIL_1", "TAIL_2"), texts(compacted.subList(1, compacted.size())));
        assertTrue(
                TokenCounterUtil.calculateToken(compacted)
                        < TokenCounterUtil.calculateToken(input));
    }

    /**
     * Verifies that an oversized-but-valid summary keeps only the lightweight reductions instead
     * of replacing history.
     */
    @Test
    void compactIfNeeded_keepsLightweightReductionsWhenSummaryDoesNotShrink() {
        Model model = scriptedSummary("BIG_SUMMARY " + "x".repeat(3_000), "stop");
        ConversationCompactor compactor =
                new ConversationCompactor(model, new MemoryFlushManager(null, null));
        CompactionConfig config =
                CompactionConfig.builder()
                        .triggerTokens(1)
                        .keepMessages(1)
                        .keepTokens(0)
                        .flushBeforeCompact(false)
                        .truncateArgs(null)
                        .prune(
                                CompactionConfig.PruneConfig.builder()
                                        .protectTokens(0)
                                        .minimumTokens(1)
                                        .maxOutputChars(10)
                                        .excludedTools(Set.of())
                                        .build())
                        .build();
        List<Msg> input =
                List.of(
                        padded("M1"),
                        padded("M2"),
                        toolResult("bash", "x".repeat(100_000)),
                        message("TAIL_1"));

        Optional<List<Msg>> result =
                compactor
                        .compactIfNeeded(mock(RuntimeContext.class), input, config, "agent", "s")
                        .block();

        List<Msg> kept = result.orElseThrow();
        assertTrue(
                kept.stream()
                        .noneMatch(
                                msg ->
                                        ConversationCompactor.SUMMARY_MSG_NAME.equals(
                                                msg.getName())));
        assertEquals(4, kept.size());
        assertTrue(text(kept.get(0)).startsWith("M1"));
        assertTrue(text(kept.get(1)).startsWith("M2"));
        assertEquals("TAIL_1", text(kept.get(3)));
        assertTrue(TokenCounterUtil.calculateToken(kept) < TokenCounterUtil.calculateToken(input));
    }

    /** Runs one scripted summary against padded input and requires the candidate to be rejected. */
    private static void assertSummaryRejected(
            String summary, String finishReason, Map<String, Object> metadata) {
        Model model = scriptedSummary(summary, finishReason, metadata);
        ConversationCompactor compactor =
                new ConversationCompactor(model, new MemoryFlushManager(null, null));

        Optional<List<Msg>> result =
                compactor
                        .compactIfNeeded(
                                mock(RuntimeContext.class),
                                compactableMessages(),
                                config(true),
                                "agent",
                                "s")
                        .block();

        assertTrue(result.isEmpty());
    }

    /** Creates a summary model emitting scripted text with an explicit finish reason. */
    private static Model scriptedSummary(String text, String finishReason) {
        return scriptedSummary(text, finishReason, Map.of());
    }

    /** Creates a summary model emitting scripted text, finish reason, and metadata. */
    private static Model scriptedSummary(
            String text, String finishReason, Map<String, Object> metadata) {
        return new Model() {
            @Override
            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.just(
                        ChatResponse.builder()
                                .id("scripted-summary")
                                .content(List.of(TextBlock.builder().text(text).build()))
                                .finishReason(finishReason)
                                .metadata(metadata)
                                .build());
            }

            @Override
            public String getModelName() {
                return "scripted-summary";
            }
        };
    }

    /** Verifies that memory-flush fallback does not swallow a user interruption. */
    @Test
    void compactIfNeeded_propagatesInterruptedMemoryFlush() {
        RecordingModel model = new RecordingModel();
        MemoryFlushManager flushManager = mock(MemoryFlushManager.class);
        when(flushManager.flushMemories(any(RuntimeContext.class), anyList()))
                .thenReturn(Mono.error(new InterruptedException("interrupted while flushing")));
        ConversationCompactor compactor = new ConversationCompactor(model, flushManager);

        StepVerifier.create(
                        compactor.compactIfNeeded(
                                mock(RuntimeContext.class),
                                compactableMessages(),
                                config(true),
                                "agent-id",
                                "session-id"))
                .expectError(InterruptedException.class)
                .verify();
    }

    /** Verifies that the durable compaction end event contains before and after metrics. */
    @Test
    void compactIfNeeded_recordsCompactionMetrics() {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        RuntimeContext runtimeContext =
                RuntimeContext.builder().userId("user").sessionId("session").build();
        var log = store.open(new ThreadKey("user", "agent-id", "session", "main"), runtimeContext);
        InvocationRecorder recorder = new InvocationRecorder(log, "turn");
        runtimeContext.put(InvocationRecorder.CONTEXT_KEY, recorder);

        List<Msg> input = compactableMessages();
        MemoryFlushManager flushManager = new MemoryFlushManager(null, null);
        try {
            List<Msg> compacted =
                    new ConversationCompactor(new RecordingModel(), flushManager)
                            .compactIfNeeded(
                                    runtimeContext, input, config(false), "agent-id", "session")
                            .block()
                            .orElseThrow();

            var end =
                    log.readAfter(0, 100).stream()
                            .filter(event -> event.type().equals("compaction/end"))
                            .findFirst()
                            .orElseThrow();
            assertEquals("completed", end.data().get("status"));
            assertEquals(input.size(), end.data().get("beforeMsgCount"));
            assertEquals(
                    TokenCounterUtil.calculateToken(input), end.data().get("beforeTokenCount"));
            assertEquals(compacted.size(), end.data().get("afterMsgCount"));
            assertEquals(
                    TokenCounterUtil.calculateToken(compacted), end.data().get("afterTokenCount"));
        } finally {
            recorder.close();
        }
    }

    /** Verifies that failed compaction records only metrics known before execution. */
    @Test
    void compactIfNeeded_failedEventOmitsAfterMetrics() {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        RuntimeContext runtimeContext =
                RuntimeContext.builder().userId("user").sessionId("session").build();
        var log =
                store.open(
                        new ThreadKey("user", "agent-id", "failed-session", "main"),
                        runtimeContext);
        InvocationRecorder recorder = new InvocationRecorder(log, "turn");
        runtimeContext.put(InvocationRecorder.CONTEXT_KEY, recorder);
        Model failingModel =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.error(new IllegalStateException("summary failed"));
                    }

                    @Override
                    public String getModelName() {
                        return "failing-model";
                    }
                };

        List<Msg> input = compactableMessages();
        try {
            StepVerifier.create(
                            new ConversationCompactor(
                                            failingModel, new MemoryFlushManager(null, null))
                                    .compactIfNeeded(
                                            runtimeContext,
                                            input,
                                            config(false),
                                            "agent-id",
                                            "failed-session"))
                    .expectErrorMessage("summary failed")
                    .verify();

            var end =
                    log.readAfter(0, 100).stream()
                            .filter(event -> event.type().equals("compaction/end"))
                            .findFirst()
                            .orElseThrow();
            assertEquals("failed", end.data().get("status"));
            assertEquals(input.size(), end.data().get("beforeMsgCount"));
            assertEquals(
                    TokenCounterUtil.calculateToken(input), end.data().get("beforeTokenCount"));
            assertFalse(end.data().containsKey("afterMsgCount"));
            assertFalse(end.data().containsKey("afterTokenCount"));
        } finally {
            recorder.close();
        }
    }

    @Test
    void defaultConfigSkipsPruningAndMessageCountCompactionBelowTokenWatermark() {
        RecordingModel model = new RecordingModel();
        ConversationCompactor compactor =
                new ConversationCompactor(model, mock(MemoryFlushManager.class));
        List<Msg> input = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            input.add(toolResult("execute", "x".repeat(4_500)));
        }
        CompactionConfig defaults = CompactionConfig.builder().build();

        Optional<List<Msg>> result =
                compactor
                        .compactIfNeeded(mock(RuntimeContext.class), input, defaults, "agent", "s")
                        .block();

        assertTrue(result.isEmpty());
        assertEquals(0, model.inputs.size());
    }

    @Test
    void directCompactionResolvesTheDynamicWatermark() {
        var model = new RecordingModel(2_000);
        var compactor = new ConversationCompactor(model, null);
        var defaults = CompactionConfig.builder().reserved(0).summaryPrompt("{messages}").build();
        Msg latest = message("continue");
        var below = List.of(message("x".repeat(3_925)), latest);
        var above = List.of(message("x".repeat(4_025)), latest);

        assertTrue(
                compactor
                        .compactIfNeeded(RuntimeContext.empty(), below, defaults, "agent", "s")
                        .block()
                        .isEmpty());
        var compacted =
                compactor
                        .compactIfNeeded(RuntimeContext.empty(), above, defaults, "agent", "s")
                        .block()
                        .orElseThrow();
        assertEquals(1, model.inputs.size());
        assertEquals(latest, compacted.get(1));
    }

    @ParameterizedTest
    @ValueSource(ints = {8_192, 16_384, 20_000})
    void standaloneReservationCannotConsumeTheEntireWindow(int window) {
        var model = new RecordingModel(window);
        var cfg = CompactionConfig.builder().build();
        var effective = cfg.resolveForStandalone(window);
        assertEquals((int) (window / 2 * 0.80), effective.getTriggerTokens());
        assertEquals((int) (window / 2 * 0.10), effective.getKeepTokens());
        var input = List.of(message("Hello"), message("How are you?"));
        var result =
                new ConversationCompactor(model, null)
                        .compactIfNeeded(RuntimeContext.empty(), input, cfg, "agent", "s")
                        .block();
        assertTrue(result.isEmpty());
        assertTrue(model.inputs.isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"1,content_filter", "2,incomplete", "3,content_filter"})
    void rejectedBatchStopsSummarizationWithoutReplacingHistory(int rejectedBatch, String reason) {
        var calls = new AtomicInteger();
        var model = mock(Model.class);
        when(model.getModelName()).thenReturn("small-summary");
        when(model.getContextWindowSize()).thenReturn(1_000);
        when(model.stream(any(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            int batch = calls.incrementAndGet();
                            return Flux.just(
                                    ChatResponse.builder()
                                            .content(
                                                    List.of(
                                                            TextBlock.builder()
                                                                    .text("batch " + batch)
                                                                    .build()))
                                            .finishReason(batch == rejectedBatch ? reason : "stop")
                                            .build());
                        });
        var cfg =
                CompactionConfig.builder()
                        .triggerTokens(10)
                        .keepTokens(0)
                        .keepMessages(1)
                        .flushBeforeCompact(false)
                        .summaryPrompt("{messages}")
                        .build();
        var history =
                List.of(
                        message("a".repeat(1_500)),
                        message("b".repeat(1_500)),
                        message("c".repeat(1_500)),
                        message("tail"));
        var result =
                new ConversationCompactor(model, null)
                        .compactIfNeeded(RuntimeContext.empty(), history, cfg, "agent", "s")
                        .block();
        assertEquals(rejectedBatch, calls.get());
        assertTrue(result.isEmpty());
    }

    @Test
    void oversizedSummaryUsesBatchesOnTheConfiguredModel() {
        var model = new RecordingModel(1_000);
        var compactor = new ConversationCompactor(model, null);
        var config =
                CompactionConfig.builder()
                        .triggerTokens(1)
                        .keepTokens(0)
                        .keepMessages(1)
                        .summaryPrompt("{messages}")
                        .build();
        Msg latest = message("LATEST_REQUEST");
        var history = List.of(message("FIRST_MARKER" + "文字".repeat(1_500) + "LAST_MARKER"), latest);

        var compacted =
                compactor
                        .compactIfNeeded(RuntimeContext.empty(), history, config, "agent", "s")
                        .block()
                        .orElseThrow();

        assertEquals(2, model.inputs.size());
        assertTrue(model.prompt(0).contains("FIRST_MARKER"));
        assertTrue(model.prompt(1).contains("LAST_MARKER"));
        assertTrue(model.prompt(1).contains("PriorSummary: ROUND_1"));
        assertTrue(text(compacted.get(0)).contains("ROUND_2"));
        assertEquals(latest, compacted.get(1));
    }

    @Test
    void lowerBoundSkipsOversizedSuffixesInLongHistories() {
        var model = new RecordingModel();
        var visits = new AtomicLong();
        var counter =
                ConversationCompactor.withTailLowerBound(
                        messages -> {
                            visits.addAndGet(messages.size());
                            return messages.size() * 100L;
                        },
                        message -> 100L,
                        0);
        var compactor = new ConversationCompactor(model, null, counter, message -> 100L);
        var history = Collections.nCopies(4_200, message("working"));
        var config = CompactionConfig.builder().triggerTokens(1).keepTokens(1_000).build();

        var compacted =
                compactor
                        .compactIfNeeded(RuntimeContext.empty(), history, config, "agent", "s")
                        .block()
                        .orElseThrow();
        assertEquals(11, compacted.size());
        assertTrue(visits.get() < 3L * history.size());
    }

    @Test
    void explicitTriggerMessagesAndPruneConfigRemainSupported() {
        RecordingModel model = new RecordingModel();
        ConversationCompactor compactor =
                new ConversationCompactor(model, mock(MemoryFlushManager.class));
        List<Msg> pruneInput = List.of(toolResult("execute", "x".repeat(5_000)), message("now"));
        CompactionConfig pruneOptIn =
                CompactionConfig.builder()
                        .triggerMessages(0)
                        .triggerTokens(Integer.MAX_VALUE)
                        .prune(
                                CompactionConfig.PruneConfig.builder()
                                        .protectTokens(0)
                                        .minimumTokens(100)
                                        .maxOutputChars(100)
                                        .build())
                        .build();

        Optional<List<Msg>> pruned =
                compactor
                        .compactIfNeeded(
                                mock(RuntimeContext.class), pruneInput, pruneOptIn, "agent", "s")
                        .block();

        assertTrue(pruned.isPresent());
        assertEquals(0, model.inputs.size());

        CompactionConfig msgTrigger =
                CompactionConfig.builder()
                        .triggerMessages(3)
                        .keepMessages(1)
                        .keepTokens(0)
                        .flushBeforeCompact(false)
                        .build();
        Optional<List<Msg>> summarized =
                compactor
                        .compactIfNeeded(
                                mock(RuntimeContext.class),
                                compactableMessages(),
                                msgTrigger,
                                "agent",
                                "s")
                        .block();

        assertTrue(summarized.isPresent());
        assertEquals(1, model.inputs.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void truncationFallbackChecksOnlyRemovedMessagesAndPreservesPriorSummary(boolean carryUser) {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        Msg priorSummary = summary("Earlier summary kept verbatim");
        Msg removedRaw = padded("OLD_RAW");
        Msg latest = message("TAIL_KEEP");
        Msg step = assistant("intermediate");
        Msg tail = assistant("tail");
        List<Msg> input =
                carryUser
                        ? List.of(priorSummary, removedRaw, latest, step, tail)
                        : List.of(priorSummary, removedRaw, latest);
        List<Msg> expectedRemoved = carryUser ? List.of(removedRaw, step) : List.of(removedRaw);

        Model truncatedModel =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(ChatResponse.builder().finishReason("length").build());
                    }

                    @Override
                    public String getModelName() {
                        return "truncated-model";
                    }
                };
        AtomicReference<List<Msg>> checked = new AtomicReference<>();
        ConversationCompactor compactor =
                new ConversationCompactor(
                        truncatedModel,
                        null,
                        msgs ->
                                msgs.stream()
                                        .mapToLong(
                                                m ->
                                                        m.getContent().stream()
                                                                .filter(TextBlock.class::isInstance)
                                                                .mapToLong(
                                                                        b ->
                                                                                ((TextBlock) b)
                                                                                        .getText()
                                                                                        .length())
                                                                .sum())
                                        .sum(),
                        m -> 10L,
                        removed -> {
                            checked.set(List.copyOf(removed));
                            return Mono.just(expectedRemoved.equals(removed));
                        });
        RuntimeContext rc = RuntimeContext.builder().userId("u").sessionId("s").build();
        var journal = store.open(new ThreadKey("u", "agent", "s", "main"), rc);
        var recorder = new InvocationRecorder(journal, "turn");
        try {
            rc.put(InvocationRecorder.CONTEXT_KEY, recorder);
            CompactionConfig cfg =
                    CompactionConfig.builder()
                            .triggerTokens(10)
                            .keepTokens(0)
                            .keepMessages(1)
                            .flushBeforeCompact(false)
                            .build();
            List<Msg> result =
                    compactor.compactIfNeeded(rc, input, cfg, "agent", "s").block().orElseThrow();
            assertEquals(expectedRemoved, checked.get());
            assertEquals(carryUser ? 4 : 3, result.size());
            if (carryUser) assertEquals(tail, result.get(3));
            assertEquals(priorSummary, result.get(0));
            assertTrue(text(result.get(1)).contains("thread_history("));
            assertEquals(latest, result.get(2));
        } finally {
            recorder.close();
        }
    }

    @Test
    void localBudgetOverflowFallsBackWhenArchivedWhileModelErrorsPropagate() {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        RuntimeContext rc = RuntimeContext.builder().userId("u").sessionId("s").build();
        var journal = store.open(new ThreadKey("u", "agent", "s", "main"), rc);
        var recorder = new InvocationRecorder(journal, "turn");
        try {
            rc.put(InvocationRecorder.CONTEXT_KEY, recorder);
            // Template without "{messages}" cannot be split by summarizeBatch, triggering local
            // ContextBudgetExceededException against RecordingModel(1_000).
            CompactionConfig unsplittableLocalOverflow =
                    CompactionConfig.builder()
                            .triggerTokens(1)
                            .keepTokens(0)
                            .keepMessages(1)
                            .summaryPrompt("fixed-" + "x".repeat(3_000))
                            .flushBeforeCompact(false)
                            .build();
            List<Msg> singlePrefix = List.of(padded("SINGLE"), message("TAIL"));
            ConversationCompactor fallbackCompactor =
                    new ConversationCompactor(
                            new RecordingModel(1_000),
                            null,
                            msgs -> TokenCounterUtil.calculateToken(msgs),
                            m -> TokenCounterUtil.calculateToken(List.of(m)),
                            removed -> Mono.just(true));
            List<Msg> fallbackResult =
                    fallbackCompactor
                            .compactIfNeeded(
                                    rc, singlePrefix, unsplittableLocalOverflow, "agent", "s")
                            .block()
                            .orElseThrow();
            assertEquals(2, fallbackResult.size());
            assertTrue(text(fallbackResult.get(0)).contains("thread_history("));

            // Provider/model errors (both transient errors and context_length_exceeded) propagate.
            CompactionConfig cfg =
                    CompactionConfig.builder()
                            .triggerTokens(1)
                            .keepTokens(0)
                            .keepMessages(1)
                            .summaryPrompt("{messages}")
                            .flushBeforeCompact(false)
                            .build();
            for (RuntimeException providerError :
                    List.of(
                            new RuntimeException("rate limit exceeded"),
                            new IllegalStateException("context_length_exceeded"))) {
                Model failingModel =
                        new Model() {
                            @Override
                            public Flux<ChatResponse> stream(
                                    List<Msg> messages,
                                    List<ToolSchema> tools,
                                    GenerateOptions options) {
                                return Flux.error(providerError);
                            }

                            @Override
                            public String getModelName() {
                                return "failing-model";
                            }
                        };
                AtomicInteger archiveChecks = new AtomicInteger();
                ConversationCompactor propagatingCompactor =
                        new ConversationCompactor(
                                failingModel,
                                null,
                                msgs -> TokenCounterUtil.calculateToken(msgs),
                                m -> TokenCounterUtil.calculateToken(List.of(m)),
                                removed -> {
                                    archiveChecks.incrementAndGet();
                                    return Mono.just(true);
                                });
                StepVerifier.create(
                                propagatingCompactor.compactIfNeeded(
                                        rc, singlePrefix, cfg, "agent", "s"))
                        .expectErrorMessage(providerError.getMessage())
                        .verify();
                assertEquals(0, archiveChecks.get());
            }
        } finally {
            recorder.close();
        }
    }

    @Test
    void directCompactionWithExplicitTriggerTokensStillResolvesDynamicKeepTail() {
        var model = new RecordingModel(2_000);
        var compactor = new ConversationCompactor(model, null);
        List<Msg> tenMessages = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tenMessages.add(message("item-" + i + " " + "x".repeat(250)));
        }
        CompactionConfig explicitTrigger =
                CompactionConfig.builder()
                        .triggerTokens(500)
                        .flushBeforeCompact(false)
                        .summaryPrompt("{messages}")
                        .build();

        Optional<List<Msg>> compacted =
                compactor
                        .compactIfNeeded(
                                RuntimeContext.empty(), tenMessages, explicitTrigger, "agent", "s")
                        .block();
        assertTrue(compacted.isPresent());
        assertEquals(1, model.inputs.size());
        assertTrue(compacted.get().size() < tenMessages.size());

        CompactionConfig maxTrigger =
                CompactionConfig.builder()
                        .triggerTokens(Integer.MAX_VALUE)
                        .flushBeforeCompact(false)
                        .build();
        assertTrue(
                compactor
                        .compactIfNeeded(
                                RuntimeContext.empty(), tenMessages, maxTrigger, "agent", "s")
                        .block()
                        .isEmpty());
    }

    /** Creates a regular user message. */
    private static Msg message(String text) {
        return Msg.builder()
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    /** Creates an assistant text message. */
    private static Msg assistant(String text) {
        return Msg.builder()
                .role(MsgRole.ASSISTANT)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    /** Creates a prefix user message padded beyond the fixed summary-wrapper cost. */
    private static Msg padded(String label) {
        return message(label + PAD);
    }

    /** Creates a TOOL message carrying a single tool result. */
    private static Msg toolResult(String name, String output) {
        return Msg.builder()
                .role(MsgRole.TOOL)
                .content(
                        ToolResultBlock.builder()
                                .id("call-1")
                                .name(name)
                                .output(TextBlock.builder().text(output).build())
                                .build())
                .build();
    }

    /** Creates a summary message injected by the compactor. */
    private static Msg summary(String text) {
        return Msg.builder()
                .role(MsgRole.USER)
                .name(ConversationCompactor.SUMMARY_MSG_NAME)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    /** Creates an input that always triggers compaction and retains a two-message tail. */
    private static List<Msg> compactableMessages() {
        return List.of(padded("M1"), padded("M2"), message("TAIL_1"), message("TAIL_2"));
    }

    /** Creates focused compaction configuration for fallback-boundary tests. */
    private static CompactionConfig config(boolean flushBeforeCompact) {
        return CompactionConfig.builder()
                .triggerMessages(3)
                .triggerTokens(0)
                .keepMessages(2)
                .keepTokens(0)
                .summaryPrompt("SUMMARY_INPUT:\n{messages}")
                .flushBeforeCompact(flushBeforeCompact)
                .truncateArgs(null)
                .prune(null)
                .build();
    }

    /** Returns the text from the first content block of a message. */
    private static String text(Msg message) {
        return ((TextBlock) message.getContent().get(0)).getText();
    }

    /** Returns message texts for concise routing assertions. */
    private static List<String> texts(List<Msg> messages) {
        return messages.stream().map(ConversationCompactorTest::text).toList();
    }

    /** Holds isolated compactor dependencies and invocation records for each test. */
    private static final class Fixture {

        private final RecordingModel model = new RecordingModel();
        private final MemoryFlushManager flushManager = mock(MemoryFlushManager.class);
        private final RuntimeContext runtimeContext = mock(RuntimeContext.class);
        private final List<List<Msg>> flushInputs = new ArrayList<>();
        private final ConversationCompactor compactor;
        private final CompactionConfig config;

        /** Creates a fixture with memory flushing enabled. */
        private Fixture() {
            this(true);
        }

        /** Creates a fixture with the requested memory-flush setting. */
        private Fixture(boolean flushBeforeCompact) {
            when(flushManager.flushMemories(any(RuntimeContext.class), anyList()))
                    .thenAnswer(
                            invocation -> {
                                List<Msg> input = invocation.getArgument(1);
                                flushInputs.add(List.copyOf(input));
                                return Mono.empty();
                            });
            compactor = new ConversationCompactor(model, flushManager);
            config = config(flushBeforeCompact);
        }

        /** Runs compaction and requires the supplied input to trigger it. */
        private List<Msg> compact(List<Msg> messages) {
            Optional<List<Msg>> result =
                    compactor
                            .compactIfNeeded(
                                    runtimeContext, messages, config, "agent-id", "session-id")
                            .block();
            assertTrue(result.isPresent());
            return result.orElseThrow();
        }
    }

    /** Records summarization prompts and returns a distinct fixed summary for each invocation. */
    private static final class RecordingModel implements Model {

        private final List<List<Msg>> inputs = new ArrayList<>();
        private final int contextWindow;

        private RecordingModel() {
            this(0);
        }

        private RecordingModel(int contextWindow) {
            this.contextWindow = contextWindow;
        }

        @Override
        public int getContextWindowSize() {
            return contextWindow;
        }

        /** Records the model input and emits a fixed text response for the current invocation. */
        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            inputs.add(List.copyOf(messages));
            String summary = "ROUND_" + inputs.size();
            return Flux.just(
                    ChatResponse.builder()
                            .id("summary-" + inputs.size())
                            .content(List.of(TextBlock.builder().text(summary).build()))
                            .build());
        }

        /** Returns the test model name. */
        @Override
        public String getModelName() {
            return "recording-model";
        }

        /** Returns the summarization prompt for the specified invocation. */
        private String prompt(int index) {
            return text(inputs.get(index).get(0));
        }
    }

    /**
     * The started event must reach subscribers before the summary model is invoked: the summary
     * call is the long, silent part of a compaction, and a UI can only show progress if it knows
     * the compaction has begun by then.
     */
    @Test
    void compactIfNeeded_emitsStartedBeforeSummaryModelRuns() {
        List<AgentEvent> events = new ArrayList<>();
        Model model =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        assertEquals(
                                1,
                                events.stream()
                                        .filter(
                                                e ->
                                                        e instanceof CustomEvent custom
                                                                && ConversationCompactor
                                                                        .COMPACTION_STARTED_EVENT
                                                                        .equals(custom.getName()))
                                        .count(),
                                "started must precede the summary model call");
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("SUMMARY" + PAD)
                                                                .build()))
                                        .build());
                    }

                    @Override
                    public String getModelName() {
                        return "start-order-model";
                    }
                };
        List<Msg> input = compactableMessages();

        new ConversationCompactor(
                        model,
                        new MemoryFlushManager(null, null),
                        TokenCounterUtil::calculateToken,
                        message -> TokenCounterUtil.calculateToken(List.of(message)),
                        null,
                        events::add)
                .compactIfNeeded(
                        RuntimeContext.builder().userId("user").sessionId("session").build(),
                        input,
                        config(false),
                        "agent-id",
                        "session")
                .block();

        assertEquals(2, events.size());
        CustomEvent started = (CustomEvent) events.get(0);
        assertEquals(ConversationCompactor.COMPACTION_STARTED_EVENT, started.getName());
        assertEquals(input.size(), started.getValue().get("beforeMsgCount"));
        assertEquals(
                TokenCounterUtil.calculateToken(input),
                ((Number) started.getValue().get("beforeTokenCount")).longValue());
        assertFalse(started.getValue().containsKey("status"));

        CustomEvent finished = (CustomEvent) events.get(1);
        assertEquals(ConversationCompactor.COMPACTION_FINISHED_EVENT, finished.getName());
        assertEquals("completed", finished.getValue().get("status"));
        assertEquals(
                started.getValue().get("compactionId"), finished.getValue().get("compactionId"));
        assertEquals(input.size(), finished.getValue().get("beforeMsgCount"));
        assertTrue(
                ((Number) finished.getValue().get("afterMsgCount")).intValue()
                        < ((Number) finished.getValue().get("beforeMsgCount")).intValue());
        assertTrue(((Number) finished.getValue().get("afterTokenCount")).longValue() > 0);
    }

    /** A failed summary reports {@code failed} without claiming an after-state. */
    @Test
    void compactIfNeeded_emitsFailedWithoutAfterMetrics() {
        List<AgentEvent> events = new ArrayList<>();
        Model failing =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.error(new IllegalStateException("summary failed"));
                    }

                    @Override
                    public String getModelName() {
                        return "failing-summary";
                    }
                };

        StepVerifier.create(
                        new ConversationCompactor(
                                        failing,
                                        new MemoryFlushManager(null, null),
                                        TokenCounterUtil::calculateToken,
                                        message ->
                                                TokenCounterUtil.calculateToken(List.of(message)),
                                        null,
                                        events::add)
                                .compactIfNeeded(
                                        RuntimeContext.builder()
                                                .userId("user")
                                                .sessionId("session")
                                                .build(),
                                        compactableMessages(),
                                        config(false),
                                        "agent-id",
                                        "session"))
                .expectErrorMessage("summary failed")
                .verify();

        assertEquals(2, events.size());
        CustomEvent finished = (CustomEvent) events.get(1);
        assertEquals(ConversationCompactor.COMPACTION_FINISHED_EVENT, finished.getName());
        assertEquals("failed", finished.getValue().get("status"));
        assertFalse(finished.getValue().containsKey("afterMsgCount"));
        assertFalse(finished.getValue().containsKey("afterTokenCount"));
    }

    /** Cancelling the subscriber mid-summary reports {@code cancelled}. */
    @Test
    void compactIfNeeded_emitsCancelledWhenSubscriptionIsDisposed() {
        List<AgentEvent> events = new ArrayList<>();
        Model slow =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.never();
                    }

                    @Override
                    public String getModelName() {
                        return "never-summary";
                    }
                };

        var disposable =
                new ConversationCompactor(
                                slow,
                                new MemoryFlushManager(null, null),
                                TokenCounterUtil::calculateToken,
                                message -> TokenCounterUtil.calculateToken(List.of(message)),
                                null,
                                events::add)
                        .compactIfNeeded(
                                RuntimeContext.builder()
                                        .userId("user")
                                        .sessionId("session")
                                        .build(),
                                compactableMessages(),
                                config(false),
                                "agent-id",
                                "session")
                        .subscribe();

        assertEquals(1, events.size());
        disposable.dispose();

        assertEquals(2, events.size());
        CustomEvent finished = (CustomEvent) events.get(1);
        assertEquals(ConversationCompactor.COMPACTION_FINISHED_EVENT, finished.getName());
        assertEquals("cancelled", finished.getValue().get("status"));
    }

    /** Below the trigger nothing runs, so subscribers must not see a lifecycle event. */
    @Test
    void compactIfNeeded_emitsNothingWhenNotTriggered() {
        List<AgentEvent> events = new ArrayList<>();
        List<Msg> belowTrigger = List.of(padded("M1"), message("TAIL"));

        var result =
                new ConversationCompactor(
                                new RecordingModel(),
                                new MemoryFlushManager(null, null),
                                TokenCounterUtil::calculateToken,
                                message -> TokenCounterUtil.calculateToken(List.of(message)),
                                null,
                                events::add)
                        .compactIfNeeded(
                                RuntimeContext.builder()
                                        .userId("user")
                                        .sessionId("session")
                                        .build(),
                                belowTrigger,
                                config(false),
                                "agent-id",
                                "session")
                        .block();

        assertTrue(result.isEmpty());
        assertTrue(events.isEmpty());
    }

    /** Events mirror the journal record so a subscriber and the log never disagree. */
    @Test
    void compactIfNeeded_eventsMatchJournalRecord() {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        RuntimeContext runtimeContext =
                RuntimeContext.builder().userId("user").sessionId("session").build();
        var log = store.open(new ThreadKey("user", "agent-id", "session", "main"), runtimeContext);
        InvocationRecorder recorder = new InvocationRecorder(log, "turn");
        runtimeContext.put(InvocationRecorder.CONTEXT_KEY, recorder);
        List<AgentEvent> events = new ArrayList<>();

        try {
            new ConversationCompactor(
                            new RecordingModel(),
                            new MemoryFlushManager(null, null),
                            TokenCounterUtil::calculateToken,
                            message -> TokenCounterUtil.calculateToken(List.of(message)),
                            null,
                            events::add)
                    .compactIfNeeded(
                            runtimeContext,
                            compactableMessages(),
                            config(false),
                            "agent-id",
                            "session")
                    .block();
        } finally {
            recorder.close();
        }

        var end =
                log.readAfter(0, 100).stream()
                        .filter(event -> event.type().equals("compaction/end"))
                        .findFirst()
                        .orElseThrow();
        CustomEvent finished = (CustomEvent) events.get(1);
        assertEquals(end.data().get("compactionId"), finished.getValue().get("compactionId"));
        assertEquals(end.data().get("status"), finished.getValue().get("status"));
        assertEquals(end.data().get("beforeMsgCount"), finished.getValue().get("beforeMsgCount"));
        assertEquals(end.data().get("afterMsgCount"), finished.getValue().get("afterMsgCount"));
        assertEquals(
                ((Number) end.data().get("afterTokenCount")).longValue(),
                ((Number) finished.getValue().get("afterTokenCount")).longValue());
    }

    /**
     * A broken journal must not stop the finished event from reaching subscribers, but the failed
     * {@code compaction/end} write still propagates as a {@link JournalException}.
     */
    @Test
    void compactIfNeeded_reportsFinishedEvenWhenJournalRejectsEvents() {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        RuntimeContext runtimeContext =
                RuntimeContext.builder().userId("user").sessionId("session").build();
        var log = store.open(new ThreadKey("user", "agent-id", "session", "main"), runtimeContext);
        InvocationRecorder recorder = new InvocationRecorder(log, "turn");
        runtimeContext.put(InvocationRecorder.CONTEXT_KEY, recorder);
        List<AgentEvent> events = new ArrayList<>();
        Model model =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        recorder.close();
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("SUMMARY" + PAD)
                                                                .build()))
                                        .build());
                    }

                    @Override
                    public String getModelName() {
                        return "journal-break-model";
                    }
                };

        StepVerifier.create(
                        new ConversationCompactor(
                                        model,
                                        new MemoryFlushManager(null, null),
                                        TokenCounterUtil::calculateToken,
                                        message ->
                                                TokenCounterUtil.calculateToken(List.of(message)),
                                        null,
                                        events::add)
                                .compactIfNeeded(
                                        runtimeContext,
                                        compactableMessages(),
                                        config(false),
                                        "agent-id",
                                        "session"))
                .expectErrorMatches(JournalException::causedBy)
                .verify();

        assertEquals(2, events.size());
        assertEquals(
                ConversationCompactor.COMPACTION_FINISHED_EVENT,
                ((CustomEvent) events.get(1)).getName());
        assertEquals("completed", ((CustomEvent) events.get(1)).getValue().get("status"));
    }

    /**
     * D-007: a failed {@code compaction/end} record always propagates so callers can never
     * mistake an unrecorded compaction for a recorded one, with or without event subscribers.
     */
    @Test
    void compactIfNeeded_propagatesEndRecordFailureWithoutEvents() {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        RuntimeContext runtimeContext =
                RuntimeContext.builder().userId("user").sessionId("session").build();
        var log = store.open(new ThreadKey("user", "agent-id", "session", "main"), runtimeContext);
        InvocationRecorder recorder = new InvocationRecorder(log, "turn");
        runtimeContext.put(InvocationRecorder.CONTEXT_KEY, recorder);
        Model model =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        recorder.close();
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("SUMMARY" + PAD)
                                                                .build()))
                                        .build());
                    }

                    @Override
                    public String getModelName() {
                        return "journal-break-model";
                    }
                };

        StepVerifier.create(
                        new ConversationCompactor(
                                        model,
                                        new MemoryFlushManager(null, null),
                                        TokenCounterUtil::calculateToken,
                                        message ->
                                                TokenCounterUtil.calculateToken(List.of(message)),
                                        null,
                                        null)
                                .compactIfNeeded(
                                        runtimeContext,
                                        compactableMessages(),
                                        config(false),
                                        "agent-id",
                                        "session"))
                .expectErrorMatches(JournalException::causedBy)
                .verify();
    }

    /**
     * D-007 applies on the event path too: the finished event has already been emitted, but a
     * failed {@code compaction/end} record still fails the compaction so the journal stays the
     * source of truth.
     */
    @Test
    void compactIfNeeded_propagatesEndRecordFailureWithEvents() {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        RuntimeContext runtimeContext =
                RuntimeContext.builder().userId("user").sessionId("session").build();
        var log = store.open(new ThreadKey("user", "agent-id", "session", "main"), runtimeContext);
        InvocationRecorder recorder = new InvocationRecorder(log, "turn");
        runtimeContext.put(InvocationRecorder.CONTEXT_KEY, recorder);
        List<AgentEvent> events = new ArrayList<>();
        Model model =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        recorder.close();
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("SUMMARY" + PAD)
                                                                .build()))
                                        .build());
                    }

                    @Override
                    public String getModelName() {
                        return "journal-break-model";
                    }
                };

        StepVerifier.create(
                        new ConversationCompactor(
                                        model,
                                        new MemoryFlushManager(null, null),
                                        TokenCounterUtil::calculateToken,
                                        message ->
                                                TokenCounterUtil.calculateToken(List.of(message)),
                                        null,
                                        events::add)
                                .compactIfNeeded(
                                        runtimeContext,
                                        compactableMessages(),
                                        config(false),
                                        "agent-id",
                                        "session"))
                .expectErrorMatches(JournalException::causedBy)
                .verify();

        assertEquals(2, events.size());
        assertEquals(
                ConversationCompactor.COMPACTION_FINISHED_EVENT,
                ((CustomEvent) events.get(1)).getName());
        assertEquals("completed", ((CustomEvent) events.get(1)).getValue().get("status"));
    }

    /**
     * The started event must not be emitted when the journal already rejected
     * {@code compaction/start}: subscribers would otherwise wait forever for a finished event
     * that can never arrive.
     */
    @Test
    void compactIfNeeded_emitsNoStartedWhenJournalRecordFails() {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        RuntimeContext runtimeContext =
                RuntimeContext.builder().userId("user").sessionId("session").build();
        var log = store.open(new ThreadKey("user", "agent-id", "session", "main"), runtimeContext);
        InvocationRecorder recorder = new InvocationRecorder(log, "turn");
        runtimeContext.put(InvocationRecorder.CONTEXT_KEY, recorder);
        List<AgentEvent> events = new ArrayList<>();
        recorder.close();

        StepVerifier.create(
                        new ConversationCompactor(
                                        new RecordingModel(),
                                        new MemoryFlushManager(null, null),
                                        TokenCounterUtil::calculateToken,
                                        message ->
                                                TokenCounterUtil.calculateToken(List.of(message)),
                                        null,
                                        events::add)
                                .compactIfNeeded(
                                        runtimeContext,
                                        compactableMessages(),
                                        config(false),
                                        "agent-id",
                                        "session"))
                .expectError(JournalException.class)
                .verify();

        assertTrue(events.isEmpty());
    }

    /**
     * A subscriber that cancels while handling the started event must not trigger the summary
     * call: work starts only while the subscription is still live.
     */
    @Test
    void compactIfNeeded_startsNoWorkWhenCancelledInStartedCallback() {
        AtomicInteger summaryCalls = new AtomicInteger();
        Model model =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        summaryCalls.incrementAndGet();
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("SUMMARY" + PAD)
                                                                .build()))
                                        .build());
                    }

                    @Override
                    public String getModelName() {
                        return "summary-model";
                    }
                };
        List<AgentEvent> events = new ArrayList<>();
        AtomicReference<Subscription> subscription = new AtomicReference<>();
        new ConversationCompactor(
                        model,
                        new MemoryFlushManager(null, null),
                        TokenCounterUtil::calculateToken,
                        message -> TokenCounterUtil.calculateToken(List.of(message)),
                        null,
                        event -> {
                            events.add(event);
                            if (event instanceof CustomEvent custom
                                    && ConversationCompactor.COMPACTION_STARTED_EVENT.equals(
                                            custom.getName())) {
                                subscription.get().cancel();
                            }
                        })
                .compactIfNeeded(
                        RuntimeContext.builder().userId("user").sessionId("session").build(),
                        compactableMessages(),
                        config(false),
                        "agent-id",
                        "session")
                .subscribe(
                        new CoreSubscriber<Optional<List<Msg>>>() {
                            @Override
                            public void onSubscribe(Subscription s) {
                                subscription.set(s);
                            }

                            @Override
                            public void onNext(Optional<List<Msg>> result) {}

                            @Override
                            public void onError(Throwable error) {}

                            @Override
                            public void onComplete() {}
                        });

        assertEquals(0, summaryCalls.get());
        assertEquals(2, events.size());
        CustomEvent finished = (CustomEvent) events.get(1);
        assertEquals(ConversationCompactor.COMPACTION_FINISHED_EVENT, finished.getName());
        assertEquals("cancelled", finished.getValue().get("status"));
    }

    /** A cancel while {@code compaction/start} is still being committed also records the end. */
    @Test
    void compactIfNeeded_recordsEndWhenCancelledWhileStartIsCommitting() {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        RuntimeContext runtimeContext =
                RuntimeContext.builder().userId("user").sessionId("session").build();
        var log = store.open(new ThreadKey("user", "agent-id", "session", "main"), runtimeContext);
        InvocationRecorder recorder = new InvocationRecorder(log, "turn");
        runtimeContext.put(InvocationRecorder.CONTEXT_KEY, recorder);

        new ConversationCompactor(new RecordingModel(), new MemoryFlushManager(null, null))
                .compactIfNeeded(
                        runtimeContext, compactableMessages(), config(false), "agent-id", "session")
                .subscribe()
                .dispose();
        recorder.flushNow();

        var facts =
                log.readAfter(0, 100).stream()
                        .filter(e -> e.type().startsWith("compaction/"))
                        .toList();
        assertEquals(
                List.of("compaction/start", "compaction/end"),
                facts.stream().map(e -> e.type()).toList());
        assertEquals("cancelled", facts.get(1).data().get("status"));
        recorder.close();
    }

    /**
     * When the compaction already failed, a failed compaction/end record must keep the
     * JournalException so middleware does not mistake it for a plain compaction failure.
     */
    @Test
    void compactIfNeeded_keepsJournalExceptionWhenSummaryAndEndRecordBothFail() {
        InMemoryThreadJournalStore store = new InMemoryThreadJournalStore();
        RuntimeContext runtimeContext =
                RuntimeContext.builder().userId("user").sessionId("session").build();
        var log = store.open(new ThreadKey("user", "agent-id", "session", "main"), runtimeContext);
        InvocationRecorder recorder = new InvocationRecorder(log, "turn");
        runtimeContext.put(InvocationRecorder.CONTEXT_KEY, recorder);
        Model model =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        recorder.close();
                        return Flux.error(new IllegalStateException("summary failed"));
                    }

                    @Override
                    public String getModelName() {
                        return "failing-summary";
                    }
                };

        StepVerifier.create(
                        new ConversationCompactor(
                                        model,
                                        new MemoryFlushManager(null, null),
                                        TokenCounterUtil::calculateToken,
                                        message ->
                                                TokenCounterUtil.calculateToken(List.of(message)),
                                        null,
                                        event -> {})
                                .compactIfNeeded(
                                        runtimeContext,
                                        compactableMessages(),
                                        config(false),
                                        "agent-id",
                                        "session"))
                .expectErrorMatches(JournalException::causedBy)
                .verify();
    }

    /**
     * A provider timeout (a {@link ModelException} wrapping a {@link TimeoutException}) reports
     * {@code failed} like any other summary error — the call itself was not cancelled.
     */
    @Test
    void compactIfNeeded_reportsTimeoutAsFailed() {
        List<AgentEvent> events = new ArrayList<>();
        Model timingOut =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.error(
                                new ModelException(
                                        "Model request timeout after PT0.001S",
                                        new TimeoutException("Model request timeout"),
                                        "timeout-model",
                                        "timeout"));
                    }

                    @Override
                    public String getModelName() {
                        return "timeout-model";
                    }
                };

        StepVerifier.create(
                        new ConversationCompactor(
                                        timingOut,
                                        new MemoryFlushManager(null, null),
                                        TokenCounterUtil::calculateToken,
                                        message ->
                                                TokenCounterUtil.calculateToken(List.of(message)),
                                        null,
                                        events::add)
                                .compactIfNeeded(
                                        RuntimeContext.builder()
                                                .userId("user")
                                                .sessionId("session")
                                                .build(),
                                        compactableMessages(),
                                        config(false),
                                        "agent-id",
                                        "session"))
                .expectErrorMessage("Model request timeout after PT0.001S")
                .verify();

        assertEquals(2, events.size());
        assertEquals("failed", ((CustomEvent) events.get(1)).getValue().get("status"));
    }

    /**
     * A failing after-metrics estimate must neither lose the compaction result nor hide the
     * finished event: only the after counts are dropped.
     */
    @Test
    void compactIfNeeded_keepsResultWhenAfterMetricsFail() {
        AtomicBoolean summarized = new AtomicBoolean();
        AtomicInteger afterSummaryCalls = new AtomicInteger();
        Model model =
                new Model() {
                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        summarized.set(true);
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("SUMMARY" + PAD)
                                                                .build()))
                                        .build());
                    }

                    @Override
                    public String getModelName() {
                        return "summary-model";
                    }
                };
        List<AgentEvent> events = new ArrayList<>();
        StepVerifier.create(
                        new ConversationCompactor(
                                        model,
                                        new MemoryFlushManager(null, null),
                                        messages -> {
                                            // The first estimate after the summary is the
                                            // candidate-size check; the second is the finished
                                            // event's after-metrics estimate.
                                            if (summarized.get()
                                                    && afterSummaryCalls.incrementAndGet() == 2)
                                                throw new IllegalStateException("metrics failed");
                                            return TokenCounterUtil.calculateToken(messages);
                                        },
                                        message ->
                                                TokenCounterUtil.calculateToken(List.of(message)),
                                        null,
                                        events::add)
                                .compactIfNeeded(
                                        RuntimeContext.builder()
                                                .userId("user")
                                                .sessionId("session")
                                                .build(),
                                        compactableMessages(),
                                        config(false),
                                        "agent-id",
                                        "session"))
                .assertNext(result -> assertTrue(result.isPresent()))
                .verifyComplete();

        assertEquals(2, events.size());
        CustomEvent finished = (CustomEvent) events.get(1);
        assertEquals(ConversationCompactor.COMPACTION_FINISHED_EVENT, finished.getName());
        assertEquals("completed", finished.getValue().get("status"));
        assertFalse(finished.getValue().containsKey("afterMsgCount"));
        assertFalse(finished.getValue().containsKey("afterTokenCount"));
    }
}
