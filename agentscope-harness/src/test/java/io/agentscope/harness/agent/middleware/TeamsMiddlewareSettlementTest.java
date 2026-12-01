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
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.team.LocalTeamClient;
import io.agentscope.harness.agent.team.TeamContext;
import io.agentscope.harness.agent.team.TeamCreateSpec;
import io.agentscope.harness.agent.team.TeamTask;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class TeamsMiddlewareSettlementTest {
    private static final Duration WAIT = Duration.ofSeconds(5);
    private final String team = "settlement-" + UUID.randomUUID();
    private LocalTeamClient client;
    private TeamsMiddleware middleware;

    @BeforeEach
    void setupClaimedTask() {
        client = new LocalTeamClient(new InMemoryStore());
        client.createTeam(
                        new TeamCreateSpec(
                                team, "ns", "Review a record", "lead", "Coordinate", List.of()))
                .block(WAIT);
        TeamTask task =
                client.createTask(
                                "ns",
                                team,
                                "Review record 42",
                                "Check the record",
                                List.of(),
                                "worker")
                        .block(WAIT);
        client.claimTask("ns", team, task.taskId(), "worker", 0L).block(WAIT);
        middleware =
                new TeamsMiddleware(
                        client,
                        new TeamContext(
                                team,
                                "ns",
                                "Review a record",
                                "worker",
                                false,
                                List.of(),
                                List.of()));
        middleware.bindSession(team);
    }

    @AfterEach
    void unregisterWorker() {
        TeamsMiddleware.unregisterSession(team);
    }

    @ParameterizedTest
    @EnumSource(
            value = GenerateReason.class,
            names = {
                "TOOL_SUSPENDED",
                "HOST_PAUSED",
                "PERMISSION_ASKING",
                "REASONING_STOP_REQUESTED",
                "ACTING_STOP_REQUESTED",
                "MIDDLEWARE_STOP_REQUESTED"
            })
    void recoverablePauseKeepsTaskAndDoesNotNotifyFailure(GenerateReason reason) {
        middleware
                .onAgent(
                        null, null, new AgentInput(List.of()), ignored -> Flux.just(result(reason)))
                .blockLast(WAIT);
        assertEquals(TeamTask.IN_PROGRESS, taskState());
        assertEquals(0, leadNotifications());
    }

    @ParameterizedTest
    @EnumSource(
            value = GenerateReason.class,
            names = {"MODEL_STOP", "MAX_ITERATIONS", "INTERRUPTED", "ALL_TOOLS_DENIED"})
    void nonSuspendedEndStillFailsAnUnsettledTask(GenerateReason reason) {
        middleware
                .onAgent(
                        null, null, new AgentInput(List.of()), ignored -> Flux.just(result(reason)))
                .blockLast(WAIT);
        assertEquals(TeamTask.FAILED, taskState());
        assertEquals(1, leadNotifications());
    }

    @Test
    void forwardedChildPauseDoesNotReplaceTheWorkersOutcome() {
        AgentEvent child = result(GenerateReason.TOOL_SUSPENDED).withSource("nested-child");
        middleware
                .onAgent(
                        null,
                        null,
                        new AgentInput(List.of()),
                        ignored -> Flux.just(result(GenerateReason.MODEL_STOP), child))
                .blockLast(WAIT);
        assertEquals(TeamTask.FAILED, taskState());
        assertEquals(1, leadNotifications());
    }

    @Test
    void forwardedChildCompletionDoesNotEndTheWorkersPause() {
        AgentEvent child = result(GenerateReason.MODEL_STOP).withSource("nested-child");
        middleware
                .onAgent(
                        null,
                        null,
                        new AgentInput(List.of()),
                        ignored -> Flux.just(result(GenerateReason.TOOL_SUSPENDED), child))
                .blockLast(WAIT);
        assertEquals(TeamTask.IN_PROGRESS, taskState());
        assertEquals(0, leadNotifications());
    }

    @Test
    void missingWorkerResultStillSettlesAnUnfinishedTask() {
        middleware
                .onAgent(null, null, new AgentInput(List.of()), ignored -> Flux.empty())
                .blockLast(WAIT);
        assertEquals(TeamTask.FAILED, taskState());
        assertEquals(1, leadNotifications());
    }

    @Test
    void repeatedSubscriptionsDoNotReusePreviousPauseState() {
        AtomicInteger invocations = new AtomicInteger();
        Flux<AgentEvent> run =
                middleware.onAgent(
                        null,
                        null,
                        new AgentInput(List.of()),
                        ignored ->
                                invocations.incrementAndGet() == 1
                                        ? Flux.just(result(GenerateReason.TOOL_SUSPENDED))
                                        : Flux.empty());
        run.blockLast(WAIT);
        assertEquals(TeamTask.IN_PROGRESS, taskState());
        run.blockLast(WAIT);
        assertEquals(TeamTask.FAILED, taskState());
        assertEquals(2, invocations.get());
    }

    @Test
    void errorsDoNotIntroduceANewSettlementPath() {
        assertThrows(
                IllegalStateException.class,
                () ->
                        middleware
                                .onAgent(
                                        null,
                                        null,
                                        new AgentInput(List.of()),
                                        ignored ->
                                                Flux.error(
                                                        new IllegalStateException(
                                                                "execution failed")))
                                .blockLast(WAIT));
        assertEquals(TeamTask.IN_PROGRESS, taskState());
    }

    @Test
    void cancellationDoesNotIntroduceANewSettlementPath() {
        StepVerifier.create(
                        middleware.onAgent(
                                null, null, new AgentInput(List.of()), ignored -> Flux.never()))
                .thenCancel()
                .verify();
        assertEquals(TeamTask.IN_PROGRESS, taskState());
    }

    private AgentResultEvent result(GenerateReason reason) {
        return new AgentResultEvent(
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .textContent("Worker returned")
                        .generateReason(reason)
                        .build());
    }

    private String taskState() {
        return client.listTasks("ns", team).block(WAIT).get(0).state();
    }

    private long leadNotifications() {
        return client.listMessages("ns", team, 50).block(WAIT).stream()
                .filter(message -> "lead".equals(message.to()))
                .count();
    }
}
