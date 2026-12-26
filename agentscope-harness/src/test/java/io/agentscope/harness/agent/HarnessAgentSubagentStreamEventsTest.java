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
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentEventType;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequireExternalExecutionEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.testing.HarnessQuiescence;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Verifies that synchronous local subagent invocations forward child {@link AgentEvent}s into the
 * parent's {@link HarnessAgent#streamEvents} pipeline, tagged with a non-null
 * {@link AgentEvent#getSource() source} path containing the child's agent ID.
 *
 * <p>Mirrors {@link HarnessAgentSubagentStreamTest} but exercises the {@code streamEvents()}
 * ({@code Flux<AgentEvent>}) path instead of the deprecated {@code stream()} ({@code Flux<Event>})
 * path.
 *
 * <p>Every agent in this class runs on an ephemeral {@link InMemoryThreadJournalStore}. The tests
 * assert the {@code source} of forwarded child events, not journal persistence, and the default
 * workspace journal is SQLite on Windows: the class took a median 11.04s there (p90 28.37s)
 * against 0.70s on ubuntu between 2026-12-02 and 2026-12-08. In #3570 (2026-12-04, windows-latest)
 * {@code streamEvents_childEventsForwardedWithSource_underAsyncToolMiddleware} took 129.1s and
 * carried AGENT_START but no AGENT_END, which is what {@code AsyncToolMiddleware} produces once the
 * 30s {@code asyncToolTimeout} has passed.
 */
@HarnessQuiescence
class HarnessAgentSubagentStreamEventsTest {

    @TempDir Path workspace;
    @TempDir Path stateHome;

    private String previousStateHome;
    private HarnessAgent parent;

    @BeforeEach
    void overrideStateHome() {
        previousStateHome = System.getProperty("agentscope.state.home");
        System.setProperty("agentscope.state.home", stateHome.toString());
    }

    @AfterEach
    void tearDown() {
        try {
            if (parent != null) {
                parent.close();
            }
        } finally {
            if (previousStateHome != null) {
                System.setProperty("agentscope.state.home", previousStateHome);
            } else {
                System.clearProperty("agentscope.state.home");
            }
        }
    }

    // -----------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------

    private static ChatResponse stopChunk(String id, String text) {
        return new ChatResponse(
                id, List.of(TextBlock.builder().text(text).build()), null, Map.of(), "stop");
    }

    private static ChatResponse toolCallChunk(String id, String toolName, Map<String, Object> in) {
        String contentJson = io.agentscope.core.util.JsonUtils.getJsonCodec().toJson(in);
        ToolUseBlock tc =
                ToolUseBlock.builder()
                        .id("tc-" + id)
                        .name(toolName)
                        .input(in)
                        .content(contentJson)
                        .build();
        return new ChatResponse(id, List.of(tc), null, Map.of(), "tool_use");
    }

    private void writeSubagentSpec(String childId, String description, String body)
            throws Exception {
        Files.createDirectories(workspace.resolve("subagents"));
        Files.writeString(
                workspace.resolve("subagents/" + childId + ".md"),
                "---\ndescription: " + description + "\n---\n" + body + "\n");
    }

    // -----------------------------------------------------------------
    // 1. streamEvents() — child AgentEvents forwarded with source tag
    // -----------------------------------------------------------------

    @Test
    void streamEvents_childEventsForwardedWithSource() throws Exception {
        String childId = "researcher";
        writeSubagentSpec(childId, "Research specialist", "You are a researcher.");

        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub");
        when(model.stream(anyList(), any(), any()))
                .thenReturn(
                        Flux.just(
                                toolCallChunk(
                                        "p1",
                                        "agent_spawn",
                                        Map.of(
                                                "agent_id",
                                                childId,
                                                "task",
                                                "research X",
                                                "reusable",
                                                true,
                                                "timeout_seconds",
                                                60))))
                .thenReturn(
                        Flux.just(
                                new ChatResponse(
                                        "c1",
                                        List.of(TextBlock.builder().text("researching…").build()),
                                        null,
                                        Map.of(),
                                        null),
                                stopChunk("c1", "research complete")))
                .thenReturn(Flux.just(stopChunk("p2", "summary done")));

        parent =
                HarnessAgent.builder()
                        .name("parent")
                        .model(model)
                        .workspace(workspace)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build();

        RuntimeContext ctx = RuntimeContext.builder().sessionId("sess-stream-events").build();

        List<AgentEvent> events =
                parent.streamEvents(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("start")
                                                .build()),
                                ctx)
                        .collectList()
                        .block();

        assertNotNull(events);
        assertFalse(events.isEmpty());

        // Child events: source != null, contains childId
        List<AgentEvent> childEvents =
                events.stream().filter(e -> e.getSource() != null).collect(Collectors.toList());
        assertFalse(
                childEvents.isEmpty(),
                "expected child events with source tag; got types: "
                        + events.stream()
                                .map(e -> e.getType() + "(src=" + e.getSource() + ")")
                                .collect(Collectors.joining(", ")));

        for (AgentEvent childEvent : childEvents) {
            assertTrue(
                    childEvent.getSource().contains(childId),
                    "source should contain childId; got: " + childEvent.getSource());
        }

        // The final segment is the spawned instance's own session id. Two spawns of the same
        // subagent type therefore receive distinct source paths in one parent session.
        AgentStartEvent childStart =
                childEvents.stream()
                        .filter(e -> e instanceof AgentStartEvent)
                        .map(e -> (AgentStartEvent) e)
                        .findFirst()
                        .orElseThrow();
        assertEquals(
                "sess-stream-events/" + childId + "/" + childStart.getSessionId(),
                childStart.getSource(),
                "source should identify the child instance");

        // Parent events: source == null
        assertTrue(
                events.stream().anyMatch(e -> e.getSource() == null),
                "expected at least one parent event with source == null");
    }

    // -----------------------------------------------------------------
    // 1a. Two spawned instances of the same subagent type must keep
    // distinct source paths inside one parent session.
    // -----------------------------------------------------------------

    @Test
    void streamEvents_sameTypeSubagentInstancesGetDistinctSources() throws Exception {
        String childId = "researcher";
        writeSubagentSpec(childId, "Research specialist", "You are a researcher.");

        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub");
        when(model.stream(anyList(), any(), any()))
                .thenReturn(
                        Flux.just(
                                toolCallChunk(
                                        "p1",
                                        "agent_spawn",
                                        Map.of(
                                                "agent_id",
                                                childId,
                                                "task",
                                                "research first",
                                                "reusable",
                                                true,
                                                "timeout_seconds",
                                                60))))
                .thenReturn(Flux.just(stopChunk("c1", "first complete")))
                .thenReturn(Flux.just(stopChunk("p1", "first turn complete")))
                .thenReturn(
                        Flux.just(
                                toolCallChunk(
                                        "p2",
                                        "agent_spawn",
                                        Map.of(
                                                "agent_id",
                                                childId,
                                                "task",
                                                "research second",
                                                "reusable",
                                                true,
                                                "timeout_seconds",
                                                60))))
                .thenReturn(Flux.just(stopChunk("c2", "second complete")))
                .thenReturn(Flux.just(stopChunk("p3", "both complete")));

        parent =
                HarnessAgent.builder()
                        .name("parent")
                        .model(model)
                        .workspace(workspace)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build();

        RuntimeContext ctx = RuntimeContext.builder().sessionId("sess-multi-instance").build();
        List<AgentEvent> firstTurn =
                parent.streamEvents(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("start")
                                                .build()),
                                ctx)
                        .collectList()
                        .block();
        List<AgentEvent> secondTurn =
                parent.streamEvents(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("continue")
                                                .build()),
                                RuntimeContext.builder().sessionId(ctx.getSessionId()).build())
                        .collectList()
                        .block();

        List<AgentEvent> events = new ArrayList<>(firstTurn);
        events.addAll(secondTurn);

        assertNotNull(events);
        List<AgentStartEvent> childStarts =
                events.stream()
                        .filter(e -> e instanceof AgentStartEvent && e.getSource() != null)
                        .map(e -> (AgentStartEvent) e)
                        .collect(Collectors.toList());

        assertEquals(2, childStarts.size(), "expected two child starts");
        assertEquals(
                2,
                childStarts.stream().map(AgentStartEvent::getSessionId).distinct().count(),
                "same-type child instances must use distinct session ids");
        assertEquals(
                2,
                childStarts.stream().map(AgentStartEvent::getSource).distinct().count(),
                "same-type child instances must use distinct source paths");
        for (AgentStartEvent start : childStarts) {
            assertTrue(
                    start.getSource().startsWith("sess-multi-instance/" + childId + "/"),
                    "source should use the parent session and child type: " + start.getSource());
        }
    }

    // -----------------------------------------------------------------
    // 1b. streamEvents() under AsyncToolMiddleware — child events still
    //     forwarded with source tag (regression for the bare-subscribe
    //     context break in AsyncToolMiddleware.onActing).
    //
    // AsyncToolMiddleware wraps the acting phase with Flux.create +
    // next.apply(input).subscribe(...). The bare subscribe detaches the
    // Reactor Context, so runToolBatch's deferContextual captures an empty
    // context — AgentEventEmitter.CONTEXT_KEY (set by buildAgentStream) is
    // lost. Without the emitter-recovery in executeToolCalls' contextWrite,
    // AgentSpawnTool#execLocalSync would fall through to the non-streaming
    // path (Path 3) and child AgentEvents would never reach the parent's
    // streamEvents() stream.
    // -----------------------------------------------------------------

    @Test
    void streamEvents_childEventsForwardedWithSource_underAsyncToolMiddleware() throws Exception {
        String childId = "researcher";
        writeSubagentSpec(childId, "Research specialist", "You are a researcher.");

        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub");
        when(model.stream(anyList(), any(), any()))
                .thenReturn(
                        Flux.just(
                                toolCallChunk(
                                        "p1",
                                        "agent_spawn",
                                        Map.of(
                                                "agent_id",
                                                childId,
                                                "task",
                                                "research X",
                                                "reusable",
                                                true,
                                                "timeout_seconds",
                                                60))))
                .thenReturn(
                        Flux.just(
                                new ChatResponse(
                                        "c1",
                                        List.of(TextBlock.builder().text("researching…").build()),
                                        null,
                                        Map.of(),
                                        null),
                                stopChunk("c1", "research complete")))
                .thenReturn(Flux.just(stopChunk("p2", "summary done")));

        // Registering AsyncToolMiddleware (messageBus + asyncToolTimeout) is
        // what triggers the bug: its bare next.apply(input).subscribe(...)
        // detaches the Reactor Context during the acting phase.
        parent =
                HarnessAgent.builder()
                        .name("parent")
                        .model(model)
                        .workspace(workspace)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .asyncToolTimeout(Duration.ofSeconds(30))
                        .build();

        RuntimeContext ctx = RuntimeContext.builder().sessionId("sess-async-stream-events").build();

        List<AgentEvent> events =
                parent.streamEvents(
                                List.of(
                                        Msg.builder()
                                                .role(MsgRole.USER)
                                                .textContent("start")
                                                .build()),
                                ctx)
                        .collectList()
                        .block();

        assertNotNull(events);
        assertFalse(events.isEmpty());

        // Child events: source != null, contains childId. Without the fix
        // these would be empty — the emitter is lost in the acting context.
        List<AgentEvent> childEvents =
                events.stream().filter(e -> e.getSource() != null).collect(Collectors.toList());
        assertFalse(
                childEvents.isEmpty(),
                "expected child events with source tag under AsyncToolMiddleware; got types: "
                        + events.stream()
                                .map(e -> e.getType() + "(src=" + e.getSource() + ")")
                                .collect(Collectors.joining(", ")));

        for (AgentEvent childEvent : childEvents) {
            assertTrue(
                    childEvent.getSource().contains(childId),
                    "source should contain childId; got: " + childEvent.getSource());
        }

        // Child AGENT_START / AGENT_END bookends present with source
        assertTrue(
                childEvents.stream().anyMatch(e -> e.getType() == AgentEventType.AGENT_START),
                "expected child AGENT_START with source under AsyncToolMiddleware");
        assertTrue(
                childEvents.stream().anyMatch(e -> e.getType() == AgentEventType.AGENT_END),
                "expected child AGENT_END with source under AsyncToolMiddleware");

        // Parent bookends: source == null
        assertEquals(AgentEventType.AGENT_START, events.get(0).getType());
        assertNull(events.get(0).getSource(), "first event should be parent AGENT_START");
        assertEquals(AgentEventType.AGENT_END, events.get(events.size() - 1).getType());
        assertNull(
                events.get(events.size() - 1).getSource(), "last event should be parent AGENT_END");
    }

    // -----------------------------------------------------------------
    // 2. Child AGENT_START / AGENT_END bookends present with source
    // -----------------------------------------------------------------

    @Test
    void streamEvents_childAgentStartAndEndEmittedWithSource() throws Exception {
        String childId = "formatter";
        writeSubagentSpec(childId, "Text formatter", "Format everything.");

        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub");
        when(model.stream(anyList(), any(), any()))
                .thenReturn(
                        Flux.just(
                                toolCallChunk(
                                        "p1",
                                        "agent_spawn",
                                        Map.of(
                                                "agent_id",
                                                childId,
                                                "task",
                                                "format data",
                                                "reusable",
                                                true,
                                                "timeout_seconds",
                                                60))))
                .thenReturn(Flux.just(stopChunk("c1", "formatted")))
                .thenReturn(Flux.just(stopChunk("p2", "all done")));

        parent =
                HarnessAgent.builder()
                        .name("parent")
                        .model(model)
                        .workspace(workspace)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build();

        List<AgentEvent> events =
                parent.streamEvents(
                                List.of(Msg.builder().role(MsgRole.USER).textContent("go").build()),
                                RuntimeContext.builder().sessionId("sess-bookends").build())
                        .collectList()
                        .block();

        assertNotNull(events);

        // Child AGENT_START with source
        List<AgentEvent> childStarts =
                events.stream()
                        .filter(
                                e ->
                                        e.getType() == AgentEventType.AGENT_START
                                                && e.getSource() != null)
                        .collect(Collectors.toList());
        assertFalse(childStarts.isEmpty(), "expected child AGENT_START with source");
        assertTrue(childStarts.get(0).getSource().contains(childId));

        // Child AGENT_END with source
        List<AgentEvent> childEnds =
                events.stream()
                        .filter(
                                e ->
                                        e.getType() == AgentEventType.AGENT_END
                                                && e.getSource() != null)
                        .collect(Collectors.toList());
        assertFalse(childEnds.isEmpty(), "expected child AGENT_END with source");
        assertTrue(childEnds.get(0).getSource().contains(childId));
    }

    // -----------------------------------------------------------------
    // 3. Event ordering: parent AGENT_START → child events → parent AGENT_END
    // -----------------------------------------------------------------

    @Test
    void streamEvents_eventOrdering_childBetweenParentStartAndEnd() throws Exception {
        String childId = "analyst";
        writeSubagentSpec(childId, "Data analyst", "You are an analyst.");

        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub");
        when(model.stream(anyList(), any(), any()))
                .thenReturn(
                        Flux.just(
                                toolCallChunk(
                                        "p1",
                                        "agent_spawn",
                                        Map.of(
                                                "agent_id",
                                                childId,
                                                "task",
                                                "analyse data",
                                                "reusable",
                                                true,
                                                "timeout_seconds",
                                                60))))
                .thenReturn(Flux.just(stopChunk("c1", "analysis complete")))
                .thenReturn(Flux.just(stopChunk("p2", "result obtained")));

        parent =
                HarnessAgent.builder()
                        .name("parent")
                        .model(model)
                        .workspace(workspace)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build();

        List<AgentEvent> events =
                parent.streamEvents(
                                List.of(Msg.builder().role(MsgRole.USER).textContent("go").build()),
                                RuntimeContext.builder().sessionId("sess-order").build())
                        .collectList()
                        .block();

        assertNotNull(events);

        // First event should be parent AGENT_START (source == null)
        assertEquals(AgentEventType.AGENT_START, events.get(0).getType());
        assertNull(events.get(0).getSource(), "first event should be parent AGENT_START");

        // Last event should be parent AGENT_END (source == null)
        AgentEvent lastEvent = events.get(events.size() - 1);
        assertEquals(AgentEventType.AGENT_END, lastEvent.getType());
        assertNull(lastEvent.getSource(), "last event should be parent AGENT_END");

        // Child events should appear between first and last
        int firstChildIdx =
                events.stream()
                        .filter(e -> e.getSource() != null)
                        .mapToInt(events::indexOf)
                        .min()
                        .orElse(-1);
        assertTrue(firstChildIdx > 0, "child events should appear after parent AGENT_START");
        assertTrue(
                firstChildIdx < events.size() - 1,
                "child events should appear before parent AGENT_END");

        int childEndIdx =
                events.stream()
                        .filter(
                                e ->
                                        e.getType() == AgentEventType.AGENT_END
                                                && e.getSource() != null)
                        .mapToInt(events::indexOf)
                        .findFirst()
                        .orElse(-1);
        assertTrue(childEndIdx > firstChildIdx, "child AGENT_END should follow child events");
        assertTrue(
                childEndIdx < events.size() - 1,
                "child AGENT_END should appear before parent AGENT_END");
    }

    // -----------------------------------------------------------------
    // 4. Parent-only events have source == null
    // -----------------------------------------------------------------

    @Test
    void streamEvents_parentEventsHaveNullSource() throws Exception {
        String childId = "helper";
        writeSubagentSpec(childId, "Helper", "You are a helper.");

        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub");
        when(model.stream(anyList(), any(), any()))
                .thenReturn(
                        Flux.just(
                                toolCallChunk(
                                        "p1",
                                        "agent_spawn",
                                        Map.of(
                                                "agent_id",
                                                childId,
                                                "task",
                                                "help with X",
                                                "reusable",
                                                true,
                                                "timeout_seconds",
                                                60))))
                .thenReturn(Flux.just(stopChunk("c1", "helped")))
                .thenReturn(Flux.just(stopChunk("p2", "done")));

        parent =
                HarnessAgent.builder()
                        .name("parent")
                        .model(model)
                        .workspace(workspace)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .build();

        List<AgentEvent> events =
                parent.streamEvents(
                                List.of(Msg.builder().role(MsgRole.USER).textContent("go").build()),
                                RuntimeContext.builder().sessionId("sess-null-source").build())
                        .collectList()
                        .block();

        assertNotNull(events);

        List<AgentEvent> parentEvents =
                events.stream().filter(e -> e.getSource() == null).collect(Collectors.toList());
        assertFalse(parentEvents.isEmpty());

        // Parent AGENT_START and AGENT_END should both have null source
        assertTrue(
                parentEvents.stream().anyMatch(e -> e.getType() == AgentEventType.AGENT_START),
                "parent AGENT_START should have null source");
        assertTrue(
                parentEvents.stream().anyMatch(e -> e.getType() == AgentEventType.AGENT_END),
                "parent AGENT_END should have null source");
    }

    @ParameterizedTest
    @CsvSource({"true,false", "false,true"})
    void resumeChildPermission(boolean approve, boolean reusable) {
        AskingTool tool = new AskingTool();
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub");
        when(model.stream(anyList(), any(), any()))
                .thenReturn(
                        Flux.just(
                                toolCallChunk(
                                        "spawn",
                                        "agent_spawn",
                                        Map.of(
                                                "agent_id",
                                                "worker",
                                                "task",
                                                "run",
                                                "reusable",
                                                reusable))))
                .thenReturn(
                        Flux.just(
                                toolCallChunk(
                                        "child", "approval_test_tool", Map.of("query", "test"))))
                .thenReturn(Flux.just(stopChunk("child-answer", "child done")))
                .thenReturn(Flux.just(stopChunk("answer", "parent done")));
        AtomicInteger created = new AtomicInteger();
        parent =
                HarnessAgent.builder()
                        .name("parent")
                        .workspace(workspace)
                        .model(model)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .subagentFactory(
                                "worker",
                                "runs tools",
                                rc -> {
                                    created.incrementAndGet();
                                    return ReActAgent.builder()
                                            .name("worker")
                                            .model(model)
                                            .toolkit(toolkit)
                                            .build();
                                })
                        .build();
        RuntimeContext ctx = RuntimeContext.builder().userId("user").sessionId("session").build();
        Msg start = Msg.builder().role(MsgRole.USER).textContent("start").build();
        ToolUseBlock pending;
        if (approve) {
            List<AgentEvent> events =
                    parent.streamEvents(List.of(start), ctx)
                            .collectList()
                            .block(Duration.ofSeconds(15));
            RequireUserConfirmEvent ask =
                    events.stream()
                            .filter(RequireUserConfirmEvent.class::isInstance)
                            .map(RequireUserConfirmEvent.class::cast)
                            .findFirst()
                            .orElseThrow();
            assertTrue(ask.getSource().contains("worker"));
            pending = ask.getToolCalls().get(0);
            assertFalse(
                    events.stream()
                            .anyMatch(
                                    e ->
                                            e instanceof ToolResultEndEvent end
                                                            && end.getToolCallId()
                                                                    .equals("tc-spawn")
                                                    || e instanceof RequireExternalExecutionEvent));
        } else {
            Msg paused = parent.call(start, ctx).block(Duration.ofSeconds(15));
            assertEquals(GenerateReason.PERMISSION_ASKING, paused.getGenerateReason());
            pending = paused.getContentBlocks(ToolUseBlock.class).get(0);
        }
        assertEquals("tc-child", pending.getId());
        assertEquals(0, tool.calls.get());
        Msg unrelated =
                confirmation(true, new ToolUseBlock("wrong", "approval_test_tool", Map.of()));
        assertThrows(
                IllegalStateException.class,
                () -> parent.call(unrelated, ctx).block(Duration.ofSeconds(15)));
        assertEquals(0, tool.calls.get());
        Msg confirm = confirmation(approve, pending);
        RuntimeContext next = RuntimeContext.builder().userId("user").sessionId("session").build();
        if (approve) {
            List<AgentEvent> resumed =
                    parent.streamEvents(List.of(confirm), next)
                            .collectList()
                            .block(Duration.ofSeconds(15));
            assertEquals(
                    1,
                    resumed.stream()
                            .filter(
                                    e ->
                                            e instanceof ToolResultEndEvent end
                                                    && end.getToolCallId().equals("tc-spawn")
                                                    && end.getState() == ToolResultState.SUCCESS)
                            .count());
        } else {
            Msg answer = parent.call(confirm, next).block(Duration.ofSeconds(15));
            assertEquals("parent done", answer.getTextContent());
        }
        assertEquals(approve ? 1 : 0, tool.calls.get());
        assertEquals(1, created.get());
    }

    private static Msg confirmation(boolean approve, ToolUseBlock pending) {
        return Msg.builder()
                .role(MsgRole.USER)
                .textContent("")
                .metadata(
                        Map.of(
                                Msg.METADATA_CONFIRM_RESULTS,
                                List.of(new ConfirmResult(approve, pending))))
                .build();
    }

    private static final class AskingTool extends ToolBase {
        private final AtomicInteger calls = new AtomicInteger();

        AskingTool() {
            super(
                    "approval_test_tool",
                    "requires approval",
                    Map.of(
                            "type",
                            "object",
                            "properties",
                            Map.of("query", Map.of("type", "string"))),
                    false,
                    true,
                    false,
                    null,
                    false,
                    false);
        }

        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> input, PermissionContextState context) {
            return Mono.just(PermissionDecision.ask("approve this tool"));
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            calls.incrementAndGet();
            return Mono.just(ToolResultBlock.text("executed:" + param.getInput().get("query")));
        }
    }
}
