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
package io.agentscope.durable.agentscope;

import static io.agentscope.core.agent.AgentExecutionHost.Boundary.MODEL;
import static io.agentscope.core.agent.AgentExecutionHost.Boundary.REASONING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.AgentExecutionHost;
import io.agentscope.core.agent.AgentExecutionPosition;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.journal.ThreadJournal;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ModelRequestPreparer.Purpose;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.LeaseControl;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.ModelExecutions;
import io.agentscope.durable.codec.agentscope.DurableEventSchemas;
import io.agentscope.harness.agent.context.ContextPolicy;
import io.agentscope.harness.agent.context.HarnessContextBuilder;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class AgentScopeExecutionHostSchedulingTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final GenerateOptions OPTIONS = GenerateOptions.builder().build();
    private final HarnessContext durable = mock(HarnessContext.class);
    private final BackendThreadJournal journal = mock(BackendThreadJournal.class);
    private final ThreadKey thread = new ThreadKey(new SessionKey("test", "session"), "main");

    private AgentScopeExecutionHost host(List<JournalEvent> facts, ModelExecutions executions) {
        when(durable.lease()).thenReturn(new Lease(thread, "turn", "owner", 1, 100));
        when(durable.control())
                .thenReturn(new LeaseControl(TurnStatus.RUNNING, false, 0, 100, 0, 0));
        when(journal.head())
                .thenReturn(
                        new ThreadJournal.Head(
                                ThreadJournal.FORMAT_VERSION, facts.size(), 1, "owner", 100, null));
        when(journal.scan(0, facts.size())).thenReturn(facts);
        return new AgentScopeExecutionHost(
                durable, journal, null, executions, "route", TIMEOUT, null);
    }

    @Test
    void modelBoundaryAndDirectInvocationStayOnTheSubscriber() {
        var host = host(List.of(), null);
        var caller = Thread.currentThread();
        when(durable.control())
                .thenAnswer(
                        ignored -> {
                            assertSame(caller, Thread.currentThread());
                            return new LeaseControl(TurnStatus.RUNNING, false, 0, 100, 0, 0);
                        });
        var response = ChatResponse.builder().content(List.of()).build();
        var result =
                host.beforeBoundary(MODEL, RuntimeContext.empty(), null)
                        .thenMany(
                                host.stream(
                                        "model",
                                        "REASONING",
                                        List.of(),
                                        List.of(),
                                        OPTIONS,
                                        id -> {
                                            assertSame(caller, Thread.currentThread());
                                            return Flux.just(response);
                                        }))
                        .blockLast(TIMEOUT);
        assertSame(response, result);
    }

    @Test
    void harnessRequestCompilationStaysOnTheBlockingPreparationWorker() {
        var host = host(List.of(), null);
        var context = RuntimeContext.builder().put(AgentExecutionHost.class, host).build();
        var builder = new HarnessContextBuilder(ContextPolicy.defaults(), null, null);
        var model = mock(Model.class);
        when(model.getModelName()).thenReturn("fixture");
        when(model.getContextWindowSize()).thenReturn(10000);
        var message = Msg.builder().role(MsgRole.USER).textContent("hello").build();
        var input = new ModelCallInput(List.of(message), List.of(), OPTIONS, model);
        var compiled =
                host.blockingPreparation("test.queue", Thread::currentThread)
                        .flatMap(
                                worker ->
                                        builder.prepare(
                                                        null,
                                                        context,
                                                        input,
                                                        "call",
                                                        Purpose.REASONING)
                                                .doOnSuccess(
                                                        result ->
                                                                assertSame(
                                                                        worker,
                                                                        Thread.currentThread())))
                        .block(TIMEOUT);
        assertSame(model, compiled.model());
    }

    @Test
    void cancelledModelBoundaryFailsOnTheSubscriber() {
        var host = host(List.of(), null);
        var caller = Thread.currentThread();
        when(durable.control())
                .thenAnswer(
                        ignored -> {
                            assertSame(caller, Thread.currentThread());
                            return new LeaseControl(TurnStatus.RUNNING, true, 0, 100, 0, 0);
                        });
        var failure =
                assertThrows(
                        DurableException.class,
                        () ->
                                host.beforeBoundary(MODEL, RuntimeContext.empty(), null)
                                        .block(TIMEOUT));
        assertEquals(DurableException.Code.FENCED, failure.code());
    }

    @Test
    void queuedModelRecoveryOffloadsTheBlockingLookup() {
        var request =
                QueuedModelRequest.prepare(
                        thread, "turn", "call", "model", List.of(), List.of(), OPTIONS);
        var executions = mock(ModelExecutions.class);
        var caller = Thread.currentThread();
        when(executions.query(request.executionKey()))
                .thenAnswer(
                        ignored -> {
                            assertNotSame(caller, Thread.currentThread());
                            return new ModelExecutions.View(
                                    ModelExecutions.Status.RUNNING, 1, 1, null, 0);
                        });
        var host =
                host(
                        List.of(
                                fact(
                                        1,
                                        DurableEventSchemas.QUEUED_MODEL,
                                        Map.of("request", request, "iteration", 0)),
                                fact(
                                        2,
                                        DurableEventSchemas.MODEL_ACCEPTED,
                                        Map.of(
                                                "modelCallId",
                                                "call",
                                                "replyDeadline",
                                                100L,
                                                "idleMillis",
                                                100L,
                                                "sequence",
                                                -1L,
                                                "workerAttempt",
                                                "0"))),
                        executions);
        var recorder = mock(InvocationRecorder.class);
        when(recorder.executionPosition()).thenReturn(new AgentExecutionPosition(0, 0));
        var context =
                RuntimeContext.builder().put(InvocationRecorder.CONTEXT_KEY, recorder).build();
        host.beforeBoundary(REASONING, context, null).block(TIMEOUT);
        var response = ChatResponse.builder().content(List.of()).build();
        var result =
                host.stream(
                                "model",
                                "REASONING",
                                List.of(),
                                List.of(),
                                OPTIONS,
                                id -> {
                                    assertEquals("call", id);
                                    return Flux.just(response);
                                })
                        .blockLast(TIMEOUT);
        assertSame(response, result);
    }

    private static JournalEvent fact(long sequence, String type, Map<String, Object> facts) {
        return new JournalEvent(
                JournalEvent.SCHEMA_VERSION,
                "event-" + sequence,
                sequence,
                1,
                type,
                "run",
                "turn",
                true,
                JsonUtils.getJsonCodec().toJson(facts));
    }
}
