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

import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolValidator;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.AppliedResult;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.EventInput;
import io.agentscope.durable.DurableTypes.Frame;
import io.agentscope.durable.DurableTypes.JournalAppend;
import io.agentscope.durable.DurableTypes.PhaseChanges;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.DurableTypes.ToolExecution;
import io.agentscope.durable.DurableTypes.ToolPhase;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.TransactionalSessionBackend;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Advances one admitted tool phase on the owning Turn's lease. */
final class ToolPhaseRunner {
    private ToolPhaseRunner() {}

    static void advance(
            HarnessContext context,
            JournalAppend journal,
            DurableTool tool,
            ToolUseBlock call,
            ToolPhase previous) {
        var frame = context.initialFrame();
        var control = context.verifyControl();
        if (control.cancellationRequested()
                || control.status() == TurnStatus.PAUSING
                || context.draining()) return;
        var waiting = previous == null ? null : previous.waiting();
        var signal =
                waiting == null
                        ? null
                        : frame.signals().stream()
                                .filter(item -> waiting.matches(item.key()))
                                .findFirst()
                                .orElse(null);
        if (waiting != null
                && signal == null
                && (waiting.deadline() == 0 || frame.now() < waiting.deadline())) {
            // A mixed batch may return to this call after another interaction changed the Turn
            // wait.
            context.commit(
                    new Commit(
                            "phase-wait:" + UUID.randomUUID(),
                            control.revision(),
                            null,
                            List.of(),
                            List.of(),
                            List.of(),
                            List.of(),
                            TurnStatus.WAITING,
                            waiting,
                            null,
                            null,
                            journal));
            return;
        }
        var operation = completedOperation(frame, previous);
        var args = DurableJson.value(call.getInput());
        var phase = previous == null ? "start" : previous.phase();
        var ctx =
                new DurableTool.Context(
                        context,
                        call.getId(),
                        phase,
                        args,
                        previous == null ? null : previous.checkpoint(),
                        signal,
                        waiting != null && signal == null,
                        operation == null ? null : operation.result());
        String invalid =
                ToolValidator.validateInput(args.toString(), tool.schema().getParameters());
        var decision = invalid == null ? tool.advance(ctx) : DurableTool.fail(invalid);
        ToolPhase next;
        List<ToolCall> intents = List.of();
        if (decision instanceof DurableTool.Await park)
            next =
                    new ToolPhase(
                            tool.binding(), park.phase(), park.checkpoint(), park.waiting(), null);
        else if (decision instanceof DurableTool.Continue step)
            next = new ToolPhase(tool.binding(), step.phase(), step.checkpoint(), null, null);
        else if (decision instanceof DurableTool.Call effect) {
            var target = tool.operation(effect.operation());
            // A delegated Agent can only introduce an effect permitted by its inherited policy.
            var policy = frame.delegationPolicy();
            if (policy != null
                    && (policy.readOnly()
                            || policy.denyRules().stream()
                                    .anyMatch(rule -> rule.toolName().equals(target.name()))))
                throw new DurableException(
                        DurableException.Code.INVALID, "Delegation does not permit this operation");
            String childId = "phase-op:" + DurableJson.hash(List.of(call.getId(), effect.slot()));
            if (frame.tools().stream()
                    .anyMatch(item -> item.request().call().callId().equals(childId)))
                throw new IllegalArgumentException("Operation slot already used: " + effect.slot());
            var child =
                    new ToolCall(
                            childId,
                            target.executor(),
                            target.name(),
                            effect.arguments(),
                            target.digest(),
                            null,
                            null,
                            call.getId());
            intents = List.of(child);
            next =
                    new ToolPhase(
                            tool.binding(),
                            effect.phase(),
                            effect.checkpoint(),
                            null,
                            null,
                            TransactionalSessionBackend.executionId(
                                    ctx.thread(), ctx.turnId(), childId));
        } else
            next =
                    new ToolPhase(
                            tool.binding(),
                            phase,
                            null,
                            null,
                            ((DurableTool.Complete) decision).result());
        var status =
                next.waiting() == null && next.executionId() == null
                        ? TurnStatus.RUNNING
                        : TurnStatus.WAITING;
        String commitId = "phase:" + UUID.randomUUID();
        var progress = new LinkedHashMap<String, Object>();
        progress.put("callId", call.getId());
        progress.put("phase", next.phase());
        progress.put(
                "status",
                next.result() != null
                        ? (next.result().error() ? "FAILED" : "SUCCEEDED")
                        : status.name());
        progress.put("phaseWait", next.waiting());
        context.commit(
                new Commit(
                        commitId,
                        control.revision(),
                        null,
                        intents,
                        operation == null
                                ? List.of()
                                : List.of(
                                        new AppliedResult(operation.request().executionId(), null)),
                        signal == null ? List.of() : List.of(signal.id()),
                        List.of(
                                new EventInput(
                                        commitId,
                                        "tool.call.updated",
                                        DurableJson.value(progress))),
                        status,
                        next.waiting(),
                        null,
                        null,
                        journal,
                        null,
                        List.of(),
                        new PhaseChanges(Map.of(call.getId(), next), ctx.writes())));
    }

    private static ToolExecution completedOperation(Frame frame, ToolPhase previous) {
        if (previous == null || previous.executionId() == null) return null;
        var operation =
                frame.tools().stream()
                        .filter(item -> previous.executionId().equals(item.request().executionId()))
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        new DurableException(
                                                DurableException.Code.CONFLICT,
                                                "Missing tool phase execution"));
        if (!operation.result().state().terminal() || operation.applied())
            throw new DurableException(
                    DurableException.Code.CONFLICT, "Phase execution is not ready for application");
        return operation;
    }
}
