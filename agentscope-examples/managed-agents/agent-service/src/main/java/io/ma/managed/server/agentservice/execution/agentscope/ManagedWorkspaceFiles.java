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
package io.ma.managed.server.agentservice.execution.agentscope;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.agentscope.DurableWorkspaceStore;
import io.ma.managed.server.durable.ManagedWorkspaceFileDefinition;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Ordinary text files in the current Durable thread's workspace. */
public final class ManagedWorkspaceFiles implements AgentTool {
    private static final List<String> NAMESPACE = List.of("managed-workspace-files");
    private static final int MAX_PATH_BYTES = 256;
    private static final int MAX_CONTENT_BYTES = 64 * 1024;
    private static final Pattern VERSION = Pattern.compile("([1-9][0-9]{0,18})[.][0-9a-f]{64}");

    private static final class InvalidArgument extends IllegalArgumentException {
        InvalidArgument(String message) {
            super(message);
        }
    }

    private final ManagedWorkspaceFileDefinition definition;
    private final DurableWorkspaceStore workspace;
    private final ThreadKey thread;
    private final Runnable authorize;

    private ManagedWorkspaceFiles(
            ManagedWorkspaceFileDefinition definition,
            DurableWorkspaceStore workspace,
            ThreadKey thread,
            Runnable authorize) {
        this.authorize = Objects.requireNonNull(authorize);
        this.definition = definition;
        this.workspace = Objects.requireNonNull(workspace);
        this.thread = Objects.requireNonNull(thread);
    }

    public static List<String> names() {
        return ManagedWorkspaceFileDefinition.names();
    }

    public static JsonNode schema(String name) {
        return ManagedWorkspaceFileDefinition.named(name).schema();
    }

    static void checkFrozenSchema(String name, JsonNode frozen) {
        if (!names().contains(name) || !schema(name).equals(frozen))
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE,
                    "Unsupported frozen workspace tool schema: " + name);
    }

    public static void register(
            Toolkit toolkit, String name, DurableWorkspaceStore workspace, ThreadKey thread) {
        register(toolkit, name, workspace, thread, () -> {});
    }

    static void register(
            Toolkit toolkit,
            String name,
            DurableWorkspaceStore workspace,
            ThreadKey thread,
            Runnable authorize) {
        toolkit.registerAgentTool(
                new ManagedWorkspaceFiles(
                        ManagedWorkspaceFileDefinition.named(name), workspace, thread, authorize));
    }

    @Override
    public String getName() {
        return definition.name();
    }

    @Override
    public String getDescription() {
        return definition.description();
    }

    @Override
    public Map<String, Object> getParameters() {
        return definition.parameters();
    }

    @Override
    public boolean isReadOnly() {
        return definition == ManagedWorkspaceFileDefinition.READ;
    }

    @Override
    public boolean isEvictable() {
        // A head/tail preview is not a complete JSON file result.
        return false;
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        return Mono.fromCallable(
                        () -> {
                            authorize.run();
                            var args = param.getInput();
                            if (!definition.properties().keySet().containsAll(args.keySet()))
                                throw new InvalidArgument("Unexpected workspace file argument");
                            var path = path(args.get("path"));
                            if (isReadOnly()) return read(path);
                            var content = text(args.get("content"), "content", MAX_CONTENT_BYTES);
                            return write(
                                    param, path, content, args.getOrDefault("expected_version", 0));
                        })
                .onErrorResume(
                        InvalidArgument.class,
                        e -> Mono.just(ToolResultBlock.error(e.getMessage())))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private ToolResultBlock read(String path) {
        var file = workspace.get(NAMESPACE, path);
        var result = JsonNodeFactory.instance.objectNode().put("path", path);
        result.put("found", file != null);
        result.put(
                "content",
                file == null
                        ? null
                        : text(file.value().get("content"), "content", MAX_CONTENT_BYTES));
        if (file == null) result.put("version", 0);
        else result.put("version", version(path, file.version()));
        return ToolResultBlock.success(result.toString());
    }

    private ToolResultBlock write(
            ToolCallParam param, String path, String content, Object expectedVersion) {
        var call = param.getToolUseBlock();
        if (call == null || call.getId() == null || call.getId().isBlank())
            throw new InvalidArgument("A workspace write requires a tool call ID");

        long expected = position(expectedVersion);
        if (expected > 0 && !version(path, expected).equals(expectedVersion))
            return conflict(path, expectedVersion);

        // The store scopes this ID to its leased turn. Keep it bounded independently of the
        // provider ID length. CAS checks its receipt before inspecting the current file.
        String requestId = DurableJson.hash(call.getId());
        long position =
                workspace.putIfVersion(
                        requestId, NAMESPACE, path, Map.of("content", content), expected);
        if (position == 0) return conflict(path, expectedVersion);
        var result =
                JsonNodeFactory.instance
                        .objectNode()
                        .put("path", path)
                        .put("version", version(path, position));
        return ToolResultBlock.success(result.toString());
    }

    private static ToolResultBlock conflict(String path, Object expectedVersion) {
        var result =
                JsonNodeFactory.instance
                        .objectNode()
                        .put("path", path)
                        .put("error", "version_conflict");
        if (expectedVersion instanceof String token) result.put("expected_version", token);
        else result.put("expected_version", 0);
        return ToolResultBlock.text(result.toString()).withState(ToolResultState.ERROR);
    }

    // Positions are branch-local. Include the bound thread, branch and file in the validator.
    private String version(String path, long position) {
        String number = Long.toString(position);
        return number
                + "."
                + DurableJson.hash(List.of(thread, workspace.workspaceBranch(), path, number));
    }

    private static long position(Object expectedVersion) {
        if (expectedVersion instanceof String token) {
            var match = VERSION.matcher(token);
            if (match.matches()) {
                try {
                    return Long.parseLong(match.group(1));
                } catch (NumberFormatException ignored) {
                    // The decimal position exceeds the backend's signed long range.
                }
            }
        } else if (expectedVersion instanceof Number number
                && Double.isFinite(number.doubleValue())
                && DurableJson.value(number).decimalValue().signum() == 0) {
            return 0;
        }
        throw new InvalidArgument("expected_version must be an opaque file version or numeric 0");
    }

    private static String path(Object raw) {
        String path = text(raw, "path", MAX_PATH_BYTES);
        if (path.indexOf('\\') >= 0
                || path.indexOf(':') >= 0
                || path.chars().anyMatch(Character::isISOControl))
            throw new InvalidArgument(
                    "path cannot contain a backslash, colon or control character");
        if (!Normalizer.isNormalized(path, Normalizer.Form.NFC))
            throw new InvalidArgument("path must use NFC normalization");
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals(".."))
                throw new InvalidArgument("path components cannot be empty, . or ..");
            if (!part.equals(part.strip())
                    || Character.isSpaceChar(part.codePointAt(0))
                    || Character.isSpaceChar(part.codePointBefore(part.length())))
                throw new InvalidArgument("path components cannot start or end with whitespace");
        }
        return path;
    }

    private static String text(Object raw, String field, int maxBytes) {
        if (!(raw instanceof String value) || value.indexOf(0) >= 0)
            throw new InvalidArgument(field + " must be UTF-8 text without NUL");
        if (value.length() <= maxBytes) {
            // String.getBytes would silently replace unpaired UTF-16 surrogates.
            var encoder = StandardCharsets.UTF_8.newEncoder();
            try {
                if (encoder.encode(CharBuffer.wrap(value)).remaining() <= maxBytes) return value;
            } catch (CharacterCodingException invalidUtf16) {
                throw new InvalidArgument(field + " must be valid UTF-8 text");
            }
        }
        throw new InvalidArgument(field + " exceeds " + maxBytes + " UTF-8 bytes");
    }
}
