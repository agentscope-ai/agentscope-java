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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.Lease;
import io.agentscope.durable.DurableTypes.Restoration;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionSpec;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.agentscope.DurableWorkspaceStore;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;

class ManagedWorkspaceFilesTest {
    private static final String READ = "workspace_read_file";
    private static final String WRITE = "workspace_write_file";
    private static final ThreadKey THREAD =
            new ThreadKey(new SessionKey("user", "session"), "main");
    @TempDir Path directory;
    private SessionBackend backend;
    private Lease lease;
    private DurableWorkspaceStore workspace;
    private Toolkit toolkit;

    @BeforeEach
    void openWorkspace() {
        backend = LocalBackend.open(directory);
        backend.create(
                new SessionSpec(
                        THREAD.session(),
                        new ThreadBinding("test", "v1", "1"),
                        DurableJson.value(null)));
        backend.submit(THREAD, "input", DurableJson.value("first"));
        bind(THREAD, "owner-a");
    }

    private void bind(ThreadKey key, String owner) {
        lease = backend.claim(key, owner, Duration.ofMinutes(1)).orElseThrow();
        workspace =
                new DurableWorkspaceStore(new HarnessContext(backend, lease, new AtomicBoolean()));
        toolkit = new Toolkit();
        ManagedWorkspaceFiles.names()
                .forEach(
                        name ->
                                ManagedWorkspaceFiles.register(
                                        toolkit, name, workspace, lease.thread()));
    }

    @AfterEach
    void closeWorkspace() {
        backend.close();
    }

    @Test
    void individualRegistrationsMatchFrozenSchemasAndRejectModelSuppliedBindingFields() {
        assertEquals(List.of(READ, WRITE), ManagedWorkspaceFiles.names());
        for (var name : ManagedWorkspaceFiles.names()) {
            var single = new Toolkit();
            ManagedWorkspaceFiles.register(single, name, workspace, lease.thread());
            assertEquals(Set.of(name), single.getToolNames());
            var tool = single.getTool(name);
            assertEquals(name.equals(READ), tool.isReadOnly());
            assertEquals(
                    DurableJson.value(
                            Map.of(
                                    "name",
                                    name,
                                    "description",
                                    tool.getDescription(),
                                    "parameters",
                                    tool.getParameters())),
                    ManagedWorkspaceFiles.schema(name));
        }
        assertThrows(
                IllegalArgumentException.class, () -> ManagedWorkspaceFiles.schema("read_file"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        ManagedWorkspaceFiles.register(
                                toolkit, "write_file", workspace, lease.thread()));

        for (String field :
                List.of("namespace", "backend", "sessionId", "threadId", "turnId", "requestId")) {
            assertEquals(
                    ToolResultState.ERROR,
                    invoke(WRITE, "forge", Map.of("path", "note", "content", "x", field, "other"))
                            .getState(),
                    field);
        }
        var missingId =
                toolkit.getTool(WRITE)
                        .callAsync(
                                ToolCallParam.builder()
                                        .input(Map.of("path", "note", "content", "x"))
                                        .build())
                        .block();
        assertEquals(ToolResultState.ERROR, missingId.getState());
        assertFalse(read("note").required("found").asBoolean());
    }

    @Test
    void recoveryRejectsIncompatibleFrozenToolSchemas() {
        var schema = ManagedWorkspaceFiles.schema(WRITE);
        ManagedWorkspaceFiles.checkFrozenSchema(WRITE, schema);
        ((ObjectNode) schema.required("parameters")).remove("required");
        var error =
                assertThrows(
                        DurableException.class,
                        () -> ManagedWorkspaceFiles.checkFrozenSchema(WRITE, schema));
        assertEquals(DurableException.Code.INCOMPATIBLE, error.code());
    }

    @Test
    void invalidArgumentsAndCasMissesAreToolResultsButDurableFailuresPropagate() {
        var store = mock(DurableWorkspaceStore.class);
        toolkit = new Toolkit();
        ManagedWorkspaceFiles.names()
                .forEach(name -> ManagedWorkspaceFiles.register(toolkit, name, store, THREAD));
        var invalid =
                invokePreservingErrors(
                        WRITE, "invalid", Map.of("path", "../escape", "content", "new"));
        assertEquals(ToolResultState.ERROR, invalid.getState());
        verifyNoInteractions(store);

        var fenced = new DurableException(DurableException.Code.FENCED, "lost lease");
        var conflict = new DurableException(DurableException.Code.CONFLICT, "changed operation");
        when(store.workspaceBranch()).thenReturn("initial");
        when(store.get(anyList(), eq("note")))
                .thenReturn(new StoreItem("note", Map.of("content", "old"), 7))
                .thenThrow(fenced);
        when(store.putIfVersion(anyString(), anyList(), eq("note"), anyMap(), eq(7L)))
                .thenReturn(0L)
                .thenThrow(conflict);
        var readArgs = Map.<String, Object>of("path", "note");
        String token = version(invokePreservingErrors(READ, "read", readArgs));
        var writeArgs =
                Map.<String, Object>of("path", "note", "content", "new", "expected_version", token);
        assertConflict(invokePreservingErrors(WRITE, "stale", writeArgs), token);
        assertSame(
                conflict,
                assertThrows(
                        DurableException.class,
                        () -> invokePreservingErrors(WRITE, "changed", writeArgs)));
        verify(store).get(anyList(), eq("note"));
        assertSame(
                fenced,
                assertThrows(
                        DurableException.class,
                        () -> invokePreservingErrors(READ, "fenced", readArgs)));
    }

    @Test
    void missingAndEmptyAreDistinctAndOrdinaryFilesCannotOverwriteDefinitionFiles() {
        String path = "skills/note.md";
        var definitions = List.of("workspace");
        workspace.put(definitions, path, Map.of("content", "definition"));
        var missing = read(path);
        assertEquals(path, missing.required("path").asText());
        assertFalse(missing.required("found").asBoolean());
        assertTrue(missing.required("content").isNull());
        assertEquals(0, missing.required("version").asLong());

        String created = version(create("create", path, ""));
        var empty = read(path);
        assertFalse(created.isEmpty());
        assertTrue(empty.required("found").asBoolean());
        assertEquals("", empty.required("content").textValue());
        assertEquals(created, empty.required("version").textValue());
        assertEquals("definition", workspace.get(definitions, path).value().get("content"));
    }

    @Test
    void repeatedReadCallObservesCurrentCommittedContentAndVersion() {
        var args = Map.<String, Object>of("path", "note");
        String first = version(create("create", "note", "first"));
        assertEquals(
                first, success(invoke(READ, "same-read", args)).required("version").textValue());
        String second = version(update("edit", "note", "second", first));
        var retried = success(invoke(READ, "same-read", args));
        assertEquals(second, retried.required("version").textValue());
        assertEquals("second", retried.required("content").textValue());
    }

    @Test
    void rejectsPathAliasesAndInvalidUnicodeWithoutChangingCanonicalFile() {
        String canonical = "notes/café";
        var created =
                success(invoke(WRITE, "create", Map.of("path", canonical, "content", "original")));
        for (String path :
                List.of(
                        "",
                        " ",
                        "/notes/café",
                        "notes//café",
                        "notes/./café",
                        "notes/a/../café",
                        "../notes/café",
                        "notes/café/",
                        "notes\\café",
                        "C:/notes/café",
                        "C:note",
                        "notes/ café",
                        "notes/café ",
                        "notes/\u00a0café",
                        "notes/café\u2007",
                        "notes/\u202f",
                        "notes/cafe\u0301",
                        "notes/\0",
                        "notes/\n",
                        "notes/\uD800",
                        "é".repeat(128) + "a")) {
            var args =
                    Map.<String, Object>of(
                            "path",
                            path,
                            "content",
                            "changed",
                            "expected_version",
                            created.required("version").textValue());
            assertEquals(ToolResultState.ERROR, invoke(WRITE, "invalid", args).getState(), path);
            assertEquals(
                    ToolResultState.ERROR,
                    invoke(READ, "read", Map.of("path", path)).getState(),
                    path);
        }
        assertEquals("original", read(canonical).required("content").asText());
        var pathAtLimit = "é".repeat(128);
        assertEquals(
                pathAtLimit,
                success(invoke(WRITE, "boundary", Map.of("path", pathAtLimit, "content", "ok")))
                        .required("path")
                        .asText());
    }

    @Test
    void utf8LimitCountsBytesAndPreservesWhitespaceAndSupplementaryCharacters() {
        String content = "🙂".repeat(16383) + "\t\r\n\"";
        assertEquals(65536, content.getBytes(StandardCharsets.UTF_8).length);
        success(invoke(WRITE, "boundary", Map.of("path", "note", "content", content)));
        assertEquals(content, read("note").required("content").textValue());
        for (String invalid : List.of(content + "!", "\uD800", "\uDC00", "a\0b")) {
            assertEquals(
                    ToolResultState.ERROR,
                    invoke(WRITE, "invalid", Map.of("path", "new", "content", invalid)).getState());
        }
        assertFalse(read("new").required("found").asBoolean());
    }

    @Test
    void creationAcceptsOnlyAnAbsentVersionOrNumericZero() {
        for (Object invalid :
                Arrays.asList(
                        null,
                        -1,
                        1,
                        0.5,
                        "0",
                        "",
                        "other",
                        true,
                        BigInteger.ONE.shiftLeft(64),
                        "9999999999999999999." + "a".repeat(64))) {
            var args = new HashMap<String, Object>(Map.of("path", "note", "content", "text"));
            args.put("expected_version", invalid);
            assertEquals(
                    ToolResultState.ERROR,
                    invoke(WRITE, "invalid", args).getState(),
                    String.valueOf(invalid));
        }
        assertFalse(read("note").required("found").asBoolean());
        version(update("explicit-zero", "note", "created", 0));
        assertConflict(update("stale-create", "note", "stale", 0), 0);
        assertConflict(update("decimal-zero", "note", "stale", 0.0), 0);
    }

    @Test
    void concurrentUpdatesWithOneExpectedVersionHaveOneWinner() {
        String initial = version(create("create", "note", "initial"));
        workspace.put(List.of("other"), "unrelated", Map.of());
        var left =
                invokeAsync(
                        WRITE,
                        "left",
                        Map.of("path", "note", "content", "left", "expected_version", initial));
        var right =
                invokeAsync(
                        WRITE,
                        "right",
                        Map.of("path", "note", "content", "right", "expected_version", initial));
        var pair = Mono.zip(left, right).block();
        boolean leftWon = pair.getT1().getState() == ToolResultState.SUCCESS;
        var written = success(leftWon ? pair.getT1() : pair.getT2());
        assertConflict(leftWon ? pair.getT2() : pair.getT1(), initial);
        String version = written.required("version").textValue();
        assertNotEquals(initial, version);
        var current = read("note");
        assertEquals(version, current.required("version").textValue());
        assertEquals(leftWon ? "left" : "right", current.required("content").asText());
    }

    @Test
    void reopenedBackendHonorsOriginalSuccessAndConflictBeforeCurrentVersion() {
        String created = version(create("create", "note", "first"));
        String edited = version(update("edit", "note", "second", created));
        assertConflict(create("stale-create", "note", "stale"), 0);

        // Orderly handoff, with fresh backend, store and toolkit instances on the same SQLite data.
        var old = lease;
        backend.release(old, Duration.ZERO);
        backend.close();
        backend = LocalBackend.open(directory);
        bind(THREAD, "owner-b");
        assertEquals(old.turnId(), lease.turnId());
        assertTrue(lease.epoch() > old.epoch());

        assertEquals(created, version(create("create", "note", "first")));
        assertEquals(edited, version(update("edit", "note", "second", created)));
        for (var changed :
                List.of(
                        create("create", "other", "first"),
                        create("create", "note", "different"),
                        update("create", "note", "first", edited))) {
            assertEquals(ToolResultState.ERROR, changed.getState());
            assertTrue(output(changed).contains("identity changed"), output(changed));
        }
        var current = read("note");
        assertEquals(edited, current.required("version").textValue());
        assertEquals("second", current.required("content").textValue());
        assertFalse(read("other").required("found").asBoolean());

        // After deletion the original create precondition is true again, but its conflict is final.
        var file = backend.resourceSnapshot(lease, null).values().get(0);
        workspace.delete(file.namespace(), file.key());
        assertConflict(create("stale-create", "note", "stale"), 0);
        assertFalse(read("note").required("found").asBoolean());
    }

    @Test
    void sameProviderCallIdInDifferentDurableTurnsCanWriteDifferentValues() {
        String first = version(create("same", "note", "first"));
        String firstTurn = lease.turnId();
        finishTurn();
        backend.submit(THREAD, "next", DurableJson.value("second"));
        bind(THREAD, "owner-b");
        assertNotEquals(firstTurn, lease.turnId());
        assertNotEquals(first, version(update("same", "note", "second", first)));
        assertEquals("second", read("note").required("content").textValue());
    }

    @Test
    void restoredBranchRejectsOldTokenForSameFileAtSameNumericPosition() {
        String original = version(create("create", "note", "first"));
        var before = backend.resourceSnapshot(lease, null);
        finishTurn();
        var checkpoint = backend.checkpoint(THREAD, 1);
        backend.restore(
                new Restoration(
                        "restore",
                        1,
                        checkpoint.definition(),
                        checkpoint.checkpoint(),
                        List.of(),
                        before.values(),
                        false));
        backend.submit(THREAD, "next", DurableJson.value("after restore"));
        bind(THREAD, "owner-b");
        var after = backend.resourceSnapshot(lease, null);
        assertEquals(before.values(), after.values());
        assertNotEquals(before.version().branch(), after.version().branch());

        String restored = read("note").required("version").textValue();
        assertNotEquals(original, restored);
        assertConflict(update("stale", "note", "wrong branch", original), original);
        assertEquals("first", read("note").required("content").textValue());
        version(update("valid", "note", "new branch", restored));
    }

    @Test
    void versionTokensAreBoundToTheTrustedThreadAndCanonicalPath() {
        String first = version(create("create", "note", "first"));
        // Both fresh threads have branch "initial" and their first file has position one.
        var other = new ThreadKey(new SessionKey("other-user", "session"), "main");
        backend.create(
                new SessionSpec(
                        other.session(),
                        new ThreadBinding("test", "v1", "1"),
                        DurableJson.value(null)));
        backend.submit(other, "input", DurableJson.value("input"));
        bind(other, "other-owner");
        String second = version(create("create", "note", "second"));
        assertNotEquals(first, second);
        assertConflict(update("cross-thread", "note", "wrong", first), first);
        assertEquals("second", read("note").required("content").textValue());

        String anotherPath = version(create("other-file", "other", "original"));
        assertConflict(update("cross-path", "other", "wrong", second), second);
        // A token for a different path was rejected before consuming the CAS request ID.
        version(update("cross-path", "other", "updated", anotherPath));
    }

    private void finishTurn() {
        backend.commit(
                lease,
                new Commit(
                        "finish",
                        backend.frame(lease).turn().revision(),
                        DurableJson.value(Map.of()),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        TurnStatus.SUCCEEDED,
                        null,
                        DurableJson.value("done"),
                        null));
    }

    private ToolResultBlock create(String id, String path, String content) {
        return invoke(WRITE, id, Map.of("path", path, "content", content));
    }

    private ToolResultBlock update(String id, String path, String content, Object version) {
        return invoke(
                WRITE, id, Map.of("path", path, "content", content, "expected_version", version));
    }

    private static String version(ToolResultBlock result) {
        var token = success(result).required("version");
        assertTrue(token.isTextual());
        return token.textValue();
    }

    private ToolCallParam.Builder call(String name, String id, Map<String, Object> args) {
        return ToolCallParam.builder()
                .toolUseBlock(ToolUseBlock.builder().name(name).id(id).input(args).build())
                .runtimeContext(RuntimeContext.builder().turnId(lease.turnId()).build());
    }

    private Mono<ToolResultBlock> invokeAsync(String name, String id, Map<String, Object> args) {
        return toolkit.callTool(call(name, id, args).build());
    }

    private ToolResultBlock invokePreservingErrors(
            String name, String id, Map<String, Object> args) {
        return toolkit.callTool(call(name, id, args).propagateErrors(true).build()).block();
    }

    private ToolResultBlock invoke(String name, String id, Map<String, Object> args) {
        return invokeAsync(name, id, args).block();
    }

    private JsonNode read(String path) {
        return success(invoke(READ, "read", Map.of("path", path)));
    }

    private static void assertConflict(ToolResultBlock result, Object expected) {
        assertEquals(ToolResultState.ERROR, result.getState());
        var conflict = DurableJson.parse(output(result));
        assertEquals("version_conflict", conflict.required("error").asText());
        assertEquals(DurableJson.value(expected), conflict.required("expected_version"));
    }

    private static JsonNode success(ToolResultBlock result) {
        assertEquals(ToolResultState.SUCCESS, result.getState(), () -> output(result));
        return DurableJson.parse(output(result));
    }

    private static String output(ToolResultBlock result) {
        return ((TextBlock) result.getOutput().get(0)).getText();
    }
}
