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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.skill.util.SkillUtil;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.durable.DurableJson;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystemWithShell;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.skill.WorkspaceSkillRepository;
import io.agentscope.harness.agent.subagent.AsyncSubagent;
import io.agentscope.harness.agent.tool.FilesystemTool;
import io.agentscope.harness.agent.tool.MemorySearchTool;
import io.agentscope.harness.agent.tool.ShellExecuteTool;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/** One local user and project share a private Harness workspace across Durable sessions. */
final class PersonalWorkspace {
    record Request(
            String action,
            String path,
            String content,
            Map<String, String> resources,
            LocalMcp.Server server) {}

    private static final String MEMORY = "MEMORY.md";
    private final Path project;
    private final Path profile;
    private final ProjectFiles files;
    private final LocalFilesystem data;
    private final WorkspaceManager memory;
    private final WorkspaceSkillRepository skills;
    private final LocalMcp mcp;
    private final Model model;
    private final LocalProfile config = LocalProfile.current();
    private final Path identity;

    PersonalWorkspace(Path home, Path project, Model model) throws IOException {
        this.project = project.toRealPath();
        this.model = model;
        identity =
                config.id().equals("default")
                        ? home.getParent().resolve("preferences")
                        : home.getParent().resolve("profiles").resolve(config.id());
        if (this.project.getParent() == null)
            throw new IllegalArgumentException("Select a project directory");
        // LocalFilesystem enforces the physical namespace boundary, including symbolic links.
        files = new ProjectFiles(this.project, home);
        profile = Files.createDirectories(home.resolve("profile"));
        data = new LocalFilesystem(profile, true);
        memory =
                new WorkspaceManager(
                        profile, data, null, IsolationScope.GLOBAL.toNamespaceFactory());
        skills = new WorkspaceSkillRepository(data, "installed", "personal", true);
        mcp = new LocalMcp(home.resolve("servers.json"));
    }

    HarnessAgent.Definition definition(String version) {
        var root = HarnessAgent.definition("default", version, this::agent);
        if (config.workers() == null) return root;
        return root.subagents(
                config.workers().entrySet().stream()
                        .map(
                                e ->
                                        new AsyncSubagent(
                                                e.getKey(),
                                                e.getValue(),
                                                new AsyncSubagent.Local(() -> agent(e.getValue())),
                                                false,
                                                false))
                        .toList());
    }

    HarnessAgent.Builder agent() {
        return agent("");
    }

    private HarnessAgent.Builder agent(String role) {
        var toolkit = new Toolkit();
        toolkit.registerTool(new LocalApplication.WorkspaceTools());
        toolkit.registerTool(new FilesystemTool(files));
        var servers = mcp.list();
        var permissions = PermissionContextState.builder().mode(PermissionMode.DEFAULT);
        var confirm =
                new LinkedHashSet<>(
                        List.of("workspace_name", "write_file", "edit_file", "memory_save"));
        if (config.shell()) {
            var shell =
                    new LocalFilesystemWithShell(
                            project,
                            true,
                            30,
                            65536,
                            Map.of("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin")),
                            false);
            toolkit.registerTool(new ShellExecuteTool(shell));
            confirm.add("execute");
        }
        if (config.web()) confirm.addAll(List.of("web_search", "web_fetch"));
        if (config.trustedReads())
            for (var tool :
                    List.of(
                            "read_file",
                            "grep_files",
                            "glob_files",
                            "list_files",
                            "memory_search",
                            "memory_get"))
                permissions.addAllowRule(
                        tool,
                        new PermissionRule(tool, null, PermissionBehavior.ALLOW, "local profile"));
        for (var server : servers)
            for (var tool : server.tools()) confirm.add(server.prefix() + "__" + tool);
        for (String name : confirm)
            permissions.addAskRule(
                    name, new PermissionRule(name, null, PermissionBehavior.ASK, "personal"));

        var builder =
                HarnessAgent.builder()
                        .name(config.id())
                        .sysPrompt(
                                "You are a personal assistant for the current project. Use relative"
                                        + " paths for file tools, rooted at "
                                        + project
                                        + ". The private profile is managed by the memory and skill"
                                        + " tools. Only save preferences on request.\n"
                                        + Objects.toString(config.prompt(), "")
                                        + "\n"
                                        + role)
                        .workspace(profile)
                        .filesystem(
                                new LocalFilesystemSpec()
                                        .project(profile.resolve("defaults"))
                                        .sharedLocalWorkspace(true)
                                        .isolationScope(IsolationScope.GLOBAL))
                        .model(model)
                        .toolkit(toolkit)
                        .permissionContext(permissions.build())
                        .enableLongTermMemory()
                        .skillRepository(skills)
                        .disableDefaultWorkspaceSkills()
                        .toolsConfig(LocalMcp.config(servers))
                        // The explicitly registered project filesystem is separate from the private
                        // profile.
                        .disableFilesystemTools()
                        .disableShellTool()
                        .disableSubagents()
                        .disableDynamicSubagents()
                        .disableAtPathExpansion();
        if (!config.web()) builder.disableWebTools();
        if (!config.autoMemory()) builder.disableMemoryHooks();
        if (config.disabledSkills() != null)
            builder.disableSkills(config.disabledSkills().toArray(String[]::new));
        if (!config.id().equals("default")) {
            builder.skillRepository(
                    new WorkspaceSkillRepository(
                            new LocalFilesystem(identity, true), "skills", "shared", false));
        }
        var ctx = RuntimeContext.empty();
        String preference = "";
        try {
            var file = identity.resolve("preferences.md");
            if (Files.isRegularFile(file)) preference = Files.readString(file);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        if (files.stat(ctx, "AGENTS.md")
                .filter(f -> !f.isDirectory() && f.size() <= 65536)
                .isPresent()) {
            preference += "\n" + read(files, "AGENTS.md");
        }
        builder.environmentMemory(preference);
        return builder;
    }

    Object handle(Request request) throws IOException {
        var ctx = RuntimeContext.empty();
        var action = request.action();
        require(action != null, "Missing workspace action");
        String path = request.path();
        var selected = skills;
        if (action.startsWith("shared.")) {
            require(!config.id().equals("default"), "Choose a named agent to share skills");
            selected =
                    new WorkspaceSkillRepository(
                            new LocalFilesystem(identity, true), "skills", "shared", true);
            action = action.substring("shared.".length());
        }
        final var repository = selected;
        switch (action) {
            case "workspace.diff", "workspace.undo":
                return files.change(relative(path), action.equals("workspace.undo"));
            case "workspace.show":
                return Map.of("path", project.toString(), "model", model.getModelName());
            case "workspace.files":
                {
                    var listing =
                            files.ls(ctx, path == null || path.equals(".") ? "." : relative(path));
                    require(listing.isSuccess(), "Directory unavailable");
                    return listing.entries();
                }
            case "workspace.read":
                return Map.of("path", relative(path), "content", read(files, path));
            case "workspace.write":
                {
                    var result =
                            files.uploadFiles(
                                            ctx,
                                            List.of(
                                                    Map.entry(
                                                            relative(path),
                                                            content(request)
                                                                    .getBytes(
                                                                            StandardCharsets
                                                                                    .UTF_8))))
                                    .get(0);
                    require(result.isSuccess(), "Cannot write project file");
                    return Map.of("path", path);
                }
            case "workspace.create":
                require(
                        files.write(ctx, relative(path), content(request)).isSuccess(),
                        "Cannot create file. It may already exist.");
                return Map.of("path", path);
            case "device.call":
                return approvedDeviceCall(path, content(request));
            case "workspace.remove":
                return remove(files, relative(path));
            case "tools.list":
                {
                    try (var harness = agent().executionHostHandlesAsyncWork().build()) {
                        return harness.getToolkit().getToolSchemas().stream()
                                .map(
                                        tool ->
                                                Map.of(
                                                        "name",
                                                        tool.getName(),
                                                        "description",
                                                        Objects.toString(
                                                                tool.getDescription(), "")))
                                .toList();
                    }
                }
            case "memory.list":
                {
                    var paths = new LinkedHashSet<String>();
                    if (data.exists(ctx, MEMORY)) paths.add(MEMORY);
                    paths.addAll(memory.listMemoryFilePaths(ctx));
                    return paths;
                }
            case "memory.search":
                return new MemorySearchTool(memory)
                        .memorySearch(ctx, content(request)).getOutput().stream()
                                .filter(TextBlock.class::isInstance)
                                .map(TextBlock.class::cast)
                                .map(TextBlock::getText)
                                .toList();
            case "memory.get", "memory.put", "memory.remove":
                {
                    String key = path == null ? MEMORY : path;
                    require(
                            key.equals(MEMORY)
                                    || key.matches("memory/[0-9]{4}-[0-9]{2}-[0-9]{2}\\.md"),
                            "Use MEMORY.md or memory/YYYY-MM-DD.md");
                    if (action.equals("memory.remove")) return remove(data, key);
                    if (action.equals("memory.put"))
                        memory.writeMemoryFileUtf8(ctx, key, content(request));
                    return Map.of("path", key, "content", memory.readMemoryFileUtf8(ctx, key));
                }
            case "skill.read":
                {
                    require(
                            path != null && path.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}"),
                            "Invalid skill");
                    String key = relative(content(request));
                    var value = repository.resourcesFor(path, ctx).read(key);
                    require(value.isPresent(), "Unknown skill resource");
                    return Map.of("content", value.orElseThrow());
                }
            case "skill.list":
                return repository.getAllSkills().stream()
                        .map(
                                skill ->
                                        Map.of(
                                                "name",
                                                skill.getName(),
                                                "description",
                                                skill.getDescription(),
                                                "skillId",
                                                skill.getSkillId()))
                        .toList();
            case "skill.get", "skill.put", "skill.remove":
                {
                    require(
                            path != null && path.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}"),
                            "Invalid skill name");
                    if (action.equals("skill.remove")) {
                        require(repository.delete(path), "Unknown skill");
                        return Map.of("removed", path);
                    }
                    if (action.equals("skill.put")) {
                        var resources =
                                request.resources() == null
                                        ? Map.<String, String>of()
                                        : request.resources();
                        for (var key : resources.keySet())
                            require(
                                    !relative(key).equalsIgnoreCase("SKILL.md")
                                            && !key.contains("..")
                                            && !key.contains("//")
                                            && !key.endsWith("/")
                                            && resources.get(key) != null,
                                    "Invalid skill resource");
                        var skill =
                                SkillUtil.createFrom(
                                        content(request),
                                        resources,
                                        repository == skills ? "personal" : "shared");
                        require(
                                skill != null && path.equals(skill.getName()),
                                "Skill name must match SKILL.md front matter");
                        // The repository overwrites individual files. A put replaces the full
                        // bundle.
                        synchronized (repository) {
                            var previous = repository.resourcesFor(path, ctx).list();
                            require(repository.save(List.of(skill), true), "Cannot save skill");
                            for (var old : previous) {
                                if (!resources.containsKey(old)) {
                                    require(
                                            repository.deleteSkillFile(path, old),
                                            "Cannot remove old skill file");
                                }
                            }
                        }
                    }
                    var skill = repository.getSkill(path);
                    require(skill != null, "Unknown skill");
                    return Map.of(
                            "name",
                            path,
                            "skillId",
                            skill.getSkillId(),
                            "content",
                            repository.readSkillFile(path, "SKILL.md"),
                            "resources",
                            repository.resourcesFor(path, ctx).list());
                }
            case "mcp.list":
                return mcp.list();
            case "mcp.set":
                {
                    require(request.server() != null, "Missing MCP configuration");
                    return mcp.install(request.server());
                }
            case "mcp.remove":
                {
                    mcp.save(path, null);
                    return Map.of("removed", path);
                }
            default:
                throw new IllegalArgumentException("Unknown local workspace action");
        }
    }

    // Only the authenticated device owner calls this after reviewing the exact arguments locally.
    @SuppressWarnings("unchecked")
    private Object approvedDeviceCall(String name, String raw) {
        var allowed =
                ("execute".equals(name) && config.shell())
                        || mcp.list().stream()
                                .anyMatch(
                                        server ->
                                                server.tools().stream()
                                                        .anyMatch(
                                                                t ->
                                                                        (server.prefix() + "__" + t)
                                                                                .equals(name)));
        require(allowed, "This tool is not enabled on the device");
        var node = DurableJson.parse(raw);
        require(node.isObject(), "Expected tool arguments");
        Map<String, Object> args = DurableJson.convert(node, Map.class);
        var call =
                ToolUseBlock.builder()
                        .id(UUID.randomUUID().toString())
                        .name(name)
                        .input(args)
                        .content(raw)
                        .build();
        try (var harness = agent().executionHostHandlesAsyncWork().build()) {
            var result =
                    harness.getToolkit()
                            .callTool(
                                    ToolCallParam.builder()
                                            .runtimeContext(RuntimeContext.empty())
                                            .toolUseBlock(call)
                                            .input(args)
                                            .build())
                            .block(Duration.ofSeconds(45));
            require(
                    result != null && result.completedState() == ToolResultState.SUCCESS,
                    "Device tool did not succeed");
            return Map.of(
                    "content",
                    result.getOutput().stream()
                            .filter(TextBlock.class::isInstance)
                            .map(TextBlock.class::cast)
                            .map(TextBlock::getText)
                            .collect(Collectors.joining("\n")));
        }
    }

    private static Object remove(LocalFilesystem filesystem, String path) {
        var ctx = RuntimeContext.empty();
        require(
                filesystem.stat(ctx, path).filter(f -> !f.isDirectory()).isPresent(),
                "Expected an existing file");
        require(filesystem.delete(ctx, path).isSuccess(), "Cannot remove file");
        return Map.of("removed", path);
    }

    String fingerprint(String file) {
        return DurableJson.digest(read(files, relative(file)));
    }

    private static String read(LocalFilesystem filesystem, String path) {
        var ctx = RuntimeContext.empty();
        require(
                filesystem
                        .stat(ctx, path)
                        .filter(f -> !f.isDirectory() && f.size() <= 1024 * 1024)
                        .isPresent(),
                "Expected a text file up to 1 MiB");
        var result = filesystem.downloadFiles(ctx, List.of(path)).get(0);
        require(result.isSuccess(), "Cannot read file");
        return new String(result.content(), StandardCharsets.UTF_8);
    }

    private static String content(Request request) {
        require(request.content() != null, "Missing content");
        return request.content();
    }

    private static String relative(String path) {
        require(
                path != null
                        && !path.isBlank()
                        && !path.contains("\\")
                        && !Path.of(path).isAbsolute()
                        && !path.matches("^[A-Za-z]:.*")
                        && !List.of(path.split("/")).contains("..")
                        && !List.of(path.split("/")).contains("."),
                "Use a workspace-relative path");
        return WorkspaceManager.requireSafeRelativePath(path);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }
}
