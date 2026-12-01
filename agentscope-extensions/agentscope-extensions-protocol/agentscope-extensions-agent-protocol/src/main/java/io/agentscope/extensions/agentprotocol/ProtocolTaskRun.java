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
package io.agentscope.extensions.agentprotocol;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.formatter.DocumentReferenceRenderer;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.subagent.protocol.RemoteAgentEvent;
import io.agentscope.harness.agent.subagent.protocol.RemoteConfirmDecision;
import io.agentscope.harness.agent.subagent.protocol.RemoteEventCodec;
import io.agentscope.harness.agent.subagent.protocol.RemoteEventType;
import io.agentscope.harness.agent.subagent.protocol.RemotePendingConfirm;
import io.agentscope.harness.agent.subagent.task.TaskStatus;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;

/**
 * One run of one task: lease renewal, cancellation, the agent call, and the pause that ends it.
 *
 * <p>This class owns everything that happens <em>while</em> an agent is executing, and nothing that
 * decides whether it may start: submission, resume and cancellation are the store's business. The
 * split matters because a run outlives the request that started it — it holds leases, schedules two
 * timers, and writes the terminal record even after the HTTP thread has returned.
 *
 * <p>Three rules shape the code here:
 *
 * <ul>
 *   <li><b>Losing the lease stops the run.</b> Continuing would make this instance a second owner;
 *       the registry may already have handed the task to someone else.
 *   <li><b>A cancellation is cooperative.</b> The intent is read from the registry, both on every
 *       agent event (fast path) and on a timer (the guarantee), because an agent parked in one long
 *       tool call emits nothing.
 *   <li><b>Only the winner publishes a terminal event.</b> A transition that did not land means
 *       another actor already settled the task, so its event stream is theirs.
 * </ul>
 */
final class ProtocolTaskRun {

    private static final Logger log = LoggerFactory.getLogger(ProtocolTaskRun.class);

    private final AgentFactory agentFactory;
    private final AgentProtocolEventBus eventBus;
    private final AgentProtocolProperties properties;
    private final List<RuntimeContextCustomizer> runtimeContextCustomizers;
    private final ProtocolTaskRunRegistry runRegistry;
    private final ProtocolTaskContextStore contextStore;
    private final ProtocolTaskRecords records;
    private final ExecutorService executor;
    private final ScheduledExecutorService leaseHeartbeat;
    private final ScheduledExecutorService cancelWatcher;
    private final Duration leaseTtl;
    private final Duration heartbeatInterval;
    private final long cancelCheckIntervalMs;
    private final Duration runTimeout;

    ProtocolTaskRun(
            AgentFactory agentFactory,
            AgentProtocolEventBus eventBus,
            AgentProtocolProperties properties,
            List<RuntimeContextCustomizer> runtimeContextCustomizers,
            ProtocolTaskRunRegistry runRegistry,
            ProtocolTaskContextStore contextStore,
            ProtocolTaskRecords records,
            ExecutorService executor,
            ScheduledExecutorService leaseHeartbeat,
            ScheduledExecutorService cancelWatcher,
            Duration leaseTtl,
            Duration heartbeatInterval,
            long cancelCheckIntervalMs,
            Duration runTimeout) {
        this.agentFactory = agentFactory;
        this.eventBus = eventBus;
        this.properties = properties;
        this.runtimeContextCustomizers =
                runtimeContextCustomizers == null ? List.of() : runtimeContextCustomizers;
        this.runRegistry = runRegistry;
        this.contextStore = contextStore;
        this.records = records;
        this.executor = executor;
        this.leaseHeartbeat = leaseHeartbeat;
        this.cancelWatcher = cancelWatcher;
        this.leaseTtl = leaseTtl;
        this.heartbeatInterval = heartbeatInterval;
        this.cancelCheckIntervalMs = cancelCheckIntervalMs;
        this.runTimeout =
                runTimeout == null || runTimeout.isNegative() ? Duration.ZERO : runTimeout;
    }

    /** Hands the run to the executor; the caller has already acquired the leases it passes in. */
    void schedule(
            String taskId,
            String agentId,
            String input,
            ProtocolTaskContext submitCtx,
            List<ConfirmResult> confirmResults,
            List<ProtocolTaskLease> leases,
            String sessionId) {
        executor.execute(
                () -> run(taskId, agentId, input, submitCtx, confirmResults, leases, sessionId));
    }

    private void run(
            String taskId,
            String agentId,
            String input,
            ProtocolTaskContext submitCtx,
            List<ConfirmResult> confirmResults,
            List<ProtocolTaskLease> leases,
            String sessionId) {
        Thread runThread = Thread.currentThread();
        AtomicBoolean leaseLost = new AtomicBoolean(false);
        ScheduledFuture<?> heartbeat =
                leaseHeartbeat.scheduleAtFixedRate(
                        () -> renewLeases(leases, leaseLost, runThread),
                        heartbeatInterval.toMillis(),
                        heartbeatInterval.toMillis(),
                        TimeUnit.MILLISECONDS);
        ScheduledFuture<?> cancelPoll =
                cancelCheckIntervalMs > 0
                        ? cancelWatcher.scheduleWithFixedDelay(
                                () -> pollCancellation(taskId, runThread),
                                cancelCheckIntervalMs,
                                cancelCheckIntervalMs,
                                TimeUnit.MILLISECONDS)
                        : null;
        runRegistry.bindCancelHandler(ProtocolTaskLeases.taskKey(taskId), runThread::interrupt);
        try {
            if (runRegistry.isCancelled(ProtocolTaskLeases.taskKey(taskId))) {
                log.debug("Protocol task {} was cancelled before it started", taskId);
                records.update(taskId, TaskStatus.CANCELLED, null, null, agentId, false, null);
                eventBus.complete(taskId);
                contextStore.clear(taskId);
                return;
            }
            if (!records.updateRunning(taskId, agentId)) {
                // Another writer settled the record between submit's terminal check and this call —
                // typically /cancel, or the read-side repair. Running anyway would spend a model
                // call and produce tool side effects nobody can undo, so stop before the agent is
                // created. The record and its event stream already belong to the winner.
                log.debug("Protocol task {} was settled before it started; not running it", taskId);
                return;
            }
            throwIfCancelled(taskId, null);
            AgentRequest request =
                    new AgentRequest(
                            taskId,
                            agentId,
                            input,
                            submitCtx.userId(),
                            submitCtx.parentSessionId(),
                            confirmResults != null,
                            submitCtx.raw());
            RuntimeContext ctx = buildRuntimeContext(request, sessionId);

            Msg.Builder msgBuilder =
                    Msg.builder().role(MsgRole.USER).textContent(input != null ? input : "");
            if (confirmResults != null && !confirmResults.isEmpty()) {
                Map<String, Object> meta = new HashMap<>();
                meta.put(Msg.METADATA_CONFIRM_RESULTS, confirmResults);
                msgBuilder.metadata(meta);
            }
            Msg msg = msgBuilder.build();

            HarnessAgent agent = agentFactory.create(request);
            if (agent == null) {
                throw new IllegalStateException(
                        "AgentFactory returned no agent for agent_id=" + agentId);
            }
            applyParentDenyRules(agent, ctx, submitCtx.denyRules());
            AtomicReference<Msg> resultRef = new AtomicReference<>();
            String detail = submitCtx.detail();
            AtomicLong lastCancelCheck = new AtomicLong();

            Flux<AgentEvent> events =
                    agent.streamEvents(msg, ctx)
                            .doOnNext(
                                    event -> {
                                        if (event instanceof AgentResultEvent resultEvent) {
                                            resultRef.set(resultEvent.getResult());
                                        }
                                        throwIfCancelled(taskId, lastCancelCheck);
                                        if (leaseLost.get()) {
                                            throw new LeaseLostException();
                                        }
                                        if (!properties.isStreamingEnabled()) {
                                            return;
                                        }
                                        RemoteEventCodec.fromAgentEvent(event)
                                                .filter(
                                                        dto ->
                                                                RemoteEventCodec.matchesDetail(
                                                                        dto, detail))
                                                .ifPresent(
                                                        dto -> {
                                                            dto.setAgentId(agentId);
                                                            eventBus.publish(taskId, dto);
                                                        });
                                    });
            if (runTimeout.isZero()) {
                events.blockLast();
            } else {
                events.blockLast(runTimeout);
            }

            throwIfCancelled(taskId, null);

            Msg reply = resultRef.get();
            if (reply != null
                    && reply.getGenerateReason() == GenerateReason.PERMISSION_ASKING
                    && properties.isHitlEnabled()) {
                List<RemotePendingConfirm> pending = extractPendingConfirms(reply);
                // The pause becomes visible before the leases are handed back. A submission that
                // arrives in between is then rejected twice over — by the session lease while this
                // run still holds it, and by the record once it is released — so no new turn can
                // start in a session whose pause is still being written.
                boolean paused = records.markAwaitingConfirm(taskId, pending);
                releaseRun(taskId, leases, heartbeat, cancelPoll);
                if (paused && records.stillAwaitingConfirm(taskId)) {
                    // A cancel may have landed while this run was unwinding; it already wrote the
                    // terminal record, so announcing a pause now would be stale.
                    RemoteAgentEvent require = new RemoteAgentEvent();
                    require.setType(RemoteEventType.REQUIRE_CONFIRM);
                    require.setAgentId(agentId);
                    require.setPendingConfirms(pending);
                    require.setStatus("awaiting_confirm");
                    eventBus.publish(taskId, require);
                }
                return;
            }

            // The task result is a string, so a delivered document cannot travel as a block;
            // render a reference instead of storing an empty reply.
            String text = DocumentReferenceRenderer.renderMessageText(reply);
            if (!records.update(taskId, TaskStatus.COMPLETED, text, null, agentId, false, null)) {
                // A concurrent cancellation already won the terminal transition. Its event stream
                // and status are authoritative; a late success event must not be published.
                return;
            }
            publishStatus(taskId, agentId, "success", null);
            eventBus.complete(taskId);
            return;
        } catch (Exception e) {
            if (isCancellation(taskId, e)) {
                // cancel() already wrote the terminal record and closed the stream; a run that
                // unwinds afterwards must not turn CANCELLED into FAILED.
                log.debug("Protocol task {} stopped after cancellation", taskId);
                contextStore.clear(taskId);
                eventBus.complete(taskId);
                return;
            }
            if (leaseLost.get() || e instanceof LeaseLostException) {
                // Another instance took the task over. Stop quietly instead of writing state or
                // closing the event stream that now belongs to the new owner; a task nobody took
                // over is settled by the read-side repair in findRepaired(...).
                log.warn("Protocol task {} stopped because its run lease was taken over", taskId);
                return;
            }
            log.warn("Protocol task {} failed", taskId, e);
            failTask(taskId, agentId, describe(e));
            throw new RuntimeException(e);
        } catch (Error e) {
            // A JVM-level failure (linkage, out of memory, stack overflow) bypasses the branch
            // above. The record still has to reach a terminal state: otherwise /wait blocks until
            // its own timeout and the id stays re-submittable while nothing is running.
            log.error("Protocol task {} failed with {}", taskId, e.toString(), e);
            failTask(taskId, agentId, describe(e));
            throw e;
        } finally {
            // The run thread returns to a pooled executor: never leak a cancellation interrupt.
            Thread.interrupted();
            releaseRun(taskId, leases, heartbeat, cancelPoll);
        }
    }

    /** Writes the terminal FAILED record and closes the event stream for {@code taskId}. */
    private void failTask(String taskId, String agentId, String err) {
        if (!records.update(taskId, TaskStatus.FAILED, null, err, agentId, false, null)) {
            return;
        }
        RemoteAgentEvent error = new RemoteAgentEvent();
        error.setType(RemoteEventType.RUN_ERROR);
        error.setAgentId(agentId);
        error.setError(err);
        error.setStatus("error");
        eventBus.publish(taskId, error);
        eventBus.complete(taskId);
    }

    private static String describe(Throwable error) {
        return error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
    }

    /** Signals that this run must stop because another instance now owns the task. */
    private static final class LeaseLostException extends RuntimeException {
        LeaseLostException() {
            super("run lease was taken over", null, false, false);
        }
    }

    private void releaseRun(
            String taskId,
            List<ProtocolTaskLease> leases,
            ScheduledFuture<?> heartbeat,
            ScheduledFuture<?> cancelPoll) {
        if (heartbeat != null) {
            heartbeat.cancel(false);
        }
        if (cancelPoll != null) {
            cancelPoll.cancel(false);
        }
        if (leases == null || leases.isEmpty()) {
            runRegistry.unbindCancelHandler(ProtocolTaskLeases.taskKey(taskId));
            return;
        }
        ProtocolTaskLease taskLease = leases.get(0);
        boolean stillOwner =
                runRegistry
                        .find(ProtocolTaskLeases.taskKey(taskId))
                        .map(current -> current.leaseId().equals(taskLease.leaseId()))
                        .orElse(false);
        if (stillOwner) {
            // The handler slot is per task id and process-local: only the current owner may clear
            // it, or a lease that moved to another run in this JVM loses its interrupt hook.
            runRegistry.unbindCancelHandler(ProtocolTaskLeases.taskKey(taskId));
        }
        for (ProtocolTaskLease lease : leases) {
            runRegistry.release(lease);
        }
    }

    /**
     * Renews the lease and, when the registry reports it as no longer held, stops the run.
     *
     * <p>Continuing after that point makes this instance a second owner: the registry may already
     * have handed the task to another instance, so both would act on the same task. Stopping is
     * therefore mandatory, not advisory — the interface contract of {@link
     * ProtocolTaskRunRegistry#renew} carries the same rule.
     *
     * <p>A registry <em>failure</em> is not ownership loss: the lease may still be ours once the
     * registry recovers, so that case only logs.
     */
    private void renewLeases(
            List<ProtocolTaskLease> leases, AtomicBoolean leaseLost, Thread runThread) {
        for (ProtocolTaskLease lease : leases) {
            try {
                if (!runRegistry.renew(lease, leaseTtl)) {
                    leaseLost.set(true);
                    log.warn(
                            "Lost the run lease {}; stopping this run so the new owner is the only"
                                    + " writer",
                            lease.taskId());
                    runThread.interrupt();
                    return;
                }
            } catch (RuntimeException e) {
                log.warn("Failed to renew the run lease {}", lease.taskId(), e);
            }
        }
    }

    /**
     * Stops the run when a cancellation intent becomes visible, without waiting for the next agent
     * event.
     *
     * <p>{@link #throwIfCancelled} is the fast path: it reacts on the event that arrives right after
     * a cancellation. This poll is the guarantee behind it. An agent parked in one long tool call
     * emits no event, so nothing would read the intent until that call returns — and a cancellation
     * that only lands minutes later is indistinguishable from a lost request.
     *
     * <p>The intent travels through {@link ProtocolTaskRunRegistry}, so with a shared registry this
     * is one read per interval per running task — the reason {@code cancel-check-interval-ms} may be
     * set to a non-positive value to disable the poll entirely. A registry failure is logged and
     * retried on the next tick: an exception escaping a fixed-delay task cancels the schedule, which
     * would silently disable cancellation for the rest of the run.
     */
    private void pollCancellation(String taskId, Thread runThread) {
        try {
            if (runRegistry.isCancelled(ProtocolTaskLeases.taskKey(taskId))) {
                runThread.interrupt();
            }
        } catch (RuntimeException e) {
            log.debug("Cancellation poll failed for task {}", taskId, e);
        }
    }

    /**
     * Trades an interrupt for a cooperative stop: a shared registry answers over the network, so a
     * positive interval throttles the intent read. With polling disabled, every event boundary is
     * still a fast path; this keeps cross-instance cancellation safe for callers that accept the
     * extra read per event.
     */
    private void throwIfCancelled(String taskId, AtomicLong lastCancelCheck) {
        if (lastCancelCheck != null) {
            if (cancelCheckIntervalMs <= 0) {
                checkCancelled(taskId);
                return;
            }
            long now = System.currentTimeMillis();
            long last = lastCancelCheck.get();
            if (now - last < cancelCheckIntervalMs || !lastCancelCheck.compareAndSet(last, now)) {
                return;
            }
        }
        checkCancelled(taskId);
    }

    private void checkCancelled(String taskId) {
        if (runRegistry.isCancelled(ProtocolTaskLeases.taskKey(taskId))) {
            throw new CancellationException("task cancelled: " + taskId);
        }
    }

    private boolean isCancellation(String taskId, Throwable error) {
        if (runRegistry.isCancelled(ProtocolTaskLeases.taskKey(taskId))) {
            return true;
        }
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof CancellationException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Builds the agent's runtime context for one run: session/user identity, the caller's {@code
     * context.attributes} under {@link AgentProtocolConstants#RUNTIME_CONTEXT_ATTRIBUTES_KEY}, and
     * whatever the registered {@link RuntimeContextCustomizer}s add on top.
     *
     * <p>The session id is the one resolved at submission time, which is the task id unless the
     * submission continued another task; either way the session decides which stored conversation
     * the agent loads, so this is the single place where a continuation takes effect.
     *
     * <p>That value is written again <em>after</em> the customizers run. Session ownership was
     * registered and the round lease was taken on it at submission time, so letting a customizer
     * replace it here would point the lock at one session while the run writes another — a
     * concurrency hole with no failing call to notice. A caller that needs a different session
     * names it in {@code context.session_id} at submission, where ownership can be registered too.
     *
     * <p>Attributes stay behind a single namespaced key by default so that no caller-supplied name
     * can shadow a key the framework reads (e.g. {@code agentId}); promoting individual attributes
     * to their own keys is an explicit opt-in through a customizer.
     */
    private RuntimeContext buildRuntimeContext(AgentRequest request, String sessionId) {
        RuntimeContext.Builder builder = RuntimeContext.builder().sessionId(sessionId);
        if (request.userId() != null) {
            builder.userId(request.userId());
        }
        Map<String, Object> attributes = request.attributes();
        if (!attributes.isEmpty()) {
            builder.put(AgentProtocolConstants.RUNTIME_CONTEXT_ATTRIBUTES_KEY, attributes);
        }
        for (RuntimeContextCustomizer customizer : runtimeContextCustomizers) {
            customizer.customize(request, builder);
        }
        builder.sessionId(sessionId);
        return builder.build();
    }

    private static void applyParentDenyRules(
            HarnessAgent agent, RuntimeContext ctx, List<PermissionRule> rules) {
        if (rules == null || rules.isEmpty()) {
            return;
        }
        PermissionContextState current = agent.getPermissionContext(ctx);
        agent.replacePermissionContext(ctx, current.withAddedRules(rules));
    }

    private void publishStatus(String taskId, String agentId, String status, String error) {
        RemoteAgentEvent evt = new RemoteAgentEvent();
        evt.setType(RemoteEventType.STATUS);
        evt.setAgentId(agentId);
        evt.setStatus(status);
        evt.setError(error);
        eventBus.publish(taskId, evt);
    }

    private static List<RemotePendingConfirm> extractPendingConfirms(Msg reply) {
        List<RemotePendingConfirm> pending = new ArrayList<>();
        for (ToolUseBlock block : reply.getContentBlocks(ToolUseBlock.class)) {
            if (block.getState() == ToolCallState.ASKING) {
                pending.add(
                        new RemotePendingConfirm(
                                block.getId(),
                                block.getName(),
                                ProtocolJson.toJsonQuiet(block.getInput())));
            }
        }
        if (pending.isEmpty()) {
            // Fall back to all tool uses if state wasn't stamped
            for (ToolUseBlock block : reply.getContentBlocks(ToolUseBlock.class)) {
                pending.add(
                        new RemotePendingConfirm(
                                block.getId(),
                                block.getName(),
                                ProtocolJson.toJsonQuiet(block.getInput())));
            }
        }
        return pending;
    }

    /** Rebuilds the tool calls a resume decision applies to, from the record's pending list. */
    List<ConfirmResult> toConfirmResults(
            List<RemotePendingConfirm> pending, List<RemoteConfirmDecision> decisions) {
        Map<String, RemoteConfirmDecision> byId = new HashMap<>();
        if (decisions != null) {
            for (RemoteConfirmDecision d : decisions) {
                if (d.getToolCallId() != null) {
                    byId.put(d.getToolCallId(), d);
                }
            }
        }
        List<ConfirmResult> results = new ArrayList<>();
        for (RemotePendingConfirm p : pending) {
            RemoteConfirmDecision decision = byId.get(p.getToolCallId());
            boolean approved = decision != null && decision.isApproved();
            Map<String, Object> input = ProtocolJson.parseInputQuiet(p.getToolInputJson());
            ToolUseBlock toolCall =
                    ToolUseBlock.builder()
                            .id(p.getToolCallId())
                            .name(p.getToolName())
                            .input(input)
                            .build();
            results.add(
                    new ConfirmResult(
                            approved,
                            toolCall,
                            null,
                            decision == null ? null : decision.getReason()));
        }
        return results;
    }
}
