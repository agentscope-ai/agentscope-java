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

package io.agentscope.durable.http;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.ExecutionMessages.Command;
import io.agentscope.durable.ExecutionMessages.ExecuteBatch;
import io.agentscope.durable.ExecutionMessages.Kind;
import java.util.Objects;

/** Shared command and receipt payloads for the Brain and Hands HTTP connection. */
public final class HandsProtocol {
    public record Message(ExecuteBatch batch, Command control) {
        public String id() {
            return batch == null ? control.commandId() : batch.batchId();
        }

        public SessionKey session() {
            return batch == null ? control.request().session() : batch.requests().get(0).session();
        }

        public void validate(String route) {
            if ((batch == null) == (control == null))
                throw new IllegalArgumentException("Exactly one Hands command required");
            if (batch != null) {
                ExecutionMessages.validate(batch);
                if (route.equals(batch.requests().get(0).call().executor())) return;
            } else {
                ExecutionMessages.validate(control);
                if (control.kind() != Kind.EXECUTE
                        && route.equals(control.request().call().executor())) return;
            }
            throw new IllegalArgumentException("Invalid command for Hands route");
        }
    }

    public record Delivery(Message message, String token) {}

    public record Receipt(String id, String token, SessionKey session) {
        public Receipt {
            DurableJson.text(id, "command id");
            DurableJson.text(token, "delivery token");
            Objects.requireNonNull(session);
        }
    }

    private HandsProtocol() {}
}
