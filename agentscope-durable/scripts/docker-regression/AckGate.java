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
package io.agentscope.extensions.durable.rocketmq;

import com.fasterxml.jackson.databind.JsonNode;

import org.apache.rocketmq.client.apis.message.MessageView;

import java.nio.file.Files;
import java.nio.file.Path;

/** Pause after durable admission and before the Lite consumer reports success to the SDK. */
final class AckGate {
    static void beforeSuccess(JsonNode envelope, MessageView message) {
        String kind;
        JsonNode request;
        if (envelope.has("batchId")) {
            kind = "command";
            request = envelope.path("requests").path(0);
        } else if ("SUCCEEDED".equals(envelope.path("result").path("state").asText())) {
            kind = "result";
            request = envelope.path("request");
        } else return;
        String delivery = String.format("%s %s %d %s", kind, message.getMessageId(),
                message.getDeliveryAttempt(), request.path("turnId").asText());
        System.out.println("BEFORE " + delivery);
        try {
            while (Files.exists(Path.of("/tmp/hold-" + kind))) Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted before delivery completed", e);
        }
        System.out.println("SUCCESS " + delivery);
    }
}
