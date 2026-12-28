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
package io.agentscope.harness.agent.context;

import static io.agentscope.core.middleware.ModelRequestPreparer.Purpose.REASONING;
import static io.agentscope.core.middleware.ModelRequestPreparer.Purpose.SUMMARY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ModelRequestPreparer.Purpose;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import io.agentscope.harness.agent.middleware.CompactionMiddleware;
import io.agentscope.harness.agent.middleware.ContextConventionsMiddleware;
import io.agentscope.harness.agent.middleware.WorkspaceContextMiddleware;
import io.agentscope.harness.agent.testing.HarnessQuiescence;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

/** Regression tests for cross-day temporal anchoring in Harness context compilation. */
@HarnessQuiescence
class CrossDayDateAnchorTest {

    private static final ZoneOffset UTC = ZoneOffset.UTC;
    private static final Clock D1_CLK = clk("2026-12-08T09:00:00Z");
    private static final Clock D2_CLK = clk("2026-12-12T10:00:00Z");
    private static final Clock D3_CLK = clk("2026-12-14T11:00:00Z");
    private static final String D1 = "<CONVERSATION_DATE>2026-12-08 (Tuesday)</CONVERSATION_DATE>";
    private static final String D2 = "<CONVERSATION_DATE>2026-12-12 (Saturday)</CONVERSATION_DATE>";
    private static final String D3 = "<CONVERSATION_DATE>2026-12-14 (Monday)</CONVERSATION_DATE>";
    private static final String PAD = " earlier conversation detail".repeat(40);
    private static final Model TEST_MODEL = stubModel(32_000, null);

    @Test
    void crossDayAnnotatesFirstRealUserPerDayAndSameDayIsNoOp() {
        Msg d1u1 = u("u1", "Check metrics", "2026-12-08 09:00:00.000");
        Msg d1a1 = a("a1", "Checked.", "2026-12-08 09:00:05.000");
        Msg d1u2 = u("u2", "Check latency", "2026-12-08 10:00:00.000");
        Msg d2u1 = u("u3", "Updates?", "2026-12-12 10:00:00.000");
        Msg d2u2 = u("u4", "Breakdown", "2026-12-12 10:05:00.000");
        List<Msg> hist = List.of(d1u1, d1a1, d1u2, d2u1, d2u2);
        AgentState state = AgentState.builder().context(hist).build();
        ModelCallInput out = prep(builder(), rc(state, D2_CLK), sys(hist), REASONING);

        assertEquals(hist.size() + 1, out.messages().size());
        assertTrue(txt(out, 1).contains(D1));
        assertFalse(txt(out, 3).contains("<CONVERSATION_DATE>"));
        assertTrue(txt(out, 4).contains(D2));
        assertFalse(txt(out, 4).toLowerCase().contains("current date"));
        assertFalse(txt(out, 5).contains("<CONVERSATION_DATE>"));
        assertEquals(hist, state.contextMutable());

        List<Msg> same = List.of(d2u1, a("a2", "Ok", "2026-12-12 10:01:00.000"), d2u2);
        ModelCallInput sameOut = prep(builder(), rc(same, D2_CLK), sys(same), REASONING);
        assertSame(d2u1, sameOut.messages().get(1));
        assertSame(d2u2, sameOut.messages().get(3));
        assertFalse(ConversationDateProjection.hasAnnotations(sameOut.messages()));
    }

    @Test
    void midTurnMidnightCrossingPreservesFrozenTurnDateAndCache() {
        Msg u1 = u("u1", "Report", "2026-12-08 23:59:00.000");
        Msg a1 = tc("a1", "c1", "fetch", "2026-12-08 23:59:05.000");
        Msg t1 = tr("t1", "c1", "fetch", "ready", "2026-12-09 00:01:00.000");
        RuntimeContext rc = rc(List.of(u1, a1, t1), clk("2026-12-08T23:59:00Z"));
        MessageDates.freezeTurnDate(rc);
        rc.put(Clock.class, clk("2026-12-09T00:01:00Z"));

        ModelCallInput g2 = prep(builder(), rc, sys(List.of(u1, a1, t1)), REASONING);
        assertFalse(ConversationDateProjection.hasAnnotations(g2.messages()));
        assertSame(u1, g2.messages().get(1));
        assertSame(t1, g2.messages().get(3));

        Msg d1u = u("d1", "Day 1", "2026-12-08 10:00:00.000");
        Msg d2u = u("d2", "Day 2 late", "2026-12-12 23:59:00.000");
        Msg d2a = tc("a2", "c2", "fetch", "2026-12-12 23:59:05.000");
        Msg d3t = tr("t2", "c2", "fetch", "ok", "2026-12-13 00:01:00.000");
        RuntimeContext rc2 = rc(List.of(d1u, d2u, d2a, d3t), clk("2026-12-12T23:59:00Z"));
        MessageDates.freezeTurnDate(rc2);
        ModelCallInput o2 = prep(builder(), rc2, sys(List.of(d1u, d2u, d2a, d3t)), REASONING);
        assertTrue(txt(o2, 2).contains(D2));
        assertSame(d3t, o2.messages().get(4));
    }

    @Test
    void skipsSyntheticUsersAndNullTimestampsDoNotResetDay() {
        Msg d1u1 = u("u1", "Day 1", "2026-12-08 09:00:00.000");
        String js =
                "{\"id\":\"u0\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"Old\"}]}";
        Msg nullTs = JsonUtils.getJsonCodec().fromJson(js, Msg.class);
        assertNull(nullTs.getTimestamp());
        Msg d1u2 = u("u2", "Day 1b", "2026-12-08 11:00:00.000");
        Msg snap =
                u("s1", "Snap", "2026-12-12 09:59:58.000")
                        .withMetadata(Map.of(Msg.METADATA_SYNTHETIC, true));
        Msg inbox =
                u("s2", "Bg", "2026-12-12 09:59:59.000").withMetadata(Map.of("synthetic", true));
        Msg d2u1 = u("u3", "Real Day 2", "2026-12-12 10:00:00.000");
        List<Msg> hist = List.of(d1u1, nullTs, d1u2, snap, inbox, d2u1);
        ModelCallInput out = prep(builder(), rc(hist, D2_CLK), sys(hist), REASONING);

        assertTrue(txt(out, 1).contains(D1));
        for (int i = 2; i <= 5; i++) assertFalse(txt(out, i).contains("<CONVERSATION_DATE>"));
        assertTrue(txt(out, 6).contains(D2));
    }

    @Test
    void crossDayHitlToolResumeEmptyContinuationAndNullTurnDate() {
        Msg d1u = u("u1", "Deploy", "2026-12-08 17:00:00.000");
        Msg d1a = tc("a1", "c1", "ask_user", "2026-12-08 17:00:02.000");
        Msg d2t1 = tr("t1", "c1", "ask_user", "Approved", "2026-12-12 09:30:00.000");
        Msg d2a2 = tc("a2", "c2", "deploy", "2026-12-12 09:30:05.000");
        Msg d2t2 = tr("t2", "c2", "deploy", "Deployed", "2026-12-12 09:30:10.000");
        List<Msg> hist = List.of(d1u, d1a, d2t1, d2a2, d2t2);
        RuntimeContext rc = rc(hist, D2_CLK);
        HarnessContextBuilder b = builder();
        ModelCallInput out = prep(b, rc, sys(hist), REASONING);

        assertEquals(MsgRole.TOOL, out.messages().get(out.messages().size() - 1).getRole());
        assertTrue(txt(out, 1).contains(D1));
        ToolResultBlock b1 = (ToolResultBlock) out.messages().get(3).getContent().get(0);
        assertEquals(D2, ((TextBlock) b1.getOutput().get(0)).getText());
        assertEquals("Approved", ((TextBlock) b1.getOutput().get(1)).getText());
        assertSame(d2t2, out.messages().get(5));
        assertEquals(1, ((ToolResultBlock) d2t1.getContent().get(0)).getOutput().size());
        assertIdempotent(b, rc, out);

        // Spec Bug C: null turnDate detects [User(Day 1), Assistant(Day 1), Tool(Day 2)].
        List<Msg> ntd =
                new ConversationDateProjection.Session(null, UTC).project(List.of(d1u, d1a, d2t1));
        assertTrue(ntd.get(0).getTextContent().contains(D1));
        ToolResultBlock bn = (ToolResultBlock) ntd.get(2).getContent().get(0);
        assertEquals(D2, ((TextBlock) bn.getOutput().get(0)).getText());

        // Empty continuation on Day 2 with only Day-1 history still dates Day-1 user turn.
        List<Msg> onlyD1 = List.of(d1u, a("a0", "Done", "2026-12-08 17:01:00.000"));
        assertTrue(txt(prep(b, rc(onlyD1, D2_CLK), sys(onlyD1), REASONING), 1).contains(D1));
    }

    @Test
    void idempotencyTightBudgetOmissionAndPurposeSummary() {
        List<ContextManifest> mf = new ArrayList<>();
        var pol = new ContextPolicy(0, 0, 0, ContextTokenEstimator.approximate(), mf::add);
        Msg d1u = u("u1", "Hello day one", "2026-12-08 09:00:00.000");
        Msg d2u = u("u2", "Follow up day two", "2026-12-12 10:00:00.000");
        RuntimeContext rc = rc(List.of(d1u, d2u), D2_CLK);
        HarnessContextBuilder b = new HarnessContextBuilder(pol, null, null);

        ModelCallInput first = prep(b, rc, sys(List.of(d1u, d2u)), REASONING);
        assertIdempotent(b, rc, first);
        assertEquals(mf.get(0).items(), mf.get(1).items());

        long raw = ContextTokenEstimator.approximate().estimate(in(List.of(d1u, d2u))).tokens();
        List<Msg> ann =
                new ConversationDateProjection.Session(LocalDate.of(2026, 12, 12), UTC)
                        .project(List.of(d1u, d2u));
        assertTrue(ContextTokenEstimator.approximate().estimate(in(ann)).tokens() > raw);
        List<ContextManifest> tm = new ArrayList<>();
        var tp = new ContextPolicy((int) raw, 0, 0, ContextTokenEstimator.approximate(), tm::add);
        ModelCallInput tight =
                prep(new HarnessContextBuilder(tp, null, null), rc, List.of(d1u, d2u), REASONING);
        assertFalse(ConversationDateProjection.hasAnnotations(tight.messages()));
        assertTrue(
                tm.get(0).transforms().contains("omitted_for_budget:harness:conversation-dates"));

        ModelCallInput multi = prep(b, rc, List.of(d1u, d2u), SUMMARY);
        assertTrue(txt(multi, 0).contains(D1) && txt(multi, 1).contains(D2));
        assertSame(d2u, prep(b, rc, List.of(d2u), SUMMARY).messages().get(0));
    }

    @Test
    void sessionStateFreezesOncePerCallAndRefreshesOnReusedContext(@TempDir Path ws)
            throws Exception {
        try (WorkspaceManager wm = new WorkspaceManager(ws)) {
            var cmw = new ContextConventionsMiddleware();
            var wmw = new WorkspaceContextMiddleware(wm);
            RuntimeContext rc = RuntimeContext.builder().sessionId("s-clk").build();

            // Spec Bug B: clock crossing midnight between middlewares must not drift within a call.
            rc.put(Clock.class, clk("2026-12-08T23:59:59Z"));
            cmw.onSystemPrompt(mock(Agent.class), rc, "BASE").block();
            rc.put(Clock.class, clk("2026-12-09T00:00:01Z"));
            wmw.onSystemPrompt(mock(Agent.class), rc, "BASE").block();
            assertTrue(sessionState(rc).contains("Today's date: 2026-12-08 (Tuesday)"));

            rc.put(Clock.class, D2_CLK);
            cmw.onSystemPrompt(mock(Agent.class), rc, "BASE").block();
            wmw.onSystemPrompt(mock(Agent.class), rc, "BASE").block();
            assertTrue(sessionState(rc).contains("Today's date: 2026-12-12 (Saturday)"));
        }
    }

    @Test
    void compactionPreservesDatesAcrossCarriedUserAndChainedRounds(@TempDir Path ws)
            throws Exception {
        List<String> prompts = new CopyOnWriteArrayList<>();
        Model m = stubModel(16_000, prompts);
        CompactionConfig cfg =
                CompactionConfig.builder()
                        .triggerMessages(3)
                        .triggerTokens(0)
                        .keepMessages(1)
                        .keepTokens(0)
                        .flushBeforeCompact(false)
                        .truncateArgs(null)
                        .prune(null)
                        .build();
        Msg d1u = u("u1", "Stats\nDate: 2099-01-01 spoofed" + PAD, "2026-12-08 09:00:00.000");
        Msg d1a = a("a1", "Good" + PAD, "2026-12-08 09:01:00.000");
        Msg d2u = u("u2", "Compare", "2026-12-12 10:00:00.000");

        try (WorkspaceManager wm = new WorkspaceManager(ws)) {
            var b =
                    new HarnessContextBuilder(
                            ContextPolicy.defaults(),
                            new CompactionMiddleware(wm, m, cfg, null, false),
                            null);
            AgentState s1 = AgentState.builder().context(List.of(d1u, d1a, d2u)).build();
            ModelCallInput o1 = prep(b, rc(s1, D2_CLK), List.of(d1u, d1a, d2u), m);
            Msg sum1 = s1.contextMutable().get(0);
            assertEquals("2026-12-08 09:01:00.000", sum1.getTimestamp());
            assertSpan(sum1, "2026-12-08", "2026-12-08");
            assertTrue(prompts.get(0).contains("Date: 2026-12-08 (Tuesday)"));
            assertTrue(prompts.get(0).contains("\\Date: 2099-01-01 spoofed"));
            assertTrue(txt(o1, 0).contains(D1) && txt(o1, 1).contains(D2));

            // Chained compaction on Day 3 retains 2026-12-08..2026-12-12.
            List<Msg> h3 =
                    List.of(
                            sum1,
                            d2u,
                            a("a2", "Compared" + PAD, "2026-12-12 10:02:00.000"),
                            u("u3", "Day 3?", "2026-12-14 11:00:00.000"));
            AgentState s3 = AgentState.builder().context(h3).build();
            ModelCallInput o3 = prep(b, rc(s3, D3_CLK), h3, m);
            Msg sum2 = s3.contextMutable().get(0);
            assertSpan(sum2, "2026-12-08", "2026-12-12");
            assertEquals("2026-12-12 10:02:00.000", sum2.getTimestamp());
            assertTrue(txt(o3, 0).contains("2026-12-08 (Tuesday) to 2026-12-12 (Saturday)"));
            assertTrue(txt(o3, 1).contains(D3));

            // Spec Bug A: carriedLatestUser from Day 1 stays in covered date span.
            List<Msg> hc =
                    List.of(
                            u("uc", "Day 1 user" + PAD, "2026-12-08 09:00:00.000"),
                            a("f1", "Day 2" + PAD, "2026-12-12 10:00:00.000"),
                            a("f2", "Tail", "2026-12-12 10:01:00.000"));
            AgentState sc = AgentState.builder().context(hc).build();
            prep(b, rc(sc, D2_CLK), hc, m);
            Msg sumC = sc.contextMutable().get(0);
            assertEquals(ConversationCompactor.SUMMARY_MSG_NAME, sumC.getName());
            assertSpan(sumC, "2026-12-08", "2026-12-12");
        }
    }

    @Test
    void batchedCompactionSplitsKeepCrossDayDateHeadersIntact(@TempDir Path ws) throws Exception {
        List<String> prompts = new CopyOnWriteArrayList<>();
        Model small = stubModel(10_000, prompts);
        CompactionConfig cfg =
                CompactionConfig.builder()
                        .triggerMessages(2)
                        .triggerTokens(0)
                        .keepMessages(1)
                        .keepTokens(0)
                        .flushBeforeCompact(false)
                        .truncateArgs(null)
                        .prune(null)
                        .build();
        String chunk = "detail ".repeat(1_200);
        try (WorkspaceManager wm = new WorkspaceManager(ws)) {
            var b =
                    new HarnessContextBuilder(
                            ContextPolicy.defaults(),
                            new CompactionMiddleware(wm, small, cfg, null, false),
                            null);
            // Multi-message split: parts[2] shares Day 1 without its own header and must inherit
            // Date: 2026-12-08 (Tuesday) from the first half.
            List<Msg> multi =
                    List.of(
                            u("m1", "D1a " + chunk, "2026-12-08 09:00:00.000"),
                            a("m2", "D1b " + chunk, "2026-12-08 09:05:00.000"),
                            u("m3", "D1c " + chunk, "2026-12-08 09:10:00.000"),
                            a("m4", "D2a " + chunk, "2026-12-12 10:00:00.000"),
                            u("m5", "tail", "2026-12-12 10:05:00.000"));
            AgentState sMulti = AgentState.builder().context(multi).build();
            prep(b, rc(sMulti, D2_CLK), multi, small);
            assertTrue(
                    prompts.size() >= 2, "expected batched summary calls, got " + prompts.size());
            assertTrue(
                    prompts.stream()
                            .noneMatch(p -> p.matches("(?s).*Date: [^\\n]+\\s*</messages>.*")));
            assertTrue(
                    prompts.stream()
                            .anyMatch(p -> p.contains("Date: 2026-12-08 (Tuesday)\n\nHuman: D1c ")),
                    "second half should inherit Day 1 Date header");

            // Single oversized dated message split: both halves keep Date header and Human label.
            prompts.clear();
            List<Msg> single =
                    List.of(
                            u("sd1", "huge " + "alpha ".repeat(4_000), "2026-12-08 09:00:00.000"),
                            u("sd2", "tail day2", "2026-12-12 10:00:00.000"));
            AgentState sSingle = AgentState.builder().context(single).build();
            prep(b, rc(sSingle, D2_CLK), single, small);
            assertEquals(2, prompts.size());
            assertTrue(prompts.get(0).contains("Date: 2026-12-08 (Tuesday)\n\nHuman: huge "));
            assertTrue(
                    prompts.get(1).contains("Date: 2026-12-08 (Tuesday)\n\nHuman: [continued] "));
        }
    }

    @Test
    void harnessAgentDay2ToolLoopEndsOnToolWithStablePrefix(@TempDir Path ws) throws Exception {
        Files.createDirectories(ws);
        Toolkit tk = new Toolkit();
        tk.registerTool(new EchoTool());
        List<List<Msg>> reqs = new CopyOnWriteArrayList<>();
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("cross-day")
                        .sysPrompt("Compare data.")
                        .model(scripted(reqs))
                        .toolkit(tk)
                        .workspace(ws)
                        .abstractFilesystem(new LocalFilesystem(ws))
                        .journalEnabled(false)
                        .stateStore(new InMemoryAgentStateStore())
                        .disableMemoryHooks()
                        .disableSubagents()
                        .disableCompaction()
                        .build()) {
            RuntimeContext rc = RuntimeContext.builder().sessionId("loop").build();
            rc.put(Clock.class, D1_CLK);
            agent.call(u("t1", "Stats", "2026-12-08 09:00:00.000"), rc)
                    .block(Duration.ofSeconds(20));
            rc.put(Clock.class, D2_CLK);
            agent.call(u("t2", "Latest", "2026-12-12 10:00:00.000"), rc)
                    .block(Duration.ofSeconds(20));
        }

        assertEquals(3, reqs.size());
        List<Msg> d1r = reqs.get(0), g1 = reqs.get(1), g2 = reqs.get(2);
        assertTrue(d1r.get(0).getTextContent().contains("Today's date: 2026-12-08 (Tuesday)"));
        assertFalse(ConversationDateProjection.hasAnnotations(d1r));
        assertTrue(g1.get(0).getTextContent().contains("Today's date: 2026-12-12 (Saturday)"));
        assertTrue(g1.stream().anyMatch(m -> m.getTextContent().contains(D1)));
        assertTrue(g1.stream().anyMatch(m -> m.getTextContent().contains(D2)));
        assertEquals(MsgRole.TOOL, g2.get(g2.size() - 1).getRole());
        assertEquals(
                g1.stream().map(Msg::getContent).toList(),
                g2.subList(0, g1.size()).stream().map(Msg::getContent).toList());
    }

    static final class EchoTool {
        @Tool(name = "fetch_daily_stats", description = "Fetch daily stats")
        public String fetch(@ToolParam(name = "day", description = "Day") String day) {
            return "stats:" + day;
        }
    }

    private static HarnessContextBuilder builder() {
        return new HarnessContextBuilder(ContextPolicy.defaults(), null, null);
    }

    private static ModelCallInput prep(
            HarnessContextBuilder b, RuntimeContext rc, List<Msg> m, Purpose p) {
        ModelCallInput out = b.prepare(mock(Agent.class), rc, in(m), "c", p).block();
        assertNotNull(out);
        return out;
    }

    private static ModelCallInput prep(
            HarnessContextBuilder b, RuntimeContext rc, List<Msg> m, Model model) {
        ModelCallInput out =
                b.prepare(
                                mock(Agent.class),
                                rc,
                                new ModelCallInput(m, List.of(), null, model),
                                "c",
                                REASONING)
                        .block();
        assertNotNull(out);
        return out;
    }

    private static void assertIdempotent(
            HarnessContextBuilder b, RuntimeContext rc, ModelCallInput first) {
        ModelCallInput sec = b.prepare(mock(Agent.class), rc, first, "idem", REASONING).block();
        assertNotNull(sec);
        List<Msg> x = first.messages(), y = sec.messages();
        assertEquals(x.stream().map(Msg::getId).toList(), y.stream().map(Msg::getId).toList());
        assertEquals(x.stream().map(Msg::getRole).toList(), y.stream().map(Msg::getRole).toList());
        assertEquals(
                x.stream().map(Msg::getContent).toList(), y.stream().map(Msg::getContent).toList());
        assertEquals(
                x.stream().map(Msg::getMetadata).toList(),
                y.stream().map(Msg::getMetadata).toList());
    }

    private static void assertSpan(Msg summary, String start, String end) {
        assertEquals(start, summary.getMetadata().get(MessageDates.METADATA_COVERED_DATE_START));
        assertEquals(end, summary.getMetadata().get(MessageDates.METADATA_COVERED_DATE_END));
    }

    private static String txt(ModelCallInput in, int i) {
        return in.messages().get(i).getTextContent();
    }

    private static String sessionState(RuntimeContext rc) {
        return rc.get(WorkspaceContextMaterials.class).items().stream()
                .filter(i -> HarnessContextBuilder.SESSION_STATE_SOURCE_ID.equals(i.sourceId()))
                .findFirst()
                .orElseThrow()
                .content();
    }

    private static Clock clk(String iso) {
        return Clock.fixed(Instant.parse(iso), UTC);
    }

    private static RuntimeContext rc(List<Msg> h, Clock c) {
        return rc(AgentState.builder().context(h).build(), c);
    }

    private static RuntimeContext rc(AgentState s, Clock c) {
        RuntimeContext rc = RuntimeContext.builder().sessionId("s").agentState(s).build();
        rc.put(Clock.class, c);
        return rc;
    }

    private static List<Msg> sys(List<Msg> h) {
        List<Msg> all = new ArrayList<>(h.size() + 1);
        all.add(Msg.builder().role(MsgRole.SYSTEM).textContent("System prompt").build());
        all.addAll(h);
        return all;
    }

    private static ModelCallInput in(List<Msg> m) {
        return new ModelCallInput(m, List.of(), null, TEST_MODEL);
    }

    private static Msg u(String id, String text, String ts) {
        return Msg.builder().id(id).role(MsgRole.USER).textContent(text).timestamp(ts).build();
    }

    private static Msg a(String id, String text, String ts) {
        return Msg.builder().id(id).role(MsgRole.ASSISTANT).textContent(text).timestamp(ts).build();
    }

    private static Msg tc(String id, String cid, String name, String ts) {
        ToolUseBlock b = ToolUseBlock.builder().id(cid).name(name).input(Map.of()).build();
        return Msg.builder().id(id).role(MsgRole.ASSISTANT).content(b).timestamp(ts).build();
    }

    private static Msg tr(String id, String cid, String name, String out, String ts) {
        ToolResultBlock b = ToolResultBlock.of(cid, name, TextBlock.builder().text(out).build());
        return Msg.builder().id(id).role(MsgRole.TOOL).content(b).timestamp(ts).build();
    }

    private static Model stubModel(int win, List<String> prompts) {
        return new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> m, List<ToolSchema> t, GenerateOptions o) {
                if (prompts == null) return Flux.empty();
                prompts.add(m.get(0).getTextContent());
                List<ContentBlock> c = List.of(TextBlock.builder().text("Summary.").build());
                return Flux.just(ChatResponse.builder().content(c).build());
            }

            @Override
            public String getModelName() {
                return "test-model";
            }

            @Override
            public int getContextWindowSize() {
                return win;
            }
        };
    }

    private static Model scripted(List<List<Msg>> reqs) {
        return new Model() {
            @Override
            public String getModelName() {
                return "scripted-model";
            }

            @Override
            public Flux<ChatResponse> stream(List<Msg> m, List<ToolSchema> t, GenerateOptions o) {
                int idx = reqs.size();
                reqs.add(List.copyOf(m));
                if (idx == 1) {
                    Map<String, Object> args = Map.of("day", "2026-12-12");
                    String raw = JsonUtils.getJsonCodec().toJson(args);
                    ToolUseBlock b =
                            ToolUseBlock.builder()
                                    .id("c")
                                    .name("fetch_daily_stats")
                                    .input(args)
                                    .content(raw)
                                    .build();
                    return Flux.just(
                            new ChatResponse("r1", List.of(b), null, Map.of(), "tool_use"));
                }
                return Flux.just(
                        new ChatResponse(
                                "r" + idx,
                                List.of(TextBlock.builder().text("done").build()),
                                null,
                                Map.of(),
                                "stop"));
            }
        };
    }
}
