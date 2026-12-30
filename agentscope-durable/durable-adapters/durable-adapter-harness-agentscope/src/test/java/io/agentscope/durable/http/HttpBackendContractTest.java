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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.Lifecycle;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionPage;
import io.agentscope.durable.DurableTypes.SessionQuery;
import io.agentscope.durable.DurableTypes.SessionView;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ThreadSpec;
import io.agentscope.durable.DurableTypes.ThreadView;
import io.agentscope.durable.DurableTypes.TurnPage;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.Wakeups;
import io.agentscope.extensions.durable.jdbc.DurableBackendTest;
import io.agentscope.extensions.durable.webflux.DurableWebFlux;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Every storage recovery test also traverses the real versioned HTTP protocol. */
class HttpBackendContractTest extends DurableBackendTest {
    private final List<WebFluxTestServer> servers = new ArrayList<>();

    @Override
    protected SessionBackend wrap(SessionBackend backend) {
        var server = new WebFluxTestServer();
        servers.add(server);
        server.add(new DurableWebFlux().backend("/backend", backend, (e, o, key) -> {}));
        return new HttpSessionBackend(server.uri("/backend"));
    }

    @Test
    void preservesUserAndReverseCursorsThroughTheBackendTransport() {
        var storage = mock(SessionBackend.class);
        var key = new SessionKey("tenant", "session");
        var thread = new ThreadKey(key, "child");
        var definition = new ThreadSpec(thread, new ThreadBinding("agent", "v1", "1"));
        var view =
                new SessionView(
                        key, "main", Lifecycle.OPEN, DurableJson.value(null), "alice", 1L, 2L);
        var query = new SessionQuery("tenant", "alice", "after", 2);
        var sessions = new SessionPage(List.of(view), "next");
        var all = new TurnPage(List.of(), "session-next");
        var selected = new TurnPage(List.of(), "thread-next");
        when(storage.listSessions(query)).thenReturn(sessions);
        when(storage.session(key)).thenReturn(view);
        when(storage.thread(thread)).thenReturn(new ThreadView(definition, Lifecycle.OPEN));
        when(storage.turnsBefore(key, "session-before", 3)).thenReturn(all);
        when(storage.turnsBefore(thread, "thread-before", 4)).thenReturn(selected);

        var http = wrap(storage).withWakeups(Wakeups.none());
        try (var host = DurableRuntime.builder().backend(http).build();
                var server = new WebFluxTestServer();
                var runtime =
                        DurableRuntime.builder()
                                .transport(new DurableHttp(server.uri("/api")))
                                .build()) {
            server.add(new DurableWebFlux().operations("/api", host, (e, op, ns, session) -> {}));
            assertEquals(sessions, runtime.listSessions(query));
            var session = runtime.getSession(key);
            assertEquals(all, session.listTurnsBefore("session-before", 3));
            assertEquals(selected, session.getThread("child").listTurnsBefore("thread-before", 4));
        }
    }

    @AfterEach
    void stopServers() {
        servers.forEach(WebFluxTestServer::close);
    }
}
