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
import org.a2aproject.sdk.client.ClientEvent;
import org.a2aproject.sdk.client.config.ClientConfig;
import org.a2aproject.sdk.client.http.A2AHttpClient;
import org.a2aproject.sdk.compat03.client.Client_v0_3;
import org.a2aproject.sdk.compat03.client.config.ClientConfig_v0_3;
import org.a2aproject.sdk.compat03.client.transport.jsonrpc.JSONRPCTransportConfig_v0_3;
import org.a2aproject.sdk.compat03.client.transport.jsonrpc.JSONRPCTransport_v0_3;
import org.a2aproject.sdk.compat03.spec.A2AClientException_v0_3;
import org.a2aproject.sdk.compat03.spec.AgentCapabilities_v0_3;
import org.a2aproject.sdk.compat03.spec.AgentCard_v0_3;
import org.a2aproject.sdk.compat03.spec.TaskIdParams_v0_3;
import org.a2aproject.sdk.spec.A2AClientException;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TransportProtocol;

/** Adapts the SDK's separate 0.3 JSON-RPC client to the same per-call lifecycle as 1.0. */
record LegacyCallClient(Client_v0_3 client) implements A2aCallClient {

    static LegacyCallClient create(AgentCard card, ClientConfig config, A2AHttpClient http) {
        AgentInterface endpoint = jsonRpcEndpoint(card);
        AgentCard_v0_3 legacyCard =
                new AgentCard_v0_3.Builder()
                        .name(card.name())
                        .description(card.description())
                        .version(card.version())
                        .url(endpoint.url())
                        .protocolVersion(endpoint.protocolVersion())
                        .capabilities(
                                new AgentCapabilities_v0_3.Builder()
                                        .streaming(card.capabilities().streaming())
                                        .build())
                        .defaultInputModes(card.defaultInputModes())
                        .defaultOutputModes(card.defaultOutputModes())
                        .skills(List.of())
                        .build();
        var builder =
                Client_v0_3.builder(legacyCard)
                        .withTransport(
                                JSONRPCTransport_v0_3.class, new JSONRPCTransportConfig_v0_3(http));
        if (config != null) {
            if (config.getTaskPushNotificationConfig() != null) {
                throw new A2AClientException(
                        "A2A 0.3 does not support a 1.0 task push notification config.");
            }
            builder.clientConfig(
                    ClientConfig_v0_3.builder()
                            .setStreaming(config.isStreaming())
                            .setPolling(config.isPolling())
                            .setHistoryLength(config.getHistoryLength())
                            .setAcceptedOutputModes(config.getAcceptedOutputModes())
                            .setMetadata(config.getMetadata())
                            .build());
        }
        return new LegacyCallClient(builder.build());
    }

    private static AgentInterface jsonRpcEndpoint(AgentCard card) {
        String rpc = TransportProtocol.JSONRPC.asString();
        for (AgentInterface endpoint : card.supportedInterfaces()) {
            if (rpc.equals(endpoint.protocolBinding())
                    && endpoint.protocolVersion().matches("0\\.3(\\.[0-9]+)?")
                    && !endpoint.url().isBlank()) {
                return endpoint;
            }
        }
        // Manually supplied cards may have only the SDK's legacy fields.
        if (card.supportedInterfaces().isEmpty() && card.url() != null && !card.url().isBlank()) {
            if (rpc.equals(card.preferredTransport()) || card.preferredTransport() == null) {
                return new AgentInterface(rpc, card.url(), null, "0.3.0");
            }
            if (card.additionalInterfaces() != null) {
                for (var endpoint : card.additionalInterfaces()) {
                    if (rpc.equals(endpoint.transport()) && !endpoint.url().isBlank()) {
                        return new AgentInterface(rpc, endpoint.url(), null, "0.3.0");
                    }
                }
            }
        }
        throw new A2AClientException(
                "No supported A2A JSON-RPC endpoint (1.0 or 0.3) in the AgentCard.");
    }

    @Override
    public void sendMessage(
            Message message, Consumer<ClientEvent> events, Consumer<Throwable> onEnd) {
        client.sendMessage(
                LegacyEventMapper.toLegacy(message),
                List.of(
                        (event, card) -> {
                            try {
                                events.accept(LegacyEventMapper.toCurrent(event));
                            } catch (RuntimeException e) {
                                onEnd.accept(e);
                            }
                        }),
                onEnd);
    }

    @Override
    public void cancelTask(String taskId) {
        try {
            client.cancelTask(new TaskIdParams_v0_3(taskId), null);
        } catch (A2AClientException_v0_3 e) {
            throw new A2AClientException(e.getMessage(), e);
        }
    }

    @Override
    public void close() {
        client.close();
    }
}
