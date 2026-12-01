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
package io.agentscope.harness.agent.coordination;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.AgentExecutionHost;
import io.agentscope.core.agent.ExecutionIdentity;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/** A recorded intent stops the matching turn at a boundary, and nothing else. */
class CancelAwareExecutionHostTest {

    private static final String GATE = "session-1";

    @Test
    @DisplayName("an intent for this run aborts the boundary")
    void matchingIntentAborts() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore();
        store.request(GATE, CancelIntent.runScoped("run-1", "user-stop", Duration.ofMinutes(5)))
                .block();
        CancelAwareExecutionHost host = new CancelAwareExecutionHost(store);

        TurnCancelledException error =
                assertThrows(
                        TurnCancelledException.class,
                        () ->
                                host.beforeBoundary(
                                                AgentExecutionHost.Boundary.REASONING,
                                                context("run-1"),
                                                null)
                                        .block());
        assertEquals(GATE, error.gateKey());
        assertEquals("user-stop", error.source());
    }

    @Test
    @DisplayName("aborting leaves a consumed marker the caller can poll")
    void abortMarksIntentConsumed() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore();
        store.request(GATE, CancelIntent.runScoped("run-1", "user-stop", Duration.ofMinutes(5)))
                .block();
        CancelAwareExecutionHost host = new CancelAwareExecutionHost(store);

        assertThrows(
                TurnCancelledException.class,
                () ->
                        host.beforeBoundary(
                                        AgentExecutionHost.Boundary.REASONING,
                                        context("run-1"),
                                        null)
                                .block());

        assertTrue(store.find(GATE).block().orElseThrow().isConsumed());
    }

    @Test
    @DisplayName("an intent fenced to another run does not touch this one")
    void otherRunIsNotAffected() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore();
        store.request(GATE, CancelIntent.runScoped("run-1", "user-stop", Duration.ofMinutes(5)))
                .block();
        CancelAwareExecutionHost host = new CancelAwareExecutionHost(store);

        host.beforeBoundary(AgentExecutionHost.Boundary.ACTING, context("run-2"), null).block();
    }

    @Test
    @DisplayName("no intent leaves the boundary untouched")
    void noIntentPasses() {
        CancelAwareExecutionHost host =
                new CancelAwareExecutionHost(new InMemoryCancelIntentStore());
        host.beforeBoundary(AgentExecutionHost.Boundary.MODEL, context("run-1"), null).block();
    }

    @Test
    @DisplayName("a session-scoped intent stops whichever run is current")
    void sessionScopedIntentMatchesAnyRun() {
        InMemoryCancelIntentStore store = new InMemoryCancelIntentStore();
        store.request(GATE, CancelIntent.sessionScoped("gateway", Duration.ofMinutes(5))).block();
        CancelAwareExecutionHost host = new CancelAwareExecutionHost(store);

        assertThrows(
                TurnCancelledException.class,
                () ->
                        host.beforeBoundary(
                                        AgentExecutionHost.Boundary.REASONING,
                                        context("run-9"),
                                        null)
                                .block());
    }

    @Test
    @DisplayName("a delegate keeps ownership of tool planning, results and finalization")
    void delegateIsForwarded() {
        RecordingHost delegate = new RecordingHost();
        CancelAwareExecutionHost host =
                new CancelAwareExecutionHost(new InMemoryCancelIntentStore(), delegate);

        host.prepareTools(context("run-1"), null, List.of()).block();
        host.normalizeToolResult(context("run-1"), null, ToolResultBlock.text("x")).block();
        host.finish(context("run-1"), Msg.builder().textContent("done").build(), () -> Mono.empty())
                .block();

        assertTrue(delegate.prepared.get());
        assertTrue(delegate.normalized.get());
        assertTrue(delegate.finished.get());
        assertEquals(delegate, host.delegate());
    }

    @Test
    @DisplayName("the gate key falls back to the session id when the gateway did not set one")
    void gateKeyFallsBackToSession() {
        RuntimeContext rc = RuntimeContext.builder().sessionId("s-42").build();
        assertEquals("s-42", CancelAwareExecutionHost.gateKey(rc));
        // No identity on the context means no fence; the intent then matches any run.
        assertNull(CancelAwareExecutionHost.runId(rc));
    }

    private static RuntimeContext context(String runId) {
        return RuntimeContext.builder()
                .sessionId(GATE)
                .put(CancelAwareExecutionHost.GATE_KEY_CONTEXT_KEY, GATE)
                .put(
                        ExecutionIdentity.CONTEXT_KEY,
                        new ExecutionIdentity("agent", GATE, "thread", null, runId))
                .build();
    }

    private static final class RecordingHost implements AgentExecutionHost {

        private final AtomicBoolean prepared = new AtomicBoolean();
        private final AtomicBoolean normalized = new AtomicBoolean();
        private final AtomicBoolean finished = new AtomicBoolean();

        @Override
        public Mono<ToolPlan> prepareTools(
                RuntimeContext context,
                io.agentscope.core.state.AgentState state,
                List<ToolUseBlock> granted) {
            prepared.set(true);
            return Mono.just(new ToolPlan(granted, Set.of(), Set.of()));
        }

        @Override
        public Mono<ToolResultBlock> normalizeToolResult(
                RuntimeContext context, ToolUseBlock call, ToolResultBlock result) {
            normalized.set(true);
            return Mono.just(result);
        }

        @Override
        public Mono<Void> finish(
                RuntimeContext context, Msg result, Supplier<Mono<Void>> continuation) {
            finished.set(true);
            return continuation.get();
        }
    }
}
