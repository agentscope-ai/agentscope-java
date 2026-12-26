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
package io.agentscope.extensions.hub.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Converts registry v0.1 metadata, also accepting the older GitHub field names. */
final class GitHubMCPMapper {
    private static final Set<String> RUNTIMES = Set.of("npx", "uvx", "uv", "docker");
    private static final Pattern VARIABLE = Pattern.compile("\\$?\\{([A-Za-z_][A-Za-z0-9_]*)}");

    // The v0.1 ServerDetail schema uses the full reverse-DNS name as its key.
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9.-]+/[a-zA-Z0-9._-]+");

    private GitHubMCPMapper() {}

    static boolean validName(String id) {
        return id != null && id.length() <= 200 && NAME.matcher(id).matches();
    }

    static MCPHub.Page page(JsonNode root, String q) {
        if (!root.path("servers").isArray()) {
            throw new IllegalArgumentException("Expected an MCP registry server list");
        }
        String needle = q == null ? "" : q.toLowerCase(Locale.ROOT);
        var cards = new ArrayList<MCPCard>();
        for (JsonNode entry : root.path("servers")) {
            MCPCard card = card(entry, false);
            if (card != null
                    && (matches(card.id(), needle)
                            || matches(card.name(), needle)
                            || matches(card.displayName(), needle)
                            || matches(card.description(), needle))) {
                cards.add(card);
            }
        }
        JsonNode metadata = root.path("metadata");
        // A cursor is opaque, including any whitespace. Never trim or parse it.
        String cursor = metadata.path("nextCursor").textValue();
        if (cursor == null) {
            cursor = metadata.path("next_cursor").textValue();
        }
        return new MCPHub.Page(cards, "".equals(cursor) ? null : cursor);
    }

    private static boolean matches(String value, String needle) {
        return value.toLowerCase(Locale.ROOT).contains(needle);
    }

    static MCPCard card(JsonNode entry, boolean detail) {
        JsonNode server = entry.path("server");
        String id = text(server, "name");
        if (!validName(id)) {
            return null;
        }
        MCPCard.Transport transport = transport(server);
        if (transport == null) {
            return null;
        }
        String name =
                id.substring(id.indexOf('/') + 1).replaceAll("[.]+", "-").replaceAll("^-+|-+$", "");
        JsonNode github = entry.path("x-github");
        JsonNode repository = server.path("repository");
        String title = text(server, "title");
        if (title == null) {
            title = text(github, "display_name");
        }
        String version = text(server, "version");
        String readme = detail ? text(repository, "readme") : null;
        return new MCPCard(
                id,
                name.isEmpty() ? "mcp" : name,
                title == null ? id : title,
                server.path("description").asText(""),
                version == null ? text(server.path("version_detail"), "version") : version,
                text(repository, "url"),
                detail && readme == null ? text(github, "readme") : readme,
                transport);
    }

    private static MCPCard.Transport transport(JsonNode server) {
        for (JsonNode remote : server.path("remotes")) {
            String url = text(remote, "url");
            String type = remote.path("type").asText("streamable-http");
            if (url != null
                    && ("streamable-http".equals(type) || "sse".equals(type))
                    && isHttp(url)) {
                return new MCPCard.Remote(
                        type, template(url), fields(remote.path("headers"), true));
            }
        }
        for (JsonNode pkg : server.path("packages")) {
            String runtime = text(pkg, "runtimeHint", "runtime_hint");
            String identifier = text(pkg, "identifier", "name");
            if (runtime == null
                    || !RUNTIMES.contains(runtime)
                    || identifier == null
                    || !"stdio".equals(pkg.path("transport").path("type").asText("stdio"))) {
                continue;
            }
            JsonNode env =
                    pkg.has("environmentVariables")
                            ? pkg.path("environmentVariables")
                            : pkg.path("environment_variables");
            return new MCPCard.LocalPackage(
                    runtime,
                    text(pkg, "registryType", "registry_name"),
                    identifier,
                    text(pkg, "version"),
                    fields(env, false));
        }
        return null;
    }

    private static boolean isHttp(String url) {
        try {
            URI uri = URI.create(VARIABLE.matcher(url).replaceAll("input"));
            return uri.getHost() != null
                    && uri.getUserInfo() == null
                    && ("https".equalsIgnoreCase(uri.getScheme())
                            || "http".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static Map<String, String> fields(JsonNode definitions, boolean headers) {
        var templates = new LinkedHashMap<String, String>();
        for (JsonNode field : definitions) {
            String key = text(field, "name");
            String value = field.path("value").textValue();
            if (headers && key == null && value != null && value.startsWith("Bearer ")) {
                key = "Authorization";
            }
            if (key != null) {
                templates.put(key, value == null ? "${" + key + "}" : template(value));
            }
        }
        return templates;
    }

    private static String template(String value) {
        // Normalize {NAME} and existing dollar-prefixed placeholders without resolving them.
        return VARIABLE.matcher(value).replaceAll("\\${$1}");
    }

    private static String text(JsonNode node, String... keys) {
        for (String key : keys) {
            String value = node.path(key).textValue();
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }
}
