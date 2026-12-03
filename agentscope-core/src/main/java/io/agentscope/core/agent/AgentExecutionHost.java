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
package io.agentscope.core.agent;

import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.state.AgentState;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Invocation-scoped cooperation with an execution host. Core owns its loop; the host coordinates
 * persistent input and control at native boundaries and can resume finalization. State and facts
 * still commit through the configured native journal, which can share the host's transaction.
 * Implementations must keep blocking storage work off reactive event-loop threads.
 */
public interface AgentExecutionHost {
    /**
     * Cooperative stop at a recoverable boundary. Core records a suspended invocation instead of
     * reporting a failure or synthesizing interrupted tool results. The host owns task policy.
     */
    final class Paused extends RuntimeException {
        public Paused() {
            super("Invocation paused by execution host", null, false, false);
        }
    }

    enum Boundary {
        REASONING,
        MODEL,
        ACTING,
        FINALIZATION
    }

    /** Whether the host has fixed recovery state independently of the native start record. */
    default boolean defersInvocationStart() {
        return false;
    }

    /** Stages invocation startup with the first durable effect when supported by the host. */
    default Mono<Void> startInvocation(
            InvocationRecorder recorder, List<Msg> input, AgentState state) {
        return recorder.start(input, state, defersInvocationStart());
    }

    /** Runs a blocking preparation read outside of reactive event-loop threads. */
    default <T> Mono<T> blockingPreparation(String queueStage, Callable<T> action) {
        return Mono.fromCallable(action).subscribeOn(Schedulers.boundedElastic());
    }

    /** Measures synchronous preparation work on the current execution thread. */
    default <T> T measurePreparation(String stage, Supplier<T> action) {
        return action.get();
    }

    /** Runs before a new phase starts; input applied at REASONING enters the next model context. */
    default Mono<Void> beforeBoundary(Boundary boundary, RuntimeContext context, AgentState state) {
        return Mono.empty();
    }

    /** Tool arguments and additional constraints prepared before native permission evaluation. */
    record ToolPlan(List<ToolUseBlock> calls, Set<String> confirm, Set<String> denied) {
        public ToolPlan {
            calls = List.copyOf(calls);
            confirm = Set.copyOf(confirm);
            denied = Set.copyOf(denied);
        }
    }

    default Mono<ToolPlan> prepareTools(
            RuntimeContext context, AgentState state, List<ToolUseBlock> granted) {
        return Mono.just(new ToolPlan(granted, Set.of(), Set.of()));
    }

    /** The result that should enter the native conversation after execution. */
    default Mono<ToolResultBlock> normalizeToolResult(
            RuntimeContext context, ToolUseBlock call, ToolResultBlock result) {
        return Mono.just(result);
    }

    /** A previously produced reply whose finalization must resume, or null for ordinary execution. */
    default Msg resumeResult() {
        return null;
    }

    /**
     * Prepare, run or restore finalization while the recorder and authorization are live. The host
     * can persist the reply before invoking the continuation, which checks the FINALIZATION boundary
     * before executing finish middleware. Throwing {@link Paused} must preserve a recovery position.
     */
    Mono<Void> finish(RuntimeContext context, Msg result, Supplier<Mono<Void>> continuation);
}
