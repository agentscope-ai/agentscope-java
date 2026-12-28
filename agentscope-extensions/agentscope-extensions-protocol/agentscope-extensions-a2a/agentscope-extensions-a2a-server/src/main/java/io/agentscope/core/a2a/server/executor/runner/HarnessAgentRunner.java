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

package io.agentscope.core.a2a.server.executor.runner;

import io.agentscope.core.agent.AgentRun;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.harness.agent.HarnessAgent;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Runs each A2A request on a fresh {@link HarnessAgent}. The application must include
 * {@code agentscope-harness} and finish configuring the reusable builder before sharing it.
 *
 * <p>Pass this runner to {@link io.agentscope.core.a2a.server.AgentScopeA2aServer#builder(AgentRunner)}
 * or register it as an {@link AgentRunner} bean with the A2A Spring Boot starter.
 */
public final class HarnessAgentRunner implements AgentRunner {

    private final String name;
    private final String description;
    private final HarnessAgent.Builder builder;
    private final ConcurrentMap<String, RunningTask> running = new ConcurrentHashMap<>();

    /**
     * Supplies the AgentCard metadata separately so publishing the card does not start a Harness.
     *
     * @param name name advertised in the AgentCard
     * @param description description advertised in the AgentCard
     * @param builder configured builder used to create a new agent on each subscription
     */
    public HarnessAgentRunner(String name, String description, HarnessAgent.Builder builder) {
        this.name = Objects.requireNonNull(name, "name");
        this.description = Objects.requireNonNull(description, "description");
        this.builder = Objects.requireNonNull(builder, "builder");
    }

    @Override
    public String getAgentName() {
        return name;
    }

    @Override
    public String getAgentDescription() {
        return description;
    }

    @Override
    public Flux<AgentEvent> streamEvents(List<Msg> requestMessages, AgentRequestOptions options) {
        String taskId = Objects.requireNonNull(options.getTaskId(), "taskId");
        RuntimeContext identity = options.toRuntimeContext();
        return Flux.defer(
                () -> {
                    // Register before scheduling workspace setup so stop can find a queued task.
                    RunningTask task = new RunningTask();
                    if (running.putIfAbsent(taskId, task) != null) {
                        return Flux.error(
                                new IllegalStateException(
                                        "Agent already exists for taskId: " + taskId));
                    }
                    return run(
                                    taskId,
                                    task,
                                    requestMessages,
                                    RuntimeContext.builder(identity).build())
                            .doOnCancel(() -> running.remove(taskId, task))
                            .doOnTerminate(() -> running.remove(taskId, task));
                });
    }

    private Flux<AgentEvent> run(
            String taskId, RunningTask task, List<Msg> messages, RuntimeContext context) {
        // Both workspace setup and closing the agent (which drains background work) can block.
        return Flux.usingWhen(
                        Mono.fromCallable(builder::build),
                        agent -> {
                            // Publish the handle before checking for a stop during construction.
                            // A later stop can interrupt the handle even before its stream starts.
                            task.run = agent.prepareRun(messages, context);
                            return running.get(taskId) == task ? task.run.stream() : Flux.empty();
                        },
                        agent ->
                                Mono.fromRunnable(agent::close)
                                        .subscribeOn(Schedulers.boundedElastic()))
                .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public void stop(String taskId) {
        RunningTask task = running.remove(taskId);
        if (task != null && task.run != null) {
            task.run.interrupt();
        }
    }

    private static final class RunningTask {
        private volatile AgentRun<AgentEvent> run;
    }
}
