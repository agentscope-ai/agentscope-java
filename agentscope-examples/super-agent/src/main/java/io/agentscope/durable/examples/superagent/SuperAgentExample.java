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
package io.agentscope.durable.examples.superagent;

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTurn;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.SessionStreamEvent;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.subagent.AsyncSubagent;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** A customer service ticket, a finance follow-up and four independently scheduled coding workers. */
@SpringBootApplication
public class SuperAgentExample {
    static final String TICKET_NO = "CS-0317";
    private static final SessionKey TICKET = new SessionKey("customer-service", TICKET_NO);
    static final String FINANCE =
            "Keep the CSV column names and order. Month-end reads columns by position.";
    static final String DRAFT = "Row count restored. Waiting for finance before review.";
    static final String READY = "Customer service ticket " + TICKET_NO + ": candidate verified. ";
    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    public static void main(String[] args) throws Exception {
        try (var app =
                new SpringApplicationBuilder(SuperAgentExample.class)
                        .web(WebApplicationType.NONE)
                        .run(args)) {
            var env = app.getEnvironment();
            var directory =
                    Path.of(
                            env.getProperty(
                                    "durable.super-agent.data-directory", "./super-agent-data"));
            var phase = env.getProperty("durable.super-agent.phase", "dispatch");
            System.out.println(
                    run(
                            directory,
                            phase,
                            env.getProperty("durable.super-agent.job-id"),
                            env.getProperty("durable.super-agent.turn-id")));
        }
    }

    static String run(Path directory, String phase) throws Exception {
        return run(directory, phase, null, null);
    }

    static String run(Path directory, String phase, String jobId, String turnId) throws Exception {
        var router = definition(directory);
        try (var backend = LocalBackend.open(directory.resolve("backend"));
                var runtime =
                        DurableRuntime.builder()
                                .backend(backend)
                                .harness(AgentScopeAdapter.forHarness(router))
                                .build()) {
            return switch (phase) {
                case "dispatch", "steer" -> dispatch(runtime, phase.equals("steer"));
                case "resume" -> observeUntil(runtime, READY);
                case "draft" -> {
                    openTicket(runtime);
                    yield observeUntil(runtime, DRAFT);
                }
                case "finance" -> {
                    runtime.getSession(TICKET).submit("finance:msg-1755", FINANCE);
                    yield observeUntil(runtime, READY);
                }
                case "jobs" -> TicketJobs.list(runtime.getSession(TICKET).mainThread());
                case "revise" -> {
                    var receipt =
                            TicketJobs.revise(
                                    runtime.getSession(TICKET).mainThread(), jobId, turnId);
                    System.out.println("Revision accepted: " + receipt.child().turnId());
                    yield observeUntil(runtime, READY);
                }
                default -> throw new IllegalArgumentException("Unknown ticket phase " + phase);
            };
        }
    }

    static HarnessAgent.Definition definition(Path directory) {
        var repo = new OrderExport(directory.resolve(TICKET_NO));
        return HarnessAgent.definition(
                        "orders-router",
                        "v1",
                        () ->
                                harness(directory, "router", "start_job", "get_job", "update_job")
                                        .sysPrompt(
                                                "Investigate the merchant's order export and report"
                                                        + " the reviewed candidate on ticket "
                                                        + TICKET_NO
                                                        + "."))
                .subagents(
                        List.of(
                                worker(
                                        directory,
                                        "reproduce",
                                        "Measure the reported CSV row loss",
                                        ignored -> repo.reproduce()),
                                worker(
                                        directory,
                                        "compatibility",
                                        "Read the historical finance CSV header",
                                        ignored -> repo.financeHeader()),
                                worker(
                                        directory,
                                        "fix",
                                        "Repair the local export query using both reports",
                                        repo::fix),
                                worker(
                                        directory,
                                        "review",
                                        "Verify the candidate revision and the finance contract",
                                        repo::review)));
    }

    @FunctionalInterface
    private interface Work {
        String apply(String task) throws Exception;
    }

    private static AsyncSubagent worker(
            Path directory, String name, String description, Work work) {
        return SubagentDeclaration.async(
                name,
                description,
                () -> {
                    var tools = new Toolkit();
                    tools.registerAgentTool(businessTool(name, description, work));
                    return harness(directory, name, name).sysPrompt(description).toolkit(tools);
                });
    }

    private static ToolBase businessTool(String name, String description, Work work) {
        Map<String, Object> schema =
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of("task", Map.of("type", "string")),
                        "required",
                        List.of("task"));
        return new ToolBase(
                ToolBase.builder()
                        .name(name)
                        .description(description)
                        .readOnly(!name.equals("fix"))
                        .inputSchema(schema)) {
            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                String task = (String) param.getInput().get("task");
                return Mono.fromCallable(() -> ToolResultBlock.text(work.apply(task)))
                        .subscribeOn(Schedulers.boundedElastic());
            }
        };
    }

    private static HarnessAgent.Builder harness(
            Path directory, String name, String... allowedTools) {
        Path workspace = directory.resolve("workspaces").resolve(name);
        try {
            Files.createDirectories(workspace);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        var permissions = PermissionContextState.builder().mode(PermissionMode.DONT_ASK);
        for (var tool : allowedTools)
            permissions.addAllowRule(
                    tool, new PermissionRule(tool, null, PermissionBehavior.ALLOW, TICKET_NO));
        return HarnessAgent.builder()
                .name(name)
                .model(new TicketModel(name))
                .stateStore(new InMemoryAgentStateStore())
                .workspace(workspace)
                .disableFilesystemTools()
                .disableShellTool()
                .disableWebTools()
                .disableSubagents()
                .permissionContext(permissions.build());
    }

    private static DurableTurn openTicket(DurableRuntime runtime) {
        var ticket = runtime.createSession(TICKET, "orders-router");
        return ticket.submit(
                "support:ticket-created:" + TICKET_NO,
                "A merchant exported 1001 orders but the CSV contains only 1000."
                        + " Investigate.");
    }

    private static String dispatch(DurableRuntime runtime, boolean steer) throws Exception {
        var opened = openTicket(runtime);
        var ticket = runtime.getSession(TICKET);
        DurableTurn finance;
        if (steer) {
            // Advance the Router to its first tool calls, keeping the first Turn active.
            runtime.tick(opened.threadKey());
            opened.steer("finance:msg-1755", FINANCE);
            finance = opened;
        } else {
            finishRouterTurn(runtime, opened);
            finance = ticket.submit("finance:msg-1755", FINANCE);
        }
        finishRouterTurn(runtime, finance);
        System.out.printf(
                "Ticket Turn %s, finance via %s on Turn %s%n",
                opened.turnId(), steer ? "steer" : "submit", finance.turnId());
        return "Customer service ticket "
                + TICKET_NO
                + ": "
                + ticket.mainThread().listJobs(null, null, 10).items().size()
                + " jobs recorded. Router answered finance: "
                + finance.result().output().path("content").path(0).path("text").asText();
    }

    // Drive just the parent in this phase so the demonstration can stop at a reproducible restart
    // point.
    private static void finishRouterTurn(DurableRuntime runtime, DurableTurn turn)
            throws Exception {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!turn.status().status().terminal() && System.nanoTime() < deadline) {
            runtime.tick(turn.threadKey());
            if (runtime.lastFailure(turn.threadKey()) != null)
                throw new IllegalStateException(
                        "Router execution failed", runtime.lastFailure(turn.threadKey()));
        }
        if (turn.status().status() != TurnStatus.SUCCEEDED)
            throw new IllegalStateException("Router did not finish: " + turn.status());
    }

    private static String observeUntil(DurableRuntime runtime, String expected) throws Exception {
        var ticket = runtime.getSession(TICKET);
        var result = new CompletableFuture<String>();
        // The CLI subscribes to durable facts. The completion delivery itself wakes the Router.
        try (var observer =
                ticket.subscribeEvents(
                        EventStreamOptions.defaults(),
                        event -> {
                            if (event instanceof SessionStreamEvent.SnapshotReset reset) {
                                reset.snapshot()
                                        .turns()
                                        .forEach(turn -> observe(turn, expected, result));
                            } else if (event instanceof SessionStreamEvent.Committed committed) {
                                var change = committed.event();
                                if (change.type().equals("turn.succeeded")
                                        || change.type().equals("turn.failed"))
                                    observe(
                                            ticket.getThread(change.threadId())
                                                    .getTurn(change.turnId())
                                                    .status(),
                                            expected,
                                            result);
                            }
                        })) {
            runtime.start();
            return result.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        }
    }

    private static void observe(TurnView turn, String expected, CompletableFuture<String> result) {
        if (turn.status() == TurnStatus.FAILED) {
            result.completeExceptionally(new IllegalStateException(turn.error()));
            return;
        }
        if (turn.status() != TurnStatus.SUCCEEDED) return;
        String text = turn.output().path("content").path(0).path("text").asText();
        if (turn.parent() != null) {
            var report = DurableJson.parse(text);
            System.out.printf(
                    "[%s] Worker %s [%s] Job %s Turn %s returned %s%n",
                    turn.thread().session().sessionId(),
                    report.required("worker").asText(),
                    turn.thread().threadId(),
                    turn.parent().executionId(),
                    turn.turnId(),
                    report.required("value").asText());
        } else if (text.startsWith(expected)) {
            result.complete(text);
        }
    }
}
