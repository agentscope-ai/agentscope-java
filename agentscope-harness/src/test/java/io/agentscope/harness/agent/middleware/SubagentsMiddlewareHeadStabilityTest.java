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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ModelRequestPreparer;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.Model;
import io.agentscope.harness.agent.context.ContextItem;
import io.agentscope.harness.agent.context.ContextPolicy;
import io.agentscope.harness.agent.context.HarnessContextBuilder;
import io.agentscope.harness.agent.context.WorkspaceContextMaterials;
import io.agentscope.harness.agent.subagent.DefaultAgentManager;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.SubagentFactory;
import io.agentscope.harness.agent.subagent.task.BackgroundTask;
import io.agentscope.harness.agent.subagent.task.TaskRepository;
import io.agentscope.harness.agent.subagent.task.TaskRunSpec;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import reactor.core.publisher.Flux;

/**
 * Channel contract for the volatile subagent state (agent catalog, async task statuses): it is a
 * synthetic SYSTEM message rather than a user turn, the guidance section of the base prompt stays
 * catalog-free, and {@code HarnessContextBuilder} merges it into the leading system message after
 * the stable sources so a status change leaves the instruction prefix byte-identical.
 */
@Isolated
class SubagentsMiddlewareHeadStabilityTest {

    /** Minimal TaskRepository stub whose visible task set and statuses the test mutates. */
    private static final class TasksRepo implements TaskRepository {
        final Map<String, BackgroundTask> tasks = new LinkedHashMap<>();

        @Override
        public BackgroundTask getTask(RuntimeContext rc, String sessionId, String taskId) {
            return tasks.get(taskId);
        }

        @Override
        public BackgroundTask putTask(
                RuntimeContext rc,
                String taskId,
                String subAgentId,
                String sessionId,
                TaskRunSpec spec) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Collection<BackgroundTask> listTasks(
                RuntimeContext rc, String sessionId, TaskStatus filter) {
            return List.copyOf(tasks.values());
        }

        @Override
        public boolean cancelTask(RuntimeContext rc, String sessionId, String taskId) {
            return false;
        }
    }

    private static SubagentEntry entry(String name, String description) {
        SubagentFactory factory = (rc) -> (Agent) null;
        return new SubagentEntry(name, description, factory);
    }

    private static SubagentEntry entry(SubagentDeclaration declaration) {
        SubagentFactory factory = (rc) -> (Agent) null;
        return new SubagentEntry(
                declaration.getName(), declaration.getDescription(), factory, declaration);
    }

    @Test
    void taskStatusTextIsStableUnderTurkishLocale() {
        TasksRepo repo = new TasksRepo();
        repo.tasks.put("task-1", new BackgroundTask("task-1", "worker", new CompletableFuture<>()));
        RuntimeContext context = RuntimeContext.empty();

        Locale original = Locale.getDefault();
        Locale display = Locale.getDefault(Locale.Category.DISPLAY);
        Locale format = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            String summary = SubagentsMiddleware.buildTaskSummary(repo, context);
            assertTrue(summary.contains("status: running"), summary);
        } finally {
            Locale.setDefault(original);
            Locale.setDefault(Locale.Category.DISPLAY, display);
            Locale.setDefault(Locale.Category.FORMAT, format);
        }
    }

    @Test
    void taskStatusChangesRideSystemStateAndKeepStablePrefix() {
        TasksRepo repo = new TasksRepo();
        CompletableFuture<String> future = new CompletableFuture<>();
        repo.tasks.put("task-1", new BackgroundTask("task-1", "worker", future));
        SubagentsMiddleware mw =
                new SubagentsMiddleware(
                        List.of(entry("worker", "Test worker"), entry("searcher", "Searches")),
                        repo,
                        (io.agentscope.harness.agent.workspace.WorkspaceManager) null);

        ReasoningInput running = runRound(mw);
        future.complete("done"); // status flip running -> completed between steps
        ReasoningInput completed = runRound(mw);

        String guidance = running.messages().get(0).getTextContent();
        assertEquals(
                guidance,
                completed.messages().get(0).getTextContent(),
                "the guidance section must stay byte-stable while task state changes");
        assertTrue(guidance.contains("## Subagents"));
        assertFalse(
                guidance.contains("Available agent ids"),
                "the agent catalog is runtime state and must not sit in the guidance section");

        Msg tail1 = tailOf(running);
        Msg tail2 = tailOf(completed);
        assertEquals("subagent_state", tail1.getMetadata().get(Msg.METADATA_REMINDER_KIND));
        assertEquals(Boolean.TRUE, tail1.getMetadata().get(Msg.METADATA_SYNTHETIC));
        // A USER role lets a model read the catalog as a new user turn.
        assertEquals(MsgRole.SYSTEM, tail1.getRole());
        assertTrue(tail1.getTextContent().contains("<RUNTIME_STATE>"));
        assertTrue(tail1.getTextContent().contains("### Available agent ids"));
        assertTrue(tail1.getTextContent().contains("- `worker`: Test worker"));
        assertTrue(tail1.getTextContent().contains("- `searcher`: Searches"));
        assertTrue(tail1.getTextContent().contains("task-1"));
        assertTrue(tail1.getTextContent().contains("status: running"));
        assertTrue(tail2.getTextContent().contains("status: completed"));

        // The compiler folds the state into the leading system message, after the stable sources.
        List<Msg> compiledRunning = compile(running);
        List<Msg> compiledCompleted = compile(completed);
        assertEquals(2, compiledRunning.size(), "state must not survive as a separate message");
        Msg systemRunning = compiledRunning.get(0);
        Msg systemCompleted = compiledCompleted.get(0);
        assertEquals(MsgRole.SYSTEM, systemRunning.getRole());
        assertTrue(systemRunning.getTextContent().contains("### Available agent ids"));
        assertTrue(systemRunning.getTextContent().contains("status: running"));
        assertTrue(systemCompleted.getTextContent().contains("status: completed"));
        assertTrue(
                systemRunning.getTextContent().endsWith("</RUNTIME_STATE>"),
                "volatile state merges last so the instruction prefix stays cacheable");
        assertEquals(
                1,
                systemRunning.getMetadata().get(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS),
                "compiled system must expose a separate stable cache prefix boundary");
        assertEquals(2, systemRunning.getContent().size());
        assertEquals(2, systemCompleted.getContent().size());
        String stableBlockRunning = ((TextBlock) systemRunning.getContent().get(0)).getText();
        String stableBlockCompleted = ((TextBlock) systemCompleted.getContent().get(0)).getText();
        String volatileBlockRunning = ((TextBlock) systemRunning.getContent().get(1)).getText();
        String volatileBlockCompleted = ((TextBlock) systemCompleted.getContent().get(1)).getText();
        assertEquals(
                stableBlockRunning,
                stableBlockCompleted,
                "stable system prefix block must stay byte-identical while task state changes");
        assertFalse(stableBlockRunning.contains("Today's date"));
        assertFalse(stableBlockRunning.contains("<RUNTIME_STATE>"));
        assertTrue(volatileBlockRunning.contains("Today's date"));
        assertTrue(volatileBlockRunning.contains("status: running"));
        assertTrue(volatileBlockCompleted.contains("status: completed"));
        assertEquals(
                stablePrefix(systemRunning),
                stablePrefix(systemCompleted),
                "stable system sources must stay byte-identical while task state changes");
    }

    private static String stablePrefix(Msg system) {
        String text = system.getTextContent();
        return text.substring(0, text.indexOf("<RUNTIME_STATE>"));
    }

    /** Runs middleware output through the real compiler, with the usual harness materials. */
    private static List<Msg> compile(ReasoningInput input) {
        // Without the materials the state block is last by accident, which would not show its
        // position relative to the stable sources.
        RuntimeContext rc = RuntimeContext.empty();
        WorkspaceContextMaterials.register(
                rc,
                List.of(
                        ContextItem.instruction("rules", "test:rules", "Rules."),
                        ContextItem.runtimeState(
                                "session_state",
                                HarnessContextBuilder.SESSION_STATE_SOURCE_ID,
                                false,
                                "Today's date: Monday")));
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub-model");
        when(model.getContextWindowSize()).thenReturn(128_000);
        return new HarnessContextBuilder(ContextPolicy.defaults(), null, null)
                .prepare(
                        mock(Agent.class),
                        rc,
                        new ModelCallInput(input.messages(), input.tools(), input.options(), model),
                        "head-stability",
                        ModelRequestPreparer.Purpose.REASONING)
                .block()
                .messages();
    }

    @Test
    void stateMessageSkippedWhenCatalogAndTasksAreEmpty() {
        TasksRepo repo = new TasksRepo();
        SubagentsMiddleware mw =
                new SubagentsMiddleware(
                        List.of(),
                        repo,
                        (io.agentscope.harness.agent.workspace.WorkspaceManager) null);
        ReasoningInput round = runRound(mw);
        // Guidance still prepended (tool semantics do not depend on entries), but no tail state.
        assertTrue(round.messages().get(0).getTextContent().contains("## Subagents"));
        assertNull(
                round.messages().stream()
                        .map(SubagentsMiddlewareHeadStabilityTest::kindOf)
                        .filter("subagent_state"::equals)
                        .findFirst()
                        .orElse(null));
    }

    @Test
    void dynamicDirectoryToggleKeepsGuidanceByteStable(@TempDir Path workspace) throws Exception {
        DynamicSubagentsMiddleware mw =
                new DynamicSubagentsMiddleware(
                        List.of(),
                        null,
                        workspace,
                        decl -> (rc) -> (Agent) null,
                        new DefaultAgentManager(List.of(), null),
                        null,
                        new TasksRepo());

        ReasoningInput emptyDir = runRound(mw);
        String guidance = emptyDir.messages().get(0).getTextContent();
        assertTrue(guidance.contains("## Subagents"));

        Path spec = workspace.resolve("subagents/researcher.md");
        Files.createDirectories(spec.getParent());
        Files.writeString(spec, "---\ndescription: Does research.\n---\nYou research.\n");
        ReasoningInput populated = runRound(mw);
        assertEquals(
                guidance,
                populated.messages().get(0).getTextContent(),
                "directory toggle empty -> populated must not change the guidance section");
        Msg tail = tailOf(populated);
        assertEquals("subagent_state", tail.getMetadata().get(Msg.METADATA_REMINDER_KIND));
        assertTrue(tail.getTextContent().contains("- `researcher`: Does research."));

        Files.delete(spec);
        ReasoningInput emptied = runRound(mw);
        assertEquals(
                guidance,
                emptied.messages().get(0).getTextContent(),
                "directory toggle populated -> empty must not change the guidance section");
        assertNull(
                emptied.messages().stream()
                        .map(SubagentsMiddlewareHeadStabilityTest::kindOf)
                        .filter("subagent_state"::equals)
                        .findFirst()
                        .orElse(null));
    }

    @Test
    void stateMessageIncludesTasksWithoutCatalog() {
        Msg state =
                SubagentsMiddleware.buildSubagentStateMsg(
                        List.of(), "\n### Async tasks (current session)\n- task_id: t\n");
        assertNotNull(state);
        assertTrue(state.getTextContent().contains("task_id: t"));
        assertFalse(state.getTextContent().contains("### Available agent ids"));
    }

    @Test
    void tailCatalog_hidesHiddenAndPrimaryOnlyEntries() {
        SubagentDeclaration plain =
                SubagentDeclaration.builder()
                        .name("plain")
                        .description("public agent")
                        .inlineAgentsBody("b")
                        .build();
        SubagentDeclaration hidden =
                SubagentDeclaration.builder()
                        .name("secret")
                        .description("internal use only")
                        .inlineAgentsBody("b")
                        .hidden(true)
                        .build();
        SubagentDeclaration primaryOnly =
                SubagentDeclaration.builder()
                        .name("compaction")
                        .description("Compacts conversations")
                        .inlineAgentsBody("b")
                        .mode(SubagentDeclaration.Mode.PRIMARY)
                        .build();
        List<SubagentEntry> entries = List.of(entry(plain), entry(hidden), entry(primaryOnly));

        Msg state = SubagentsMiddleware.buildSubagentStateMsg(entries, null);

        assertNotNull(state);
        String text = state.getTextContent();
        // Line-prefix matching so a description quoting another entry's name cannot
        // false-match.
        assertTrue(text.contains("- `plain`:"));
        assertFalse(text.contains("- `secret`:"), "hidden agent must not ride the tail catalog");
        assertFalse(
                text.contains("- `compaction`:"),
                "PRIMARY-only declaration must not appear in the spawnable catalog");
        assertFalse(
                SubagentsMiddleware.renderSubagentSection(entries, false)
                        .contains("### Available agent ids"),
                "the guidance section must stay catalog-free");
    }

    @Test
    void guidanceAdvertisesReleaseOnlyInDefaultMode() {
        String defaultGuidance = SubagentsMiddleware.renderSubagentSection(List.of(), false);
        String sessionGuidance = SubagentsMiddleware.renderSubagentSection(List.of(), true);

        assertTrue(defaultGuidance.contains("`agent_release`"));
        assertFalse(sessionGuidance.contains("agent_release"));
        assertFalse(sessionGuidance.contains("sessions_release"));
    }

    private static Object kindOf(Msg msg) {
        return msg.getMetadata() != null ? msg.getMetadata().get(Msg.METADATA_REMINDER_KIND) : null;
    }

    private static Msg tailOf(ReasoningInput round) {
        return round.messages().get(round.messages().size() - 1);
    }

    private static ReasoningInput runRound(HarnessRuntimeMiddleware mw) {
        List<Msg> base =
                List.of(
                        Msg.builder().role(MsgRole.SYSTEM).textContent("Base.").build(),
                        Msg.builder().role(MsgRole.USER).textContent("hello").build());
        AtomicReference<ReasoningInput> forwarded = new AtomicReference<>();
        mw.onReasoning(
                        null,
                        null,
                        new ReasoningInput(new ArrayList<>(base), List.of(), null),
                        in -> {
                            forwarded.set(in);
                            return Flux.<AgentEvent>empty();
                        })
                .blockLast();
        return forwarded.get();
    }
}
