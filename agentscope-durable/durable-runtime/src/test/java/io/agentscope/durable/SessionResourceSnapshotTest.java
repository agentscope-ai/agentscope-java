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

package io.agentscope.durable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.http.DurableHttp;
import io.agentscope.durable.http.DurableHttpResponse;
import io.agentscope.durable.http.HttpSessionBackend;
import io.agentscope.durable.http.SessionBackendHandler;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SessionResourceSnapshotTest {
    private final Lease lease =
            new Lease(
                    new ThreadKey(new SessionKey("test", "session"), "main"),
                    "turn",
                    "owner",
                    1,
                    1);
    private final List<String> tooDeep = Collections.nCopies(33, "part");

    @Test
    void defaultBackendValidatesBeforeReadingTheFullSnapshot() {
        var backend = mock(SessionBackend.class, CALLS_REAL_METHODS);
        var version = new SessionResources.Version("branch", 2);
        var root = new SessionResources.Value(List.of(), "root", DurableJson.value(Map.of()), 1);
        var other =
                new SessionResources.Value(
                        List.of("other"), "other", DurableJson.value(Map.of()), 2);
        var full = new SessionResources.Snapshot(version, List.of(root, other));
        when(backend.resourceSnapshot(lease, version)).thenReturn(full);

        assertThrows(
                IllegalArgumentException.class,
                () -> backend.resourceSnapshot(lease, version, tooDeep));
        verify(backend, never()).resourceSnapshot(lease, version);
        assertThrows(IllegalArgumentException.class, () -> full.inNamespace(tooDeep));
        assertEquals(
                new SessionResources.Snapshot(version, List.of(root)),
                backend.resourceSnapshot(lease, version, List.of()));
    }

    @Test
    void httpClientRejectsAnInvalidSelectionBeforeTransportOrFullSnapshotFallback() {
        var transport = mock(DurableHttp.class);
        var client = new HttpSessionBackend(transport);
        assertThrows(
                IllegalArgumentException.class,
                () -> client.resourceSnapshot(lease, null, tooDeep));
        verifyNoInteractions(transport);
    }

    @Test
    void httpHandlerValidatesTheRawSelectionBeforeDispatch() {
        var backend = mock(SessionBackend.class);
        var handler = new SessionBackendHandler(backend);
        var request =
                DurableJson.value(
                        Map.of(
                                "version",
                                DurableProtocol.VERSION,
                                "operation",
                                "resourceSnapshot",
                                "payload",
                                Map.of(
                                        "lease",
                                        lease,
                                        "version",
                                        DurableJson.value(null),
                                        "namespace",
                                        tooDeep)));
        var error =
                assertThrows(
                        RuntimeException.class,
                        () -> handler.invoke(null, (http, op, key) -> {}, request));
        assertEquals(400, DurableHttpResponse.error(error).status());
        verifyNoInteractions(backend);
    }
}
