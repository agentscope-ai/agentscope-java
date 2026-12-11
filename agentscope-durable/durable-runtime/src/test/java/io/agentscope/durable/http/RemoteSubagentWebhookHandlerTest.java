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
package io.agentscope.durable.http;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.store.RecordStore;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class RemoteSubagentWebhookHandlerTest {
    private final byte[] secret = new byte[32];
    private final RecordStore routes = mock(RecordStore.class);
    private final RemoteSubagentWebhookHandler handler =
            new RemoteSubagentWebhookHandler(
                    mock(DurableRuntime.class),
                    "endpoint",
                    secret,
                    routes,
                    Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
    private final SessionKey session = new SessionKey("tenant", "remote");
    private final String id = "evt_" + DurableJson.hash(List.of(session, "event"));
    private final String body =
            DurableJson.value(
                            Map.of(
                                    "schemaVersion",
                                    "1",
                                    "type",
                                    "turn.succeeded",
                                    "session",
                                    session,
                                    "eventId",
                                    "event",
                                    "threadId",
                                    "main",
                                    "turnId",
                                    "turn"))
                    .toString();

    @Test
    void looksUpRouteWhenValidSignatureFollowsMalformedBase64() {
        byte[] signature =
                DurableWebhookPublisher.sign(
                        new SecretKeySpec(secret, "HmacSHA256"), id + ".0." + body);
        String signatures = "v1,!!! v1," + Base64.getEncoder().encodeToString(signature);
        handler.receive(id, "0", signatures, body.getBytes(StandardCharsets.UTF_8));
        verify(routes).snapshot(anyString(), any());
    }

    @Test
    void rejectsMalformedAndNonMatchingSignatures() {
        assertThrows(
                SecurityException.class,
                () ->
                        handler.receive(
                                id, "0", "v1,!!! v1,AAAA", body.getBytes(StandardCharsets.UTF_8)));
        verifyNoInteractions(routes);
    }
}
