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
package io.agentscope.examples.personal;

import io.agentscope.core.tool.Toolkit;
import io.agentscope.durable.DurableJson;
import io.agentscope.harness.agent.tools.McpServerConfig;
import io.agentscope.harness.agent.tools.McpServerRegistrar;
import io.agentscope.harness.agent.tools.ToolsConfig;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Only the user's private registry can introduce network tools into the local Harness. */
final class LocalMcp {
    record Server(
            String name,
            String transport,
            String url,
            List<String> tools,
            String command,
            List<String> args,
            Boolean bearer) {
        Server {
            bearer = Boolean.TRUE.equals(bearer);
            if (name == null || !name.matches("[a-zA-Z][a-zA-Z0-9_-]{0,31}"))
                throw new IllegalArgumentException("Invalid MCP server name");
            args = args == null ? List.of() : List.copyOf(args);
            if ("stdio".equals(transport)) {
                if (command == null || !Path.of(command).isAbsolute() || bearer || url != null)
                    throw new IllegalArgumentException(
                            "Register a trusted absolute executable for stdio");
            } else {
                if (command != null || !args.isEmpty())
                    throw new IllegalArgumentException("Only stdio supports a command");
                if (!"http".equals(transport) && !"sse".equals(transport))
                    throw new IllegalArgumentException("Expected http or sse");
                URI address = URI.create(url == null ? "" : url);
                if (address.getHost() == null
                        || address.getUserInfo() != null
                        || address.getFragment() != null
                        || address.getQuery() != null
                        || !("https".equals(address.getScheme())
                                || ("http".equals(address.getScheme())
                                        && List.of("localhost", "127.0.0.1", "[::1]")
                                                .contains(address.getHost()))))
                    throw new IllegalArgumentException(
                            "Use an HTTPS MCP endpoint or loopback HTTP without credentials or"
                                    + " query parameters");
            }
            tools = tools == null ? List.of() : List.copyOf(tools);
        }

        // An approval for a previous endpoint must not dispatch to a replacement server.
        String prefix() {
            return name
                    + "_"
                    + DurableJson.hash(
                                    List.of(transport, url == null ? command : url, args, bearer))
                            .substring(0, 8);
        }

        McpServerConfig config(boolean required) {
            var config = new McpServerConfig();
            config.setTransport(transport);
            config.setUrl(url);
            if (command != null) {
                config.setCommand(command);
                config.setArgs(args);
            }
            if (bearer) {
                String key =
                        "AGENTSCOPE_MCP_"
                                + name.toUpperCase(Locale.ROOT).replace('-', '_')
                                + "_TOKEN";
                String token = System.getenv(key);
                if (token == null || token.isBlank())
                    throw new IllegalArgumentException(
                            "Missing " + key + " at local process startup");
                config.setHeaders(Map.of("Authorization", "Bearer " + token));
            }
            config.setRequired(required);
            config.setEnableTools(tools);
            config.setPrefixToolNames(true);
            config.setPropagateMeta(false);
            config.setInitializationTimeout(Duration.ofSeconds(8));
            config.setTimeout(Duration.ofSeconds(20));
            return config;
        }
    }

    private final Path path;
    private volatile List<Server> servers;

    LocalMcp(Path path) throws IOException {
        this.path = path;
        servers =
                Files.exists(path)
                        ? List.of(
                                DurableJson.convert(
                                        DurableJson.parse(Files.readString(path)), Server[].class))
                        : List.of();
    }

    List<Server> list() {
        return servers;
    }

    // Discover once and persist the selected names. Newly advertised tools require a fresh opt-in.
    Server install(Server server) throws IOException {
        if (server.command() != null && !Files.isExecutable(Path.of(server.command())))
            throw new IllegalArgumentException("Missing MCP executable");
        Toolkit probe = new Toolkit();
        try {
            McpServerRegistrar.register(probe, Map.of(server.prefix(), server.config(true)));
            String prefix = server.prefix() + "__";
            var tools =
                    probe.getToolNames().stream()
                            .filter(n -> n.startsWith(prefix))
                            .map(n -> n.substring(prefix.length()))
                            .sorted()
                            .toList();
            if (tools.isEmpty() || !tools.containsAll(server.tools()))
                throw new IllegalArgumentException(
                        "No matching MCP tools. Check server and requested tool names.");
            Server selected =
                    new Server(
                            server.name(),
                            server.transport(),
                            server.url(),
                            tools,
                            server.command(),
                            server.args(),
                            server.bearer());
            save(server.name(), selected);
            return selected;
        } finally {
            probe.closeMcpClients();
        }
    }

    synchronized void save(String name, Server replacement) throws IOException {
        var updated = new LinkedHashMap<String, Server>();
        for (var server : servers) updated.put(server.name(), server);
        if (replacement == null) {
            if (updated.remove(name) == null)
                throw new IllegalArgumentException("Unknown MCP server");
        } else updated.put(name, replacement);
        var next = List.copyOf(updated.values());
        Path pending = Files.createTempFile(path.getParent(), "servers-", ".tmp");
        try {
            Files.writeString(pending, DurableJson.value(next).toString());
            Files.move(
                    pending,
                    path,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            servers = next;
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    static ToolsConfig config(List<Server> servers) {
        var config = new ToolsConfig();
        var entries = new LinkedHashMap<String, McpServerConfig>();
        for (var server : servers) {
            try {
                entries.put(server.prefix(), server.config(false));
            } catch (IllegalArgumentException missingCredential) {
                /* Do not register an unauthenticated fallback. */
            }
        }
        config.setMcpServers(entries);
        return config;
    }
}
