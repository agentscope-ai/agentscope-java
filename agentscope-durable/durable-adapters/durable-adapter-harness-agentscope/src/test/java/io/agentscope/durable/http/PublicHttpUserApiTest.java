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

import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.SessionBackend;
import io.agentscope.extensions.durable.jdbc.DurableUserApiTest;
import io.agentscope.extensions.durable.webflux.DurableWebFlux;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;

class PublicHttpUserApiTest extends DurableUserApiTest {
    private final List<WebFluxTestServer> servers = new ArrayList<>();
    private final List<DurableRuntime> hosts = new ArrayList<>();

    @Override
    protected DurableRuntime connect(SessionBackend backend) {
        var host = super.connect(backend);
        hosts.add(host);
        var server = new WebFluxTestServer();
        servers.add(server);
        server.add(new DurableWebFlux().operations("/api", host, (e, o, n, key) -> {}));
        return DurableRuntime.builder()
                .transport(new DurableHttp(server.uri("/api")))
                .pollInterval(Duration.ofMillis(10))
                .build();
    }

    @AfterEach
    void stopServers() {
        if (api != null) api.close();
        servers.forEach(WebFluxTestServer::close);
        hosts.forEach(DurableRuntime::close);
    }
}
