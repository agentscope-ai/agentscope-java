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

package io.agentscope.core.a2a.server.executor.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.a2a.server.AgentScopeA2aServer;
import io.agentscope.core.a2a.server.transport.DeploymentProperties;
import io.agentscope.core.agent.AgentRun;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class HarnessAgentRunnerTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final List<Msg> INPUT =
            List.of(Msg.builder().name("user").role(MsgRole.USER).textContent("hello").build());

    private final HarnessAgent.Builder builder = mock(HarnessAgent.Builder.class);
    private final HarnessAgentRunner runner =
            new HarnessAgentRunner("support", "Customer support", builder);

    @Test
    void publishesCardWithoutStartingAnAgent() {
        try (AgentScopeA2aServer server =
                AgentScopeA2aServer.builder(runner)
                        .deploymentProperties(new DeploymentProperties("localhost", 8080, "/"))
                        .build()) {
            assertEquals("support", server.getAgentCard().name());
            assertEquals("Customer support", server.getAgentCard().description());
            verify(builder, never()).build();
        }
    }

    @Test
    void streamsHarnessResults(@TempDir Path workspace) {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub");
        when(model.stream(anyList(), any(), any()))
                .thenReturn(
                        Flux.just(
                                new ChatResponse(
                                        "reply",
                                        List.of(TextBlock.builder().text("Done").build()),
                                        null,
                                        Map.of(),
                                        "stop")));
        HarnessAgent.Builder configured =
                HarnessAgent.builder()
                        .name("support")
                        .model(model)
                        .workspace(workspace)
                        .stateStore(new InMemoryAgentStateStore())
                        .threadJournalStore(new InMemoryThreadJournalStore());
        AgentRunner realRunner = new HarnessAgentRunner("support", "Customer support", configured);
        StepVerifier.create(
                        realRunner
                                .streamEvents(INPUT, options("a", "alice", "first"))
                                .ofType(AgentResultEvent.class)
                                .map(event -> event.getResult().getTextContent()))
                .expectNext("Done")
                .expectComplete()
                .verify(TIMEOUT);
    }

    @Test
    void stopTargetsOnlyTheRequestedCallAndCancellationClosesBothAgents() throws Exception {
        HarnessAgent first = mock(HarnessAgent.class);
        HarnessAgent second = mock(HarnessAgent.class);
        when(builder.build()).thenReturn(first, second);
        CountDownLatch started = new CountDownLatch(1);
        var firstRun =
                prepare(first, Flux.<AgentEvent>never().doOnSubscribe(s -> started.countDown()));
        AgentEvent event = new AgentResultEvent(INPUT.get(0));
        var secondRun = prepare(second, Flux.just(event).concatWith(Flux.never()));

        Disposable active = runner.streamEvents(INPUT, options("a", "alice", "one")).subscribe();
        try {
            assertTrue(started.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS));
            StepVerifier.create(runner.streamEvents(INPUT, options("b", "bob", "two")))
                    .expectNext(event)
                    .then(() -> runner.stop("a"))
                    .thenCancel()
                    .verify(TIMEOUT);
            RuntimeContext alice = context(first);
            assertEquals("alice", alice.getUserId());
            assertEquals("one", alice.getSessionId());
            verify(firstRun).interrupt();
            RuntimeContext bob = context(second);
            assertEquals("bob", bob.getUserId());
            assertEquals("two", bob.getSessionId());
            verify(second, timeout(TIMEOUT.toMillis())).close();
            runner.stop("b");
            verify(secondRun, never()).interrupt();
        } finally {
            active.dispose();
        }
        verify(first, timeout(TIMEOUT.toMillis())).close();
    }

    @Test
    void duplicateTaskCannotReplaceOrReleaseTheActiveCall() throws Exception {
        HarnessAgent first = mock(HarnessAgent.class);
        when(builder.build()).thenReturn(first);
        CountDownLatch started = new CountDownLatch(1);
        var firstRun =
                prepare(first, Flux.<AgentEvent>never().doOnSubscribe(s -> started.countDown()));
        Disposable active = runner.streamEvents(INPUT, options("a", "alice", "one")).subscribe();
        try {
            assertTrue(started.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS));
            StepVerifier.create(runner.streamEvents(INPUT, options("a", "bob", "two")))
                    .expectError(IllegalStateException.class)
                    .verify(TIMEOUT);
            verify(builder).build();
            runner.stop("a");
            verify(firstRun).interrupt();
        } finally {
            active.dispose();
        }
        verify(first, timeout(TIMEOUT.toMillis())).close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void closesOnFailureAndReleasesTheTaskIdForRetry(boolean synchronousFailure) {
        HarnessAgent failure = mock(HarnessAgent.class);
        HarnessAgent retry = mock(HarnessAgent.class);
        when(builder.build()).thenReturn(failure, retry);
        RuntimeException problem = new IllegalStateException("failed to start");
        if (synchronousFailure) {
            when(failure.prepareRun(eq(INPUT), any(RuntimeContext.class))).thenThrow(problem);
        } else {
            prepare(failure, Flux.error(problem));
        }
        prepare(retry, Flux.empty());
        Flux<AgentEvent> events = runner.streamEvents(INPUT, options("retry", "alice", "one"));
        verify(builder, never()).build();
        StepVerifier.create(events)
                .expectErrorSatisfies(e -> assertSame(problem, e))
                .verify(TIMEOUT);
        verify(failure).close();
        StepVerifier.create(events).expectComplete().verify(TIMEOUT);
        verify(retry).close();
    }

    @Test
    void snapshotsOptionsBeforeSubscriptionAndUsesFreshContexts() {
        HarnessAgent first = mock(HarnessAgent.class);
        HarnessAgent second = mock(HarnessAgent.class);
        when(builder.build()).thenReturn(first, second);
        prepare(first, Flux.empty());
        prepare(second, Flux.empty());
        var request = options("task", "alice", "one");
        Flux<AgentEvent> events = runner.streamEvents(INPUT, request);
        request.setUserId("bob");
        request.setSessionId("two");

        StepVerifier.create(events.repeat(1)).expectComplete().verify(TIMEOUT);
        RuntimeContext original = context(first);
        RuntimeContext repeated = context(second);
        assertNotSame(original, repeated);
        for (RuntimeContext ctx : List.of(original, repeated)) {
            assertEquals("alice", ctx.getUserId());
            assertEquals("one", ctx.getSessionId());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void stopOrCancelDuringBuildClosesAgentWithoutStartingRun(boolean stop) throws Exception {
        HarnessAgent agent = mock(HarnessAgent.class);
        var run = prepare(agent, Flux.never());
        CountDownLatch started = new CountDownLatch(1);
        CompletableFuture<HarnessAgent> built = new CompletableFuture<>();
        when(builder.build())
                .thenAnswer(
                        invocation -> {
                            started.countDown();
                            return built.orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS).join();
                        });

        Disposable active = runner.streamEvents(INPUT, options("a", "alice", "one")).subscribe();
        try {
            assertTrue(started.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS));
            if (stop) {
                runner.stop("a");
            } else {
                active.dispose();
            }
        } finally {
            built.complete(agent);
        }
        verify(agent, timeout(TIMEOUT.toMillis())).close();
        verify(run, never()).stream();
    }

    private static AgentRun<AgentEvent> prepare(HarnessAgent agent, Flux<AgentEvent> events) {
        @SuppressWarnings("unchecked")
        AgentRun<AgentEvent> run = mock(AgentRun.class);
        when(agent.prepareRun(eq(INPUT), any(RuntimeContext.class))).thenReturn(run);
        when(run.stream()).thenReturn(events);
        return run;
    }

    private static RuntimeContext context(HarnessAgent agent) {
        ArgumentCaptor<RuntimeContext> captured = ArgumentCaptor.forClass(RuntimeContext.class);
        verify(agent).prepareRun(eq(INPUT), captured.capture());
        return captured.getValue();
    }

    private static AgentRequestOptions options(String task, String user, String session) {
        AgentRequestOptions options = new AgentRequestOptions();
        options.setTaskId(task);
        options.setUserId(user);
        options.setSessionId(session);
        return options;
    }
}
