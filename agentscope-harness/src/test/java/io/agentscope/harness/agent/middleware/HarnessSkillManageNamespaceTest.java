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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.harness.agent.DistributedStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import io.agentscope.harness.agent.skill.curator.SkillAuditLog;
import io.agentscope.harness.agent.skill.curator.SkillCurator;
import io.agentscope.harness.agent.skill.curator.SkillPromoter;
import io.agentscope.harness.agent.skill.curator.SkillPromotionGate;
import io.agentscope.harness.agent.skill.curator.SkillUsageStore;
import io.agentscope.harness.agent.tool.SkillManageConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

/** Regression tests for explicit request contexts in namespaced skill operations. */
class HarnessSkillManageNamespaceTest {

    @TempDir Path workspace;

    private final java.util.concurrent.Semaphore modelEntered =
            new java.util.concurrent.Semaphore(0);

    @ParameterizedTest
    @EnumSource(
            value = IsolationScope.class,
            names = {"USER", "SESSION"})
    void remoteManageWritesUsageAndAuditInTheSkillNamespace(IsolationScope scope) {
        try (var agent =
                HarnessAgent.builder()
                        .agentId("author")
                        .model(neverRespondingModel())
                        .filesystem(
                                new RemoteFilesystemSpec(new InMemoryStore())
                                        .remoteOnly()
                                        .isolationScope(scope))
                        .enableSkillManageTool(false)
                        .enableSkillPromotionGate(
                                (candidate, rc) -> {
                                    assertEquals("s1", candidate.usage().sourceSessionId());
                                    return reactor.core.publisher.Mono.just(
                                            new SkillPromotionGate.PromotionDecision.Approve(
                                                    "reviewer",
                                                    List.of("prod"),
                                                    java.time.Instant.now()));
                                },
                                null)
                        .build()) {
            var alice = RuntimeContext.builder().userId("alice").sessionId("s1").build();
            var result =
                    agent.getToolkit()
                            .getTool("skill_manage")
                            .callAsync(
                                    paramOf(
                                            alice,
                                            args(
                                                    "action",
                                                    "create",
                                                    "name",
                                                    "probe",
                                                    "content",
                                                    skillMd("probe", "Probe"))))
                            .block();
            assertNotNull(result);
            assertFalse(isError(result), text(result));
            var workspace = agent.workspaceFor("alice", "s1");
            var reader = new SkillUsageStore(workspace.getFilesystem());
            assertEquals("agent-draft", reader.get("probe").orElseThrow().createdBy());
            var audit = new SkillAuditLog(workspace.getFilesystem(), workspace);
            assertEquals(1, audit.query(null, e -> e.target().equals("probe")).size());
            assertEquals(
                    SkillPromoter.PromotionResult.Status.APPROVED,
                    agent.promoteSkill("probe", "reviewer", alice).block().status());
            assertEquals("reviewer", reader.get("probe").orElseThrow().promotedBy());
            assertEquals(1, audit.query(null, e -> e.op().equals("promote")).size());
            assertEquals(2, agent.queryAudit(alice, null, e -> e.target().equals("probe")).size());
            var middleware =
                    agent.getDelegate().getMiddlewares().stream()
                            .filter(SkillUsageMiddleware.class::isInstance)
                            .map(SkillUsageMiddleware.class::cast)
                            .findFirst()
                            .orElseThrow();
            for (String id : List.of("probe_workspace-writable", "probe_external")) {
                middleware
                        .onActing(
                                null,
                                alice,
                                new ActingInput(
                                        List.of(
                                                ToolUseBlock.builder()
                                                        .id("tc")
                                                        .name("load_skill_through_path")
                                                        .input(Map.of("skillId", id))
                                                        .build())),
                                in -> Flux.empty())
                        .blockLast();
            }
            assertEquals(1, reader.get("probe").orElseThrow().viewCount());
            var other = agent.workspaceFor(scope == IsolationScope.USER ? "bob" : "alice", "s2");
            assertTrue(new SkillUsageStore(other.getFilesystem()).get("probe").isEmpty());
            assertTrue(new SkillAuditLog(other.getFilesystem(), other).query(null, null).isEmpty());
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = IsolationScope.class,
            names = {"AGENT", "GLOBAL"})
    void remoteCuratorReadsTheSameScopeAsItsReport(IsolationScope scope) {
        var store = new InMemoryStore();
        var builder =
                HarnessAgent.builder()
                        .model(neverRespondingModel())
                        .distributedStore(
                                DistributedStore.builder()
                                        .agentStateStore(mock(AgentStateStore.class))
                                        .baseStore(store)
                                        .build())
                        .filesystem(new RemoteFilesystemSpec().remoteOnly().isolationScope(scope))
                        .enableSkillManageTool(true)
                        .enableSkillCurator(null);
        try (var first = builder.agentId("first").build();
                var second = builder.agentId("second").build()) {
            var created =
                    first.getToolkit()
                            .getTool("skill_manage")
                            .callAsync(
                                    paramOf(
                                            RuntimeContext.empty(),
                                            args(
                                                    "action",
                                                    "create",
                                                    "name",
                                                    "probe",
                                                    "content",
                                                    skillMd("probe", "Probe"))))
                            .block();
            assertNotNull(created);
            assertFalse(isError(created), text(created));
            var report = second.runCuratorOnce().block();
            assertEquals(scope == IsolationScope.GLOBAL ? 1 : 0, report.transitions().checked());
            var fs = first.getWorkspaceManager().getFilesystem();
            assertEquals(
                    scope == IsolationScope.GLOBAL,
                    fs.exists(RuntimeContext.empty(), SkillCurator.STATE_PATH));
            assertEquals(
                    scope == IsolationScope.GLOBAL,
                    fs.exists(RuntimeContext.empty(), report.dryRunReportPath()));
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = IsolationScope.class,
            names = {"USER", "SESSION"})
    void backgroundCuratorStillRejectsCallerScopedRemoteWorkspaces(IsolationScope scope) {
        var builder =
                HarnessAgent.builder()
                        .agentId("curator")
                        .model(neverRespondingModel())
                        .filesystem(
                                new RemoteFilesystemSpec(new InMemoryStore())
                                        .remoteOnly()
                                        .isolationScope(scope))
                        .enableSkillManageTool(true)
                        .enableSkillCurator(null);
        assertTrue(
                assertThrows(IllegalStateException.class, builder::build)
                        .getMessage()
                        .contains("curator"));
    }

    @Test
    void skillManageCreateEditDeleteFollowTheActiveCallNamespace() throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("AGENTS.md"), "# Test Agent\n");

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("assistant")
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .model(neverRespondingModel())
                        .workspace(workspace)
                        .enableSkillManageTool(SkillManageConfig.defaults())
                        .build()) {

            RuntimeContext alice = RuntimeContext.builder().sessionId("s1").userId("alice").build();

            Disposable call =
                    agent.call(userMsg("hi"), alice)
                            .subscribeOn(Schedulers.boundedElastic())
                            .subscribe();
            try {
                assertTrue(modelEntered.tryAcquire(30, java.util.concurrent.TimeUnit.SECONDS));
                AgentTool skillManage = agent.getToolkit().getTool("skill_manage");
                assertNotNull(skillManage, "skill_manage tool should be registered");

                // ---- create: lands under alice's namespace, drafts dir by default ----
                ToolResultBlock created =
                        skillManage
                                .callAsync(
                                        paramOf(
                                                alice,
                                                args(
                                                        "action", "create",
                                                        "name", "ns-probe",
                                                        "content",
                                                                skillMd(
                                                                        "ns-probe",
                                                                        "Probe skill"))))
                                .block(Duration.ofSeconds(30));
                assertNotNull(created);
                assertFalse(isError(created), "create failed: " + text(created));

                Path aliceDraft = workspace.resolve("alice/skills/_drafts/ns-probe/SKILL.md");
                assertTrue(Files.isRegularFile(aliceDraft), "draft should be in alice's namespace");
                assertTrue(
                        Files.readString(aliceDraft).contains("Probe skill"),
                        "draft content should be persisted");
                assertFalse(
                        Files.exists(workspace.resolve("skills/_drafts/ns-probe")),
                        "no default-namespace leak when the active call has a userId");

                // ---- edit: overwrite stays in alice's namespace ----
                ToolResultBlock edited =
                        skillManage
                                .callAsync(
                                        paramOf(
                                                alice,
                                                args(
                                                        "action", "edit",
                                                        "name", "ns-probe",
                                                        "content",
                                                                skillMd(
                                                                        "ns-probe",
                                                                        "Edited skill"))))
                                .block(Duration.ofSeconds(30));
                assertNotNull(edited);
                assertFalse(isError(edited), "edit failed: " + text(edited));
                assertTrue(
                        Files.readString(aliceDraft).contains("Edited skill"),
                        "edit should overwrite the draft in place");
                assertFalse(
                        Files.exists(workspace.resolve("skills/_drafts/ns-probe")),
                        "edit must not leak into the default namespace");

                // ---- delete: archived within alice's namespace ----
                ToolResultBlock deleted =
                        skillManage
                                .callAsync(
                                        paramOf(
                                                alice,
                                                args("action", "delete", "name", "ns-probe")))
                                .block(Duration.ofSeconds(30));
                assertNotNull(deleted);
                assertFalse(isError(deleted), "delete failed: " + text(deleted));
                assertFalse(Files.exists(aliceDraft), "draft should be archived away");
                Path archiveDir = workspace.resolve("alice/skills/_drafts/.archive");
                assertTrue(Files.isDirectory(archiveDir));
                try (var archived = Files.list(archiveDir)) {
                    assertTrue(
                            archived.anyMatch(
                                    p -> p.getFileName().toString().startsWith("ns-probe")),
                            "archived copy should live under alice's namespace");
                }
            } finally {
                call.dispose();
            }
        }
    }

    @Test
    void concurrentCallsSkillManageUsesEachToolCallOwnNamespace() throws Exception {
        Files.createDirectories(workspace);
        Files.writeString(workspace.resolve("AGENTS.md"), "# Test Agent\n");

        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("assistant")
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .model(neverRespondingModel())
                        .workspace(workspace)
                        .enableSkillManageTool(SkillManageConfig.defaults())
                        .build()) {

            RuntimeContext alice = RuntimeContext.builder().sessionId("s1").userId("alice").build();
            RuntimeContext bob = RuntimeContext.builder().sessionId("s2").userId("bob").build();

            Disposable callAlice =
                    agent.call(userMsg("hi"), alice)
                            .subscribeOn(Schedulers.boundedElastic())
                            .subscribe();
            assertTrue(modelEntered.tryAcquire(30, java.util.concurrent.TimeUnit.SECONDS));
            Disposable callBob =
                    agent.call(userMsg("hi"), bob)
                            .subscribeOn(Schedulers.boundedElastic())
                            .subscribe();
            try {
                assertTrue(modelEntered.tryAcquire(30, java.util.concurrent.TimeUnit.SECONDS));

                AgentTool skillManage = agent.getToolkit().getTool("skill_manage");
                assertNotNull(skillManage);

                // Bob entered after Alice. Alice must still use her explicit namespace.
                ToolResultBlock forAlice =
                        skillManage
                                .callAsync(
                                        paramOf(
                                                alice,
                                                args(
                                                        "action",
                                                        "create",
                                                        "name",
                                                        "alice-skill",
                                                        "content",
                                                        skillMd("alice-skill", "Alice only"))))
                                .block(Duration.ofSeconds(30));
                assertNotNull(forAlice);
                assertFalse(isError(forAlice), text(forAlice));
                assertTrue(
                        Files.isRegularFile(
                                workspace.resolve("alice/skills/_drafts/alice-skill/SKILL.md")));
                assertFalse(Files.exists(workspace.resolve("bob/skills/_drafts/alice-skill")));

                // Each tool call explicitly identifies its own namespace.
                ToolResultBlock forBob =
                        skillManage
                                .callAsync(
                                        paramOf(
                                                bob,
                                                args(
                                                        "action", "create",
                                                        "name", "bobs-skill",
                                                        "content",
                                                                skillMd("bobs-skill", "Bob only"))))
                                .block(Duration.ofSeconds(30));
                assertNotNull(forBob);
                assertFalse(isError(forBob), "create under concurrency failed: " + text(forBob));

                assertTrue(
                        Files.isRegularFile(
                                workspace.resolve("bob/skills/_drafts/bobs-skill/SKILL.md")),
                        "bob's skill must land in bob's namespace");
                assertFalse(
                        Files.exists(workspace.resolve("alice/skills/_drafts/bobs-skill")),
                        "bob's skill must not leak into alice's namespace");
                assertFalse(
                        Files.exists(workspace.resolve("skills/_drafts/bobs-skill")),
                        "bob's skill must not leak into the default namespace");
                callBob.dispose();
                ToolResultBlock afterBobCancelled =
                        skillManage
                                .callAsync(
                                        paramOf(
                                                alice,
                                                args(
                                                        "action",
                                                        "edit",
                                                        "name",
                                                        "alice-skill",
                                                        "content",
                                                        skillMd(
                                                                "alice-skill",
                                                                "Alice after Bob cancellation"))))
                                .block(Duration.ofSeconds(30));
                assertNotNull(afterBobCancelled);
                assertFalse(isError(afterBobCancelled), text(afterBobCancelled));
                assertTrue(
                        Files.readString(
                                        workspace.resolve(
                                                "alice/skills/_drafts/alice-skill/SKILL.md"))
                                .contains("Alice after Bob cancellation"));
                assertFalse(Files.exists(workspace.resolve("skills/_drafts/alice-skill")));
            } finally {
                callAlice.dispose();
                callBob.dispose();
            }
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private Model neverRespondingModel() {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub-model");
        AtomicInteger id = new AtomicInteger();
        when(model.stream(anyList(), any(), any()))
                .thenAnswer(
                        invocation -> {
                            ChatResponse chunk =
                                    new ChatResponse(
                                            "stub-" + id.incrementAndGet(),
                                            List.of(TextBlock.builder().text("parked").build()),
                                            null,
                                            Map.of(),
                                            "stop");
                            // Keeps the call in flight until disposed.
                            modelEntered.release();
                            return Flux.just(chunk).delayElements(Duration.ofMinutes(10));
                        });
        return model;
    }

    private static Msg userMsg(String text) {
        return Msg.builder()
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    private static ToolCallParam paramOf(RuntimeContext ctx, Map<String, Object> input) {
        return ToolCallParam.builder()
                .toolUseBlock(
                        io.agentscope.core.message.ToolUseBlock.builder()
                                .id("tc-" + System.nanoTime())
                                .name("skill_manage")
                                .build())
                .input(input)
                .runtimeContext(ctx)
                .build();
    }

    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static String skillMd(String name, String description) {
        return "---\nname: "
                + name
                + "\ndescription: "
                + description
                + "\n---\n# "
                + name
                + "\nBody.\n";
    }

    private static boolean isError(ToolResultBlock block) {
        return text(block).startsWith("Error:");
    }

    private static String text(ToolResultBlock block) {
        StringBuilder sb = new StringBuilder();
        if (block.getOutput() == null) {
            return "";
        }
        block.getOutput()
                .forEach(
                        b -> {
                            if (b instanceof TextBlock t) {
                                sb.append(t.getText());
                            }
                        });
        return sb.toString();
    }
}
