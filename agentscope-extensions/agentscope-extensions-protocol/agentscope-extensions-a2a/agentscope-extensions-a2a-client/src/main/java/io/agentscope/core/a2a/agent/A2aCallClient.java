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

package io.agentscope.core.a2a.agent;

import java.util.List;
import java.util.function.Consumer;
import org.a2aproject.sdk.client.Client;
import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.spec.CancelTaskParams;
import org.a2aproject.sdk.spec.Message;

/** The operations used by a single call, bound to one protocol version until cleanup. */
interface A2aCallClient extends AutoCloseable {

    void sendMessage(Message message, Consumer<ClientEvent> events, Consumer<Throwable> onEnd);

    void cancelTask(String taskId);

    @Override
    void close();

    record Current(Client client) implements A2aCallClient {

        @Override
        public void sendMessage(
                Message message, Consumer<ClientEvent> events, Consumer<Throwable> onEnd) {
            client.sendMessage(message, List.of((event, card) -> events.accept(event)), onEnd);
        }

        @Override
        public void cancelTask(String taskId) {
            client.cancelTask(new CancelTaskParams(taskId), null);
        }

        @Override
        public void close() {
            client.close();
        }
    }
}
