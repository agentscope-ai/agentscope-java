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
package io.agentscope.core.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ModelRequestPreparer;
import io.agentscope.core.middleware.PreparedModelCall;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.Toolkit;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class PromptCacheDiagnosticsTest {

    private static final RuntimeContext DEFAULT_CONTEXT =
            RuntimeContext.builder()
                    .userId("user-1")
                    .sessionId("session-1")
                    .threadId("thread-1")
                    .build();

    @Test
    void firstCallHasNoBaselineAndAppendingMessagesDoesNotChangePrefix() throws Exception {
        Fixture fixture = new Fixture(PromptCacheDiagnostics.builder());
        Model model = new NamedModel("model-a");

        PromptCacheDiagnostic first =
                fixture.call(
                        DEFAULT_CONTEXT,
                        ModelRequestPreparer.Purpose.REASONING,
                        input(model, List.of(user("hello")), List.of()),
                        usage(1000, 600));
        assertEquals(
                List.of(PromptCacheDiagnostic.PossibleCause.NO_BASELINE), first.possibleCauses());
        assertEquals(0, first.previousInputTokens());
        assertEquals(1000, first.currentInputTokens());
        assertEquals(PromptCacheDiagnostic.ReportedCacheState.REPORTED, first.reportedCache());
        assertEquals("none", first.firstChangedSection());

        PromptCacheDiagnostic second =
                fixture.call(
                        DEFAULT_CONTEXT,
                        ModelRequestPreparer.Purpose.REASONING,
                        input(
                                model,
                                List.of(user("hello"), assistant("hi"), user("again")),
                                List.of()),
                        usage(1300, 900));
        assertEquals("none", second.firstChangedSection());
        assertTrue(second.observedChanges().contains("2 messages appended"));
        assertTrue(second.possibleCauses().isEmpty());
        assertEquals(1000, second.previousInputTokens());
        assertEquals(1300, second.currentInputTokens());
    }

    @Test
    void changedMessageProducesALocalRequestHint() throws Exception {
        Fixture fixture = new Fixture(PromptCacheDiagnostics.builder());
        Model model = new NamedModel("model-a");

        fixture.call(
                DEFAULT_CONTEXT,
                ModelRequestPreparer.Purpose.REASONING,
                input(model, List.of(user("hello")), List.of()),
                usage(2048, 1500));
        PromptCacheDiagnostic changed =
                fixture.call(
                        DEFAULT_CONTEXT,
                        ModelRequestPreparer.Purpose.REASONING,
                        input(model, List.of(user("hello changed")), List.of()),
                        usage(2048, 0));

        assertEquals("messages[0]", changed.firstChangedSection());
        assertTrue(
                changed.possibleCauses()
                        .contains(PromptCacheDiagnostic.PossibleCause.LOCAL_REQUEST_CHANGED));
        assertTrue(changed.observedChanges().contains("Message changed at messages[0]"));
        assertTrue(changed.estimatedMissedTokens() > 1024);
    }

    @Test
    void cacheRelevantMessageMetadataBreaksTheFingerprint() {
        PromptCacheFingerprinter fingerprinter = new PromptCacheFingerprinter();
        Model model = new NamedModel("model-a");

        Msg cacheEnabled =
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("same content")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, true))
                        .build();
        Msg cacheDisabled =
                Msg.builder()
                        .role(MsgRole.USER)
                        .textContent("same content")
                        .metadata(Map.of(MessageMetadataKeys.CACHE_CONTROL, false))
                        .build();
        assertFalse(
                hashes(
                                fingerprinter
                                        .fingerprint(
                                                input(model, List.of(cacheEnabled), List.of()), 0)
                                        .sections())
                        .equals(
                                hashes(
                                        fingerprinter
                                                .fingerprint(
                                                        input(
                                                                model,
                                                                List.of(cacheDisabled),
                                                                List.of()),
                                                        0)
                                                .sections())));

        Msg explicitPrefix =
                Msg.builder()
                        .role(MsgRole.SYSTEM)
                        .textContent("system instructions")
                        .metadata(Map.of(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS, 1))
                        .build();
        Msg volatileSystem =
                Msg.builder()
                        .role(MsgRole.SYSTEM)
                        .textContent("system instructions")
                        .metadata(Map.of(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS, 0))
                        .build();
        assertFalse(
                hashes(
                                fingerprinter
                                        .fingerprint(
                                                input(model, List.of(explicitPrefix), List.of()), 0)
                                        .sections())
                        .equals(
                                hashes(
                                        fingerprinter
                                                .fingerprint(
                                                        input(
                                                                model,
                                                                List.of(volatileSystem),
                                                                List.of()),
                                                        0)
                                                .sections())));
    }

    @Test
    void systemBlocksAreFingerprintedSeparately() throws Exception {
        Fixture fixture = new Fixture(PromptCacheDiagnostics.builder());
        Model model = new NamedModel("model-a");

        Msg first =
                system(
                        "stable instruction block that remains byte-for-byte unchanged",
                        "volatile state one");
        Msg changed =
                system(
                        "stable instruction block that remains byte-for-byte unchanged",
                        "volatile state two");

        fixture.call(
                DEFAULT_CONTEXT,
                ModelRequestPreparer.Purpose.REASONING,
                input(model, List.of(first), List.of()),
                usage(4096, 3000));
        PromptCacheDiagnostic diagnostic =
                fixture.call(
                        DEFAULT_CONTEXT,
                        ModelRequestPreparer.Purpose.REASONING,
                        input(model, List.of(changed), List.of()),
                        usage(4096, 0));

        assertEquals("system[1]", diagnostic.firstChangedSection());
        assertTrue(diagnostic.reusablePrefixRatio() > 0.0);
        assertTrue(diagnostic.reusablePrefixRatio() < 1.0);
        assertTrue(diagnostic.observedChanges().contains("System prompt changed at system[1]"));
    }

    @Test
    void changingModelReportsModelHintAndResetsReportedCacheState() throws Exception {
        Fixture fixture = new Fixture(PromptCacheDiagnostics.builder());
        Model firstModel = new NamedModel("model-a");
        Model secondModel = new NamedModel("model-b");
        Msg message = user("hello");

        fixture.call(
                DEFAULT_CONTEXT,
                ModelRequestPreparer.Purpose.REASONING,
                input(firstModel, List.of(message), List.of()),
                usage(2048, 1500));
        PromptCacheDiagnostic changed =
                fixture.call(
                        DEFAULT_CONTEXT,
                        ModelRequestPreparer.Purpose.REASONING,
                        input(secondModel, List.of(message), List.of()),
                        usage(2048, 0));

        assertTrue(changed.modelChanged());
        assertEquals("model+options", changed.firstChangedSection());
        assertTrue(
                changed.possibleCauses()
                        .contains(PromptCacheDiagnostic.PossibleCause.MODEL_CHANGED));
        assertTrue(
                changed.possibleCauses()
                        .contains(PromptCacheDiagnostic.PossibleCause.LOCAL_REQUEST_CHANGED));
        assertEquals(PromptCacheDiagnostic.ReportedCacheState.UNKNOWN, changed.reportedCache());
    }

    @Test
    void idleGapBeyondTtlProducesATtlHint() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        Fixture fixture = new Fixture(PromptCacheDiagnostics.builder().clock(clock));
        Model model = new NamedModel("model-a");
        ModelCallInput input = input(model, List.of(user("hello")), List.of());

        fixture.call(
                DEFAULT_CONTEXT, ModelRequestPreparer.Purpose.REASONING, input, usage(2048, 1500));
        clock.advance(Duration.ofMinutes(6));
        PromptCacheDiagnostic afterGap =
                fixture.call(
                        DEFAULT_CONTEXT,
                        ModelRequestPreparer.Purpose.REASONING,
                        input,
                        usage(2048, 0));

        assertTrue(
                afterGap.possibleCauses()
                        .contains(PromptCacheDiagnostic.PossibleCause.TTL_EXPIRED));
        assertTrue(afterGap.idleDuration().equals(Duration.ofMinutes(6)));
        assertTrue(afterGap.estimatedMissedTokens() >= 1024);
    }

    @Test
    void unchangedPrefixWithMissIsIndeterminateAndCanBeInconsistent() throws Exception {
        Fixture fixture = new Fixture(PromptCacheDiagnostics.builder());
        Model model = new NamedModel("model-a");
        ModelCallInput input = input(model, List.of(user("hello")), List.of());

        fixture.call(
                DEFAULT_CONTEXT, ModelRequestPreparer.Purpose.REASONING, input, usage(2048, 1500));
        PromptCacheDiagnostic second =
                fixture.call(
                        DEFAULT_CONTEXT,
                        ModelRequestPreparer.Purpose.REASONING,
                        input,
                        usage(4096, 0));

        assertTrue(
                second.possibleCauses()
                        .contains(PromptCacheDiagnostic.PossibleCause.INDETERMINATE));
        assertTrue(second.inconsistent());
        assertEquals(1.0, second.reusablePrefixRatio());
        assertFalse(second.modelChanged());
        assertEquals("none", second.firstChangedSection());
    }

    @Test
    void sessionAndPurposeKeysAreIsolated() throws Exception {
        Fixture fixture = new Fixture(PromptCacheDiagnostics.builder());
        Model model = new NamedModel("model-a");
        ModelCallInput input = input(model, List.of(user("hello")), List.of());
        RuntimeContext otherContext =
                RuntimeContext.builder()
                        .userId("user-1")
                        .sessionId("session-1")
                        .threadId("thread-2")
                        .build();

        PromptCacheDiagnostic first =
                fixture.call(
                        DEFAULT_CONTEXT,
                        ModelRequestPreparer.Purpose.REASONING,
                        input,
                        usage(2048, 1500));
        assertTrue(
                first.possibleCauses().contains(PromptCacheDiagnostic.PossibleCause.NO_BASELINE));

        PromptCacheDiagnostic otherThread =
                fixture.call(
                        otherContext,
                        ModelRequestPreparer.Purpose.REASONING,
                        input,
                        usage(2048, 1500));
        assertTrue(
                otherThread
                        .possibleCauses()
                        .contains(PromptCacheDiagnostic.PossibleCause.NO_BASELINE));
        assertFalse(first.sessionCorrelationId().equals(otherThread.sessionCorrelationId()));

        PromptCacheDiagnostic summary =
                fixture.call(
                        DEFAULT_CONTEXT,
                        ModelRequestPreparer.Purpose.SUMMARY,
                        input,
                        usage(2048, 1500));
        assertTrue(
                summary.possibleCauses().contains(PromptCacheDiagnostic.PossibleCause.NO_BASELINE));
        assertEquals(ModelRequestPreparer.Purpose.SUMMARY, summary.purpose());
    }

    @Test
    void unsuccessfulAttemptWithoutEndEventDoesNotAdvanceBaseline() throws Exception {
        Fixture fixture = new Fixture(PromptCacheDiagnostics.builder());
        Model model = new NamedModel("model-a");
        ModelCallInput baseline = input(model, List.of(user("stable")), List.of());

        fixture.call(
                DEFAULT_CONTEXT,
                ModelRequestPreparer.Purpose.REASONING,
                baseline,
                usage(2048, 1500));
        fixture.prepare(
                DEFAULT_CONTEXT,
                ModelRequestPreparer.Purpose.REASONING,
                input(model, List.of(user("failed or cancelled candidate")), List.of()));

        PromptCacheDiagnostic next =
                fixture.call(
                        DEFAULT_CONTEXT,
                        ModelRequestPreparer.Purpose.REASONING,
                        baseline,
                        usage(2048, 1500));

        assertEquals(2048, next.previousInputTokens());
        assertEquals("none", next.firstChangedSection());
        assertTrue(next.possibleCauses().isEmpty());
    }

    @Test
    void repeatedZeroCacheCountsRemainUnknownAndIndeterminate() throws Exception {
        Fixture fixture = new Fixture(PromptCacheDiagnostics.builder());
        ModelCallInput input = input(new NamedModel("model-a"), List.of(user("stable")), List.of());

        PromptCacheDiagnostic first =
                fixture.call(
                        DEFAULT_CONTEXT,
                        ModelRequestPreparer.Purpose.REASONING,
                        input,
                        usage(2048, 0));
        assertEquals(PromptCacheDiagnostic.ReportedCacheState.UNKNOWN, first.reportedCache());

        PromptCacheDiagnostic second =
                fixture.call(
                        DEFAULT_CONTEXT,
                        ModelRequestPreparer.Purpose.REASONING,
                        input,
                        usage(2048, 0));
        assertEquals(PromptCacheDiagnostic.ReportedCacheState.UNKNOWN, second.reportedCache());
        assertTrue(
                second.possibleCauses()
                        .contains(PromptCacheDiagnostic.PossibleCause.INDETERMINATE));
        assertEquals(2048, second.estimatedMissedTokens());
    }

    @Test
    void noiseFloorBoundaryControlsMissHints() throws Exception {
        Fixture fixture = new Fixture(PromptCacheDiagnostics.builder().noiseFloorTokens(2048));
        ModelCallInput input = input(new NamedModel("model-a"), List.of(user("stable")), List.of());

        fixture.call(
                DEFAULT_CONTEXT, ModelRequestPreparer.Purpose.REASONING, input, usage(4096, 3000));
        PromptCacheDiagnostic below =
                fixture.call(
                        DEFAULT_CONTEXT,
                        ModelRequestPreparer.Purpose.REASONING,
                        input,
                        usage(4096, 2049));
        assertTrue(below.possibleCauses().isEmpty());
        assertEquals(2047, below.estimatedMissedTokens());

        PromptCacheDiagnostic atBoundary =
                fixture.call(
                        DEFAULT_CONTEXT,
                        ModelRequestPreparer.Purpose.REASONING,
                        input,
                        usage(4096, 2048));
        assertTrue(
                atBoundary
                        .possibleCauses()
                        .contains(PromptCacheDiagnostic.PossibleCause.INDETERMINATE));
        assertEquals(2048, atBoundary.estimatedMissedTokens());
    }

    @Test
    void duplicateEndEventForTheSameCallOnlyEmitsOneDiagnostic() throws Exception {
        Fixture fixture = new Fixture(PromptCacheDiagnostics.builder());
        RuntimeContext context = DEFAULT_CONTEXT;
        Model model = new NamedModel("model-a");
        ModelCallInput input = input(model, List.of(user("hello")), List.of());
        String callId = fixture.prepare(context, ModelRequestPreparer.Purpose.REASONING, input);
        ModelCallEndEvent end = new ModelCallEndEvent(callId, usage(100, 40));

        fixture.middleware.onAgentEvent(fixture.agent, context, end);
        assertNotNull(fixture.diagnostics.poll(5, TimeUnit.SECONDS));

        fixture.middleware.onAgentEvent(fixture.agent, context, end);
        assertNull(fixture.diagnostics.poll(300, TimeUnit.MILLISECONDS));
    }

    @Test
    void formattingDoesNotExposePromptTextOrToolNames() throws Exception {
        Fixture fixture = new Fixture(PromptCacheDiagnostics.builder());
        Model model = new NamedModel("model-a");
        ToolSchema firstTool =
                ToolSchema.builder()
                        .name("secret_tool_name")
                        .description("secret tool description")
                        .parameters(Map.of("type", "object", "properties", Map.of()))
                        .build();
        ToolSchema changedTool =
                ToolSchema.builder()
                        .name("secret_tool_name")
                        .description("secret tool description")
                        .parameters(Map.of("type", "object", "properties", Map.of("x", Map.of())))
                        .build();
        Msg secretMessage = user("SECRET_PROMPT_TEXT");

        fixture.call(
                DEFAULT_CONTEXT,
                ModelRequestPreparer.Purpose.REASONING,
                input(model, List.of(secretMessage), List.of(firstTool)),
                usage(2048, 1500));
        PromptCacheDiagnostic second =
                fixture.call(
                        DEFAULT_CONTEXT,
                        ModelRequestPreparer.Purpose.REASONING,
                        input(model, List.of(secretMessage), List.of(changedTool)),
                        usage(2048, 0));
        String text = second.format();

        assertTrue(text.contains("Tool definition changed at tools[0].parameters"));
        assertFalse(text.contains("secret_tool_name"));
        assertFalse(text.contains("secret tool description"));
        assertFalse(text.contains("SECRET_PROMPT_TEXT"));
    }

    @Test
    void regeneratedMessageMetadataDoesNotBreakFingerprintButToolCallIdDoes() {
        PromptCacheFingerprinter fingerprinter = new PromptCacheFingerprinter();
        Model model = new NamedModel("model-a");

        Msg first =
                Msg.builder()
                        .role(MsgRole.USER)
                        .id("id-one")
                        .timestamp("2026-01-01 00:00:00.000")
                        .textContent("same content")
                        .build();
        Msg regenerated =
                Msg.builder()
                        .role(MsgRole.USER)
                        .id("id-two")
                        .timestamp("2026-01-02 00:00:00.000")
                        .metadata(
                                Map.of(
                                        Msg.METADATA_SYNTHETIC,
                                        true,
                                        Msg.METADATA_REMINDER_KIND,
                                        "x"))
                        .textContent("same content")
                        .build();
        PromptCacheSnapshot firstSnapshot =
                fingerprinter.fingerprint(input(model, List.of(first), List.of()), 0);
        PromptCacheSnapshot regeneratedSnapshot =
                fingerprinter.fingerprint(input(model, List.of(regenerated), List.of()), 0);

        assertEquals(hashes(firstSnapshot.sections()), hashes(regeneratedSnapshot.sections()));
        assertFalse(
                firstSnapshot.sections().get(firstSnapshot.sections().size() - 1).synthetic()
                        == regeneratedSnapshot
                                .sections()
                                .get(regeneratedSnapshot.sections().size() - 1)
                                .synthetic());

        Msg firstToolCall =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id("call-1")
                                                .name("lookup")
                                                .input(Map.of())
                                                .build()))
                        .build();
        Msg secondToolCall =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .content(
                                List.of(
                                        ToolUseBlock.builder()
                                                .id("call-2")
                                                .name("lookup")
                                                .input(Map.of())
                                                .build()))
                        .build();
        PromptCacheSnapshot firstCallSnapshot =
                fingerprinter.fingerprint(input(model, List.of(firstToolCall), List.of()), 0);
        PromptCacheSnapshot secondCallSnapshot =
                fingerprinter.fingerprint(input(model, List.of(secondToolCall), List.of()), 0);
        assertFalse(
                hashes(firstCallSnapshot.sections()).equals(hashes(secondCallSnapshot.sections())));

        PromptCacheSnapshot withGroupCount =
                fingerprinter.fingerprint(input(model, List.of(first), List.of()), 3);
        assertEquals(hashes(firstSnapshot.sections()), hashes(withGroupCount.sections()));
        assertEquals(3, withGroupCount.activeGroupCount());

        GenerateOptions options =
                GenerateOptions.builder().baseUrl("https://private.example.invalid/v1").build();
        PromptCacheSnapshot privateSnapshot =
                fingerprinter.fingerprint(
                        new ModelCallInput(List.of(first), List.of(), options, model), 0);
        assertFalse(privateSnapshot.toString().contains("private.example.invalid"));
        assertFalse(privateSnapshot.toString().contains("same content"));
    }

    @Test
    void trackerIsBoundedAndRejectsNegativeConfiguration() {
        PromptCacheSessionTracker tracker = new PromptCacheSessionTracker(2);
        PromptCacheSnapshot snapshot = new PromptCacheSnapshot("model", List.of(), 0, 0, 0, 0);
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        for (int i = 0; i < 3; i++) {
            tracker.commit(
                    new PromptCacheSessionTracker.SessionKey(
                            "u", "s", "t" + i, ModelRequestPreparer.Purpose.REASONING),
                    snapshot,
                    usage(100, 0),
                    now.plusSeconds(i));
        }
        assertEquals(2, tracker.size());
        PromptCacheSessionTracker.Transition evicted =
                tracker.commit(
                        new PromptCacheSessionTracker.SessionKey(
                                "u", "s", "t0", ModelRequestPreparer.Purpose.REASONING),
                        snapshot,
                        usage(100, 0),
                        now.plusSeconds(3));
        assertNull(evicted.previous(), "an LRU-evicted session must start without a baseline");
        assertThrows(
                IllegalArgumentException.class,
                () -> PromptCacheDiagnostics.builder().maxTrackedSessions(0));
        assertThrows(
                IllegalArgumentException.class,
                () -> PromptCacheDiagnostics.builder().noiseFloorTokens(-1));
        assertThrows(NullPointerException.class, () -> PromptCacheDiagnostics.builder().ttl(null));
    }

    @Test
    void middlewareReceivesDiagnosticThroughARealReActCall() throws Exception {
        BlockingQueue<PromptCacheDiagnostic> diagnostics = new LinkedBlockingQueue<>();
        PromptCacheDiagnostics middleware =
                PromptCacheDiagnostics.builder().listener(diagnostics::add).build();
        Model model = new ReportingModel();
        ReActAgent agent =
                ReActAgent.builder()
                        .name("diagnostics-test")
                        .model(model)
                        .toolkit(new Toolkit())
                        .middleware(middleware)
                        .build();

        Msg result = agent.call(List.of(user("hello"))).block();
        PromptCacheDiagnostic diagnostic = diagnostics.poll(5, TimeUnit.SECONDS);

        assertNotNull(result);
        assertEquals("ok", result.getTextContent());
        assertNotNull(diagnostic, "diagnostic callback did not arrive");
        assertEquals(ModelRequestPreparer.Purpose.REASONING, diagnostic.purpose());
        assertEquals(
                List.of(PromptCacheDiagnostic.PossibleCause.NO_BASELINE),
                diagnostic.possibleCauses());
        assertEquals(100, diagnostic.currentInputTokens());
        assertEquals(40, diagnostic.cachedTokens());
        assertEquals(PromptCacheDiagnostic.ReportedCacheState.REPORTED, diagnostic.reportedCache());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void successfulFallbackCallReplacesThePendingPrimarySnapshot(boolean withPreparer)
            throws Exception {
        BlockingQueue<PromptCacheDiagnostic> diagnostics = new LinkedBlockingQueue<>();
        PromptCacheDiagnostics middleware =
                PromptCacheDiagnostics.builder().listener(diagnostics::add).build();
        ReActAgent.Builder builder =
                ReActAgent.builder()
                        .name("fallback-diagnostics-test")
                        .model(new FailOnceReportingModel())
                        .fallbackModel(new FallbackReportingModel())
                        .toolkit(new Toolkit())
                        .middleware(middleware);
        if (withPreparer) {
            builder.modelRequestPreparer((a, ctx, request, callId, purpose) -> Mono.just(request));
        }

        try (ReActAgent agent = builder.build()) {
            agent.call(List.of(user("first turn"))).block();
            PromptCacheDiagnostic first = diagnostics.poll(5, TimeUnit.SECONDS);
            assertNotNull(first);
            assertEquals(
                    List.of(PromptCacheDiagnostic.PossibleCause.NO_BASELINE),
                    first.possibleCauses());

            agent.call(List.of(user("second turn"))).block();
            PromptCacheDiagnostic second = diagnostics.poll(5, TimeUnit.SECONDS);

            assertNotNull(second);
            assertTrue(second.modelChanged());
            assertEquals("model+options", second.firstChangedSection());
            assertTrue(
                    second.possibleCauses()
                            .contains(PromptCacheDiagnostic.PossibleCause.MODEL_CHANGED));
        }
    }

    private static java.util.Set<String> hashes(List<PromptCacheSnapshot.Section> sections) {
        java.util.Set<String> result = new java.util.LinkedHashSet<>();
        for (PromptCacheSnapshot.Section section : sections) {
            result.add(section.hash());
        }
        return result;
    }

    private static ModelCallInput input(Model model, List<Msg> messages, List<ToolSchema> tools) {
        return new ModelCallInput(messages, tools, null, model);
    }

    private static Msg user(String text) {
        return Msg.builder().role(MsgRole.USER).textContent(text).build();
    }

    private static Msg assistant(String text) {
        return Msg.builder().role(MsgRole.ASSISTANT).textContent(text).build();
    }

    private static Msg system(String... blocks) {
        return Msg.builder()
                .role(MsgRole.SYSTEM)
                .content(
                        java.util.Arrays.stream(blocks)
                                .<ContentBlock>map(text -> TextBlock.builder().text(text).build())
                                .toList())
                .build();
    }

    private static ChatUsage usage(int input, int cached) {
        return new ChatUsage(input, 0, cached, 0, 0, 0, 0.1);
    }

    private static final class NamedModel implements Model {

        private final String name;

        private NamedModel(String name) {
            this.name = name;
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.empty();
        }

        @Override
        public String getModelName() {
            return name;
        }
    }

    private static final class ReportingModel implements Model {

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("ok").build()))
                            .usage(new ChatUsage(100, 5, 40, 0, 0, 0, 0.1))
                            .build());
        }

        @Override
        public String getModelName() {
            return "reporting-model";
        }
    }

    private static final class FailOnceReportingModel implements Model {

        private final AtomicInteger calls = new AtomicInteger();

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            if (calls.getAndIncrement() == 0) {
                return Flux.error(new IllegalStateException("primary unavailable"));
            }
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("primary").build()))
                            .usage(new ChatUsage(2048, 0, 0, 0, 0, 0, 0.1))
                            .build());
        }

        @Override
        public String getModelName() {
            return "fail-once-primary";
        }
    }

    private static final class FallbackReportingModel implements Model {

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("fallback").build()))
                            .usage(new ChatUsage(2048, 0, 1500, 0, 0, 0, 0.1))
                            .build());
        }

        @Override
        public String getModelName() {
            return "fallback-model";
        }
    }

    private static final class Fixture {

        private final BlockingQueue<PromptCacheDiagnostic> diagnostics =
                new LinkedBlockingQueue<>();
        private final PromptCacheDiagnostics middleware;
        private final Agent agent = mock(Agent.class);
        private int sequence;

        private Fixture(PromptCacheDiagnostics.Builder builder) {
            this.middleware = builder.listener(diagnostics::add).build();
        }

        private PromptCacheDiagnostic call(
                RuntimeContext context,
                ModelRequestPreparer.Purpose purpose,
                ModelCallInput input,
                ChatUsage usage)
                throws Exception {
            String callId = prepare(context, purpose, input);
            middleware.onAgentEvent(agent, context, new ModelCallEndEvent(callId, usage));
            PromptCacheDiagnostic diagnostic = diagnostics.poll(5, TimeUnit.SECONDS);
            assertNotNull(diagnostic, "diagnostic callback did not arrive");
            return diagnostic;
        }

        private String prepare(
                RuntimeContext context,
                ModelRequestPreparer.Purpose purpose,
                ModelCallInput input) {
            String callId = "call-" + sequence++;
            middleware
                    .onPreparedModelCall(
                            agent, context, new PreparedModelCall(callId, purpose, input))
                    .block();
            return callId;
        }
    }

    private static final class MutableClock extends Clock {

        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        private void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
