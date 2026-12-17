/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.sop;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.ReActAgent.ToolResume;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.UserMessage;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import reactor.core.publisher.Flux;
import reactor.util.context.Context;

/**
 * An executor or verifier called by an SOP step. A completed structured reply is carried by
 * {@link AgentResultEvent}. Resume with the same session and output schema, using the
 * reply ID from the latest confirmation or external execution request.
 *
 * <p>An interrupt without an ID signals the in-flight call for that context. A step binds a
 * paused interruption to the exact request it received, without starting another inference.
 */
public interface SopAgent {

    /** Name to attribute to a verification result. */
    String getName();

    /** Stream an attempt using a Java output type such as {@link Handover} or {@link Verdict}. */
    Flux<AgentEvent> streamEvents(SopInput input, Class<?> outputType, RuntimeContext context);

    /** Stream an attempt using a caller-supplied JSON schema. */
    Flux<AgentEvent> streamEvents(SopInput input, JsonNode outputSchema, RuntimeContext context);

    /** Adapt an existing agent. The caller retains ownership of its lifecycle. */
    static SopAgent from(ReActAgent agent) {
        return new ReActSopAgent(agent);
    }
}

/** The adapter acknowledges a reply only when its session has committed the decision. */
final class ReActSopAgent implements SopAgent {
    private final ReActAgent agent;

    ReActSopAgent(ReActAgent agent) {
        this.agent = Objects.requireNonNull(agent, "agent");
    }

    @Override
    public String getName() {
        return agent.getName();
    }

    @Override
    public Flux<AgentEvent> streamEvents(
            SopInput input, Class<?> outputType, RuntimeContext context) {
        return dispatch(
                input, context, messages -> agent.streamEvents(messages, outputType, context));
    }

    @Override
    public Flux<AgentEvent> streamEvents(
            SopInput input, JsonNode outputSchema, RuntimeContext context) {
        return dispatch(
                input, context, messages -> agent.streamEvents(messages, outputSchema, context));
    }

    private Flux<AgentEvent> dispatch(
            SopInput input, RuntimeContext context, Function<List<Msg>, Flux<AgentEvent>> stream) {
        Objects.requireNonNull(context, "context");
        if (input instanceof SopInput.Interrupt stop && stop.replyId() == null) {
            return Flux.deferContextual(
                    view -> {
                        SopEngine.Walk walk = view.getOrDefault(SopEngine.Walk.class, null);
                        if (walk == null) {
                            agent.interrupt(context);
                        } else {
                            var call = walk.call;
                            if (call != null) call.interrupt();
                        }
                        return Flux.empty();
                    });
        }
        var events = invoke(input, context, stream);
        return Flux.deferContextual(
                view -> {
                    SopEngine.Walk walk = view.getOrDefault(SopEngine.Walk.class, null);
                    if (walk == null) return events;
                    return walk.invoke(agent.getAgentId(), events);
                });
    }

    private Flux<AgentEvent> invoke(
            SopInput input, RuntimeContext context, Function<List<Msg>, Flux<AgentEvent>> stream) {
        if (input instanceof SopInput.Messages fresh) {
            return stream.apply(fresh.messages())
                    .contextWrite(
                            ctx ->
                                    ctx.delete(ReActSopAgent.class)
                                            .put(ToolResume.class, ToolResume.NONE));
        }
        if (input instanceof SopInput.Confirmations confirmations) {
            Msg reply =
                    UserMessage.builder()
                            .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, confirmations.results()))
                            .build();
            return stream.apply(List.of(reply))
                    .contextWrite(
                            ctx ->
                                    bindReply(
                                            ctx,
                                            ToolResume.CONFIRMATIONS,
                                            confirmations.replyId()));
        }
        if (input instanceof SopInput.ExternalResults external) {
            return stream.apply(List.of(new ToolResultMessage(external.results())))
                    .contextWrite(
                            ctx -> bindReply(ctx, ToolResume.EXTERNAL_RESULTS, external.replyId()));
        }
        if (input instanceof SopInput.Interrupt interrupt) {
            return agent.abandonToolRequest(interrupt.replyId(), context).thenMany(Flux.empty());
        }
        throw new IllegalArgumentException("Expected an SOP input");
    }

    private static Context bindReply(Context context, ToolResume resume, String id) {
        // The actual adapter knows whether the session must acknowledge this reply,
        // even when a decorator forwards the call on behalf of the step.
        Runnable requireCommit = context.getOrDefault(ReActSopAgent.class, null);
        if (requireCommit != null) requireCommit.run();
        return context.delete(ReActSopAgent.class).putAll(resume.forRequest(id));
    }
}
