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
package io.agentscope.harness.agent;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.OverlayFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.workspace.WorkspaceIndex;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Internal route layout that keeps Harness metadata off the deferred sandbox backend. */
final class SandboxMetadataRoutes {

    private static final int MAX_METADATA_FILE_SIZE_MB = 10;

    private SandboxMetadataRoutes() {}

    static Map<String, AbstractFilesystem> create(
            Path workspace,
            String agentId,
            IsolationScope isolationScope,
            BaseStore store,
            WorkspaceIndex index) {
        Map<String, AbstractFilesystem> routes = new LinkedHashMap<>();
        AbstractFilesystem rootRoute =
                route(workspace, "root", isolationScope, agentId, store, index);
        routes.put("AGENTS.md", rootRoute);
        routes.put("MEMORY.md", rootRoute);
        routes.put("tools.json", rootRoute);
        for (String dir : List.of("memory", "knowledge", "skills", "subagents", "plans")) {
            routes.put(dir + "/", route(workspace, dir, isolationScope, agentId, store, index));
        }
        for (String dir : List.of("sessions", "tasks")) {
            String prefix = "agents/" + agentId + "/" + dir + "/";
            routes.put(prefix, route(workspace, dir, isolationScope, agentId, store, index));
        }
        return routes;
    }

    static Map<String, AbstractFilesystem> merge(
            Map<String, AbstractFilesystem> defaults, Map<String, AbstractFilesystem> overrides) {
        Map<String, AbstractFilesystem> merged = new LinkedHashMap<>();
        defaults.forEach((prefix, filesystem) -> merged.put(canonicalPrefix(prefix), filesystem));
        overrides.forEach(
                (prefix, filesystem) -> {
                    String canonical = canonicalPrefix(prefix);
                    if (!canonical.endsWith("/") && defaults.containsKey(canonical + "/")) {
                        canonical += "/";
                    }
                    merged.put(canonical, filesystem);
                });
        return merged;
    }

    static boolean matches(String path, Map<String, AbstractFilesystem> routes) {
        String normalized = normalizeRelative(path);
        if (normalized.isEmpty() || ".".equals(normalized)) {
            return false;
        }
        for (String prefix : routes.keySet()) {
            String canonical = canonicalPrefix(prefix);
            String directory = canonical.endsWith("/") ? canonical : canonical + "/";
            if (normalized.equals(canonical) || normalized.startsWith(directory)) {
                return true;
            }
        }
        return false;
    }

    private static AbstractFilesystem route(
            Path workspace,
            String routeSegment,
            IsolationScope isolationScope,
            String agentId,
            BaseStore store,
            WorkspaceIndex index) {
        NamespaceFactory namespace =
                rc -> {
                    List<String> base = scopeNamespace(isolationScope, agentId, rc);
                    base.add(routeSegment);
                    return base;
                };
        AbstractFilesystem upper =
                store != null
                        ? new RemoteFilesystem(store, namespace).withIndex(index)
                        : new LocalFilesystem(
                                workspace, true, MAX_METADATA_FILE_SIZE_MB, namespace);
        return new OverlayFilesystem(upper, template(workspace, routeSegment));
    }

    private static LocalFilesystem template(Path workspace, String routeSegment) {
        Path root = workspace;
        if (!"root".equals(routeSegment)) {
            for (String segment : routeSegment.split("/")) {
                root = root.resolve(segment);
            }
        }
        return new LocalFilesystem(root, true, MAX_METADATA_FILE_SIZE_MB, null);
    }

    private static List<String> scopeNamespace(
            IsolationScope scope, String agentId, RuntimeContext rc) {
        String userId = rc != null ? rc.getUserId() : null;
        String sessionId = rc != null ? rc.getSessionId() : null;
        return switch (scope) {
            case USER -> {
                String identity = firstNonBlank(userId, sessionId, "default");
                yield new ArrayList<>(List.of("agents", agentId, "users", identity));
            }
            case SESSION -> {
                String identity = firstNonBlank(sessionId, "default");
                yield new ArrayList<>(List.of("agents", agentId, "sessions", identity));
            }
            case AGENT -> new ArrayList<>(List.of("agents", agentId, "shared"));
            case GLOBAL -> new ArrayList<>(List.of("global"));
        };
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "default";
    }

    static String canonicalPrefix(String prefix) {
        String normalized = normalizeRelative(prefix);
        if (normalized.isEmpty()) {
            return "/";
        }
        boolean directory = normalized.endsWith("/");
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized + (directory ? "/" : "");
    }

    private static String normalizeRelative(String path) {
        if (path == null) {
            return "";
        }
        String normalized = path.replace('\\', '/').strip();
        while (!normalized.isEmpty() && normalized.charAt(0) == '/') {
            normalized = normalized.substring(1);
        }
        return normalized;
    }
}
