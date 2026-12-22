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
package io.agentscope.harness.agent.workspace;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.sandbox.LazySandboxBinding;
import io.agentscope.harness.agent.sandbox.SandboxWorkspaceRoot;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Normalizes file paths to workspace-relative form by stripping the active mode's workspace
 * prefix.
 *
 * <p>Only the prefix matching the current filesystem mode is registered, so there is no risk
 * of a sandbox prefix ({@code /workspace/}) accidentally matching a real host directory in
 * local mode, or vice versa.
 *
 * <p>Paths that don't match any registered prefix pass through unchanged, preserving the
 * ability to access non-workspace files in modes that allow it.
 */
public final class WorkspacePathNormalizer {

    private static final Pattern ABSOLUTE_PATH = Pattern.compile("^(?:[/\\\\]|[A-Za-z]:[/\\\\])");

    private final List<String> prefixes;
    private final NamespaceFactory namespaceFactory;
    private final boolean sandbox;
    private final Predicate<String> deferredRoute;

    private WorkspacePathNormalizer(List<String> prefixes, NamespaceFactory namespaceFactory) {
        this(prefixes, namespaceFactory, false);
    }

    private WorkspacePathNormalizer(
            List<String> prefixes, NamespaceFactory namespaceFactory, boolean sandbox) {
        this(prefixes, namespaceFactory, sandbox, null);
    }

    private WorkspacePathNormalizer(
            List<String> prefixes,
            NamespaceFactory namespaceFactory,
            boolean sandbox,
            Predicate<String> deferredRoute) {
        this.prefixes = List.copyOf(prefixes);
        this.namespaceFactory = namespaceFactory;
        this.sandbox = sandbox;
        this.deferredRoute = deferredRoute;
    }

    /**
     * Creates a normalizer whose prefix follows the sandbox bound to each call.
     *
     * @param fallbackRoot configured root to use before sandbox acquisition
     * @return a call-scoped sandbox path normalizer
     */
    public static WorkspacePathNormalizer forSandbox(String fallbackRoot) {
        return new WorkspacePathNormalizer(List.of(fallbackRoot), null, true);
    }

    /**
     * Creates a sandbox normalizer that can classify routed metadata before a deferred sandbox
     * is acquired.
     *
     * @param fallbackRoot configured root to use before sandbox acquisition
     * @param deferredRoute returns true when a workspace-relative path is served outside the
     *     sandbox primary
     * @return a route-aware sandbox path normalizer
     */
    public static WorkspacePathNormalizer forSandbox(
            String fallbackRoot, Predicate<String> deferredRoute) {
        return new WorkspacePathNormalizer(List.of(fallbackRoot), null, true, deferredRoute);
    }

    /**
     * Creates a normalizer that strips the given prefix.
     *
     * @param workspacePrefix the workspace root path for the active mode (e.g.
     *     {@code "/workspace"} for sandbox, or the host workspace absolute path for local)
     */
    public static WorkspacePathNormalizer of(String workspacePrefix) {
        List<String> list = new ArrayList<>(1);
        String trimmed = trimTrailingSlash(workspacePrefix);
        if (trimmed != null && !trimmed.isEmpty()) {
            list.add(trimmed);
        }
        return new WorkspacePathNormalizer(list, null);
    }

    /**
     * Creates a normalizer that tries multiple prefixes in order. Use only when the active
     * mode has more than one valid prefix (e.g. local-with-shell where project dir and
     * workspace dir are both valid roots).
     */
    public static WorkspacePathNormalizer of(String... workspacePrefixes) {
        List<String> list = new ArrayList<>(workspacePrefixes.length);
        for (String p : workspacePrefixes) {
            String trimmed = trimTrailingSlash(p);
            if (trimmed != null && !trimmed.isEmpty()) {
                list.add(trimmed);
            }
        }
        return new WorkspacePathNormalizer(list, null);
    }

    /**
     * Creates a normalizer that also strips the runtime namespace beneath the workspace prefix.
     * This is needed when a prompt advertises a session-scoped absolute path while the filesystem
     * applies the same namespace to relative paths at operation time.
     *
     * @param workspacePrefix the unscoped workspace root
     * @param namespaceFactory factory for the current runtime namespace
     */
    public static WorkspacePathNormalizer of(
            String workspacePrefix, NamespaceFactory namespaceFactory) {
        List<String> list = new ArrayList<>(1);
        String trimmed = trimTrailingSlash(workspacePrefix);
        if (trimmed != null && !trimmed.isEmpty()) {
            list.add(trimmed);
        }
        return new WorkspacePathNormalizer(list, namespaceFactory);
    }

    /**
     * Normalize a path to workspace-relative form by stripping the active mode's prefix.
     *
     * <p>Callers using a normalizer with a namespace factory should use
     * {@link #normalize(String, RuntimeContext)} so the operation context is available. This
     * overload is retained for compatibility and uses an empty context.
     *
     * @param path the raw path (absolute or relative)
     * @return workspace-relative path, or the original path if no registered prefix matched
     */
    @Deprecated
    public String normalize(String path) {
        return normalize(path, RuntimeContext.empty());
    }

    /**
     * Normalizes a path using the namespace for the supplied runtime context.
     *
     * <p>Namespaced workspace prefixes are checked before the unscoped prefix, so an absolute path
     * such as {@code /workspace/session-1/file.txt} becomes {@code file.txt} rather than
     * {@code session-1/file.txt} when the active namespace is {@code session-1}.
     *
     * @param path the raw path (absolute or relative)
     * @param runtimeContext current operation context
     * @return workspace-relative path, or the original path if no registered prefix matched
     */
    public String normalize(String path, RuntimeContext runtimeContext) {
        if (path == null || path.isBlank()) {
            return path;
        }
        if (sandbox) {
            // Relative paths can be routed without consulting a deferred sandbox's root.
            if (runtimeContext != null
                    && runtimeContext.get(LazySandboxBinding.class) != null
                    && !ABSOLUTE_PATH.matcher(path).lookingAt()) {
                return path;
            }
            if (runtimeContext != null
                    && runtimeContext.get(LazySandboxBinding.class) != null
                    && deferredRoute != null) {
                String fallbackRelative = tryStrip(path, prefixes.get(0));
                if (fallbackRelative != null && deferredRoute.test(fallbackRelative)) {
                    return fallbackRelative;
                }
            }
            return of(SandboxWorkspaceRoot.resolve(runtimeContext, prefixes.get(0)))
                    .normalize(path, runtimeContext);
        }
        if (namespaceFactory != null) {
            List<String> namespace =
                    namespaceFactory.getNamespace(
                            runtimeContext != null ? runtimeContext : RuntimeContext.empty());
            if (namespace != null && !namespace.isEmpty()) {
                String namespacePrefix = String.join("/", namespace);
                for (String prefix : prefixes) {
                    String stripped = tryStrip(path, prefix + "/" + namespacePrefix);
                    if (stripped != null) {
                        return stripped;
                    }
                }
            }
        }
        for (String prefix : prefixes) {
            String stripped = tryStrip(path, prefix);
            if (stripped != null) {
                return stripped;
            }
        }
        return path;
    }

    private static String tryStrip(String path, String prefix) {
        String normalizedPath = path.replace('\\', '/');
        String normalizedPrefix = prefix.replace('\\', '/');
        if ("/".equals(normalizedPrefix) && normalizedPath.startsWith("/")) {
            return normalizedPath.length() == 1 ? "." : normalizedPath.substring(1);
        }
        if (normalizedPath.startsWith(normalizedPrefix + "/")) {
            return normalizedPath.substring(normalizedPrefix.length() + 1);
        }
        if (normalizedPath.equals(normalizedPrefix)) {
            return ".";
        }
        return null;
    }

    private static String trimTrailingSlash(String s) {
        while (s != null && s.length() > 1 && s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }
}
