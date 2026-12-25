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

package io.agentscope.spring.boot.a2a.controller;

import io.agentscope.core.a2a.server.AgentScopeA2aServer;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Serves named A2A agents on a single Spring Boot port. Register this controller as a bean to
 * replace the starter's single-agent endpoints. Each server should be a separate Spring bean so
 * that its task store is independent and Spring closes it at shutdown.
 */
@RestController
@RequestMapping("/agents/{name}")
public class NamedAgentController {
    private final Map<String, Endpoint> endpoints = new LinkedHashMap<>();

    /**
     * @param servers map of names (letters, digits, underscores and hyphens) to servers advertising the corresponding
     *     {@code /agents/{name}} JSON-RPC URL in their agent cards
     */
    public NamedAgentController(Map<String, AgentScopeA2aServer> servers) {
        if (servers.isEmpty()) {
            throw new IllegalArgumentException("At least one named A2A server is required");
        }
        if (servers.values().stream().distinct().count() != servers.size()) {
            throw new IllegalArgumentException("Each A2A route needs its own server");
        }
        servers.forEach(
                (name, server) -> {
                    if (name == null || !name.matches("[a-zA-Z0-9_-]+")) {
                        throw new IllegalArgumentException("Invalid A2A route name: " + name);
                    }
                    endpoints.put(
                            name,
                            new Endpoint(
                                    server,
                                    new AgentCardController(server),
                                    new A2aJsonRpcController(server)));
                });
    }

    /** Register each agent once the web server accepts requests. */
    @EventListener(ApplicationReadyEvent.class)
    public void register() {
        endpoints.values().forEach(endpoint -> endpoint.server().postEndpointReady());
    }

    /** Returns the discovery card for the requested agent. */
    @GetMapping(value = "/.well-known/agent-card.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> getAgentCard(@PathVariable("name") String name) {
        return endpoint(name).card().getAgentCard();
    }

    /** Routes both blocking and streaming calls to the selected server. */
    @PostMapping(
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = {MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_EVENT_STREAM_VALUE})
    public Object handleRequest(
            @PathVariable("name") String name,
            @RequestBody String body,
            @RequestHeader Map<String, String> headers) {
        return endpoint(name).rpc().handleRequest(body, headers);
    }

    private Endpoint endpoint(String name) {
        Endpoint endpoint = endpoints.get(name);
        if (endpoint == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return endpoint;
    }

    private record Endpoint(
            AgentScopeA2aServer server, AgentCardController card, A2aJsonRpcController rpc) {}
}
