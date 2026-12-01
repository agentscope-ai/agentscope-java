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
package io.agentscope.extensions.agentprotocol;

import io.agentscope.harness.agent.subagent.protocol.RemoteAgentEvent;
import reactor.core.publisher.Flux;

/** Process-local test double that declares the shared event-bus capability. */
final class SharedTestEventBus implements AgentProtocolEventBus {

    private final AgentProtocolTaskEventBus delegate = new AgentProtocolTaskEventBus();

    @Override
    public boolean isDistributed() {
        return true;
    }

    @Override
    public RemoteAgentEvent publish(String taskId, RemoteAgentEvent event) {
        return delegate.publish(taskId, event);
    }

    @Override
    public Flux<RemoteAgentEvent> subscribe(String taskId, long fromSeq) {
        return delegate.subscribe(taskId, fromSeq);
    }

    @Override
    public void complete(String taskId) {
        delegate.complete(taskId);
    }
}
