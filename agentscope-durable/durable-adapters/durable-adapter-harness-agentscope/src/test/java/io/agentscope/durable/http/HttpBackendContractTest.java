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

import io.agentscope.durable.SessionBackend;
import io.agentscope.extensions.durable.jdbc.DurableBackendTest;
import io.agentscope.extensions.durable.webflux.DurableWebFlux;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;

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

    @AfterEach
    void stopServers() {
        servers.forEach(WebFluxTestServer::close);
    }
}
