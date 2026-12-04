/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RunOutcome;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.team.LocalTeamClient;
import io.agentscope.harness.agent.team.TeamContext;
import io.agentscope.harness.agent.team.TeamCreateSpec;
import io.agentscope.harness.agent.team.TeamMemberSpec;
import io.agentscope.harness.agent.team.TeamTask;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Flux;

/** Directly hosted team workers can suspend for their caller's declared external tool. */
class TeamWorkerExternalToolTest {
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final String LOOKUP_ID = "lookup-record-42";
    @TempDir Path workspace;

    @ParameterizedTest(name = "stream={0}, callerExecutedTool={1}")
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aNormallyResumedWorkerCanStillCompleteItsClaimedTask(boolean stream, boolean external) {
        String team = "direct-worker-" + UUID.randomUUID();
        LocalTeamClient client = new LocalTeamClient(new InMemoryStore());
        client.createTeam(
                        new TeamCreateSpec(
                                team,
                                "review",
                                "Review export record 42",
                                "lead-agent",
                                "Coordinate the review",
                                List.of(
                                        new TeamMemberSpec(
                                                "worker",
                                                "review-agent",
                                                "Review the assigned record",
                                                "byo"))))
                .block(WAIT);
        TeamTask task =
                client.createTask(
                                "review",
                                team,
                                "Review record 42",
                                "Lookup record 42 and report the validation result",
                                List.of(),
                                "worker")
                        .block(WAIT);
        assertNotNull(task);
        ReviewingModel model = new ReviewingModel(task.taskId());
        Toolkit toolkit = new Toolkit();
        AtomicInteger localExecutions = new AtomicInteger();
        if (external) {
            toolkit.registerSchema(
                    ToolSchema.builder()
                            .name("lookup_record")
                            .description("Lookup an export record using the caller's integration")
                            .parameters(
                                    Map.of(
                                            "type",
                                            "object",
                                            "properties",
                                            Map.of("record_id", Map.of("type", "string")),
                                            "required",
                                            List.of("record_id")))
                            .build());
        } else {
            toolkit.registerTool(new LocalLookup(localExecutions));
        }
        TeamContext teamContext =
                new TeamContext(
                        team,
                        "review",
                        "Review export record 42",
                        "worker",
                        false,
                        List.of(
                                new TeamContext.MemberSnapshot("lead", "lead-agent", "Working"),
                                new TeamContext.MemberSnapshot(
                                        "worker", "review-agent", "Working")),
                        List.of(
                                "claimTask",
                                "completeTask",
                                "failTask",
                                "listTasks",
                                "sendMessage"));
        RuntimeContext ctx = RuntimeContext.builder().sessionId(team).build();
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("direct-review-worker")
                        .model(model)
                        .workspace(workspace)
                        .toolkit(toolkit)
                        .stateStore(new InMemoryAgentStateStore())
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .teamsMode(client, teamContext, team)
                        .build()) {
            Msg first =
                    invoke(
                            agent,
                            List.of(
                                    new UserMessage(
                                            "Review assigned record 42 and complete its task.")),
                            ctx,
                            stream);
            assertNotNull(first);
            String stateAfterFirstCall = taskState(client, team);
            long noticesAfterFirstCall = leadNotifications(client, team);
            Msg result = first;
            if (external) {
                assertEquals(GenerateReason.TOOL_SUSPENDED, first.getGenerateReason());
                assertEquals(RunOutcome.Status.SUSPENDED, RunOutcome.fromResult(first).status());
                assertTrue(
                        first.getContentBlocks(ToolUseBlock.class).stream()
                                .anyMatch(call -> LOOKUP_ID.equals(call.getId())),
                        "The direct caller must receive the real pending external call");
                // The direct application caller executes its own declared integration and submits
                // the corresponding non-empty result to the same worker. No spawned child exists.
                Msg receipt =
                        ToolResultMessage.builder()
                                .result(
                                        ToolResultBlock.success("Record 42 verified")
                                                .withIdAndName(LOOKUP_ID, "lookup_record"))
                                .build();
                result = invoke(agent, List.of(receipt), ctx, stream);
            }
            assertNotNull(result);
            assertEquals(GenerateReason.MODEL_STOP, result.getGenerateReason());
            String finalState = taskState(client, team);
            assertAll(
                    () ->
                            assertEquals(
                                    external ? TeamTask.IN_PROGRESS : TeamTask.COMPLETED,
                                    stateAfterFirstCall,
                                    "Suspension for the direct caller's external tool is not task"
                                            + " failure"),
                    () ->
                            assertEquals(
                                    TeamTask.COMPLETED,
                                    finalState,
                                    "The resumed worker must be able to completeTask after"
                                            + " receiving its result"),
                    () ->
                            assertEquals(
                                    ToolResultState.SUCCESS,
                                    model.completionState,
                                    "The actual completeTask tool must accept the normally resumed"
                                            + " task; actual="
                                            + model.completionText),
                    () -> assertEquals(external ? 0 : 1, noticesAfterFirstCall),
                    () -> assertEquals(1, leadNotifications(client, team)),
                    () -> assertEquals(4, model.requests.get()),
                    () -> assertEquals(external ? 0 : 1, localExecutions.get()));
        }
    }

    private static Msg invoke(
            HarnessAgent agent, List<Msg> messages, RuntimeContext ctx, boolean stream) {
        if (!stream) return agent.call(messages, ctx).block(WAIT);
        return agent.streamEvents(messages, ctx)
                .ofType(AgentResultEvent.class)
                .map(AgentResultEvent::getResult)
                .last()
                .block(WAIT);
    }

    private static String taskState(LocalTeamClient client, String team) {
        List<TeamTask> tasks = client.listTasks("review", team).block(WAIT);
        assertNotNull(tasks);
        assertEquals(1, tasks.size());
        return tasks.get(0).state();
    }

    private static long leadNotifications(LocalTeamClient client, String team) {
        return client.listMessages("review", team, 50).block(WAIT).stream()
                .filter(message -> "lead".equals(message.to()))
                .count();
    }

    public static final class LocalLookup {
        private final AtomicInteger calls;

        LocalLookup(AtomicInteger calls) {
            this.calls = calls;
        }

        @Tool(name = "lookup_record", description = "Lookup an export record", readOnly = true)
        public String lookup(
                @ToolParam(name = "record_id", description = "Record ID") String recordId) {
            calls.incrementAndGet();
            return "Record " + recordId + " verified";
        }
    }

    private static final class ReviewingModel implements Model {
        private final String taskId;
        private final AtomicInteger requests = new AtomicInteger();
        private ToolResultState completionState;
        private String completionText = "";

        ReviewingModel(String taskId) {
            this.taskId = taskId;
        }

        @Override
        public String getModelName() {
            return "local-team-external-resume-contract";
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            requests.incrementAndGet();
            List<ToolResultBlock> results =
                    messages.stream()
                            .flatMap(
                                    message ->
                                            message
                                                    .getContentBlocks(ToolResultBlock.class)
                                                    .stream())
                            .toList();
            ToolResultBlock completed =
                    results.stream()
                            .filter(result -> "complete-review".equals(result.getId()))
                            .findFirst()
                            .orElse(null);
            if (completed != null) {
                completionState = completed.getState();
                completionText =
                        completed.getOutput().stream()
                                .filter(TextBlock.class::isInstance)
                                .map(TextBlock.class::cast)
                                .map(TextBlock::getText)
                                .reduce("", (a, b) -> a + b);
                return text(
                        completionState == ToolResultState.SUCCESS
                                ? "Review completed and task settled."
                                : "The record was reviewed, but completing its task failed: "
                                        + completionText);
            }
            if (results.stream().anyMatch(result -> LOOKUP_ID.equals(result.getId()))) {
                return call(
                        "complete-review",
                        "completeTask",
                        Map.of(
                                "task_id",
                                taskId,
                                "result",
                                "Record 42 verified; the export review is complete"));
            }
            if (results.stream().anyMatch(result -> "claim-review".equals(result.getId()))) {
                return call(LOOKUP_ID, "lookup_record", Map.of("record_id", "42"));
            }
            return call("claim-review", "claimTask", Map.of("task_id", taskId));
        }

        private static Flux<ChatResponse> call(String id, String name, Map<String, Object> input) {
            return Flux.just(
                    ChatResponse.builder()
                            .content(
                                    List.of(
                                            ToolUseBlock.builder()
                                                    .id(id)
                                                    .name(name)
                                                    .input(input)
                                                    .content(JsonUtils.getJsonCodec().toJson(input))
                                                    .build()))
                            .finishReason("tool_use")
                            .build());
        }

        private static Flux<ChatResponse> text(String text) {
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text(text).build()))
                            .finishReason("stop")
                            .build());
        }
    }
}
