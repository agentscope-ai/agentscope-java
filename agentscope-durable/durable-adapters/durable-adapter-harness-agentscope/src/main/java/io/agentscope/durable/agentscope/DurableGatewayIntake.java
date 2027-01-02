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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnReceipt;
import io.agentscope.durable.SessionBackend.ReceiptStatus;
import io.agentscope.harness.agent.gateway.HarnessGateway;
import io.agentscope.harness.agent.gateway.channel.InboundMessage;
import java.util.Objects;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Admits one direct user text message to the routed agent's primary Durable thread.
 * The host registers definitions under their channel agent IDs and owns the runtime lifecycle.
 * Only the sender namespace, gateway session identity, agent binding and text are durable.
 * Per-call context attributes and outbound addresses are not replayed.
 */
public final class DurableGatewayIntake implements HarnessGateway.TurnIntake<TurnReceipt> {
    private final DurableRuntime runtime;

    public DurableGatewayIntake(DurableRuntime runtime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
    }

    /**
     * Resolve a receipt against the local transactional backend without claiming work.
     * The host must authenticate the sender and authorize access to the session independently.
     */
    public Mono<ReceiptStatus> resolve(String senderId, TurnReceipt receipt) {
        return Mono.fromCallable(
                        () -> {
                            if (!receipt.thread().session().namespace().equals(senderId)
                                    || !"main".equals(receipt.thread().threadId())) {
                                throw new IllegalArgumentException("Receipt outside sender scope");
                            }
                            return runtime.backend().resolveReceipt(receipt);
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public TurnReceipt submit(
            String requestId, String agentId, RuntimeContext context, InboundMessage message) {
        if (!message.isDm() || message.messages().size() != 1) {
            throw new IllegalArgumentException("Expected one direct message");
        }
        var input = message.messages().get(0);
        if (input.getRole() != MsgRole.USER
                || input.getContent().size() != 1
                || !(input.getContent().get(0) instanceof TextBlock text)
                || text.getText().isBlank()) {
            throw new IllegalArgumentException("Expected a single non-blank user text block");
        }
        var key = new SessionKey(context.getUserId(), context.getSessionId());
        var thread = runtime.createSession(key, agentId).mainThread();
        var turn = thread.submit(requestId, text.getText());
        return new TurnReceipt(thread.key(), requestId, turn.turnId());
    }
}
