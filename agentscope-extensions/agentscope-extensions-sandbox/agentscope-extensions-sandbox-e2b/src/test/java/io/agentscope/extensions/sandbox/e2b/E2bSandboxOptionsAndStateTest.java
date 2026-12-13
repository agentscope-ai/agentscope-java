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
package io.agentscope.extensions.sandbox.e2b;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxAcquireResult;
import io.agentscope.harness.agent.sandbox.SandboxContext;
import io.agentscope.harness.agent.sandbox.SandboxManager;
import io.agentscope.harness.agent.sandbox.SessionSandboxStateStore;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.layout.FileEntry;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshot;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

class E2bSandboxOptionsAndStateTest {

    @Test
    void executionRootAloneAlignsDefaultManifest() {
        var context = new E2bFilesystemSpec().workspaceRoot("/home/user").toSandboxContext();
        assertEquals("/home/user", context.getClientOptions().getWorkspaceRoot());
        assertEquals("/home/user", context.getWorkspaceSpec().getRoot());
    }

    @Test
    void defaultManifestWithEnvironmentIsNotAnExplicitRootConflict() {
        WorkspaceSpec supplied = new WorkspaceSpec();
        supplied.getEnvironment().put("KEEP", "yes");
        supplied.getEntries().put("README.md", new FileEntry("keep"));
        for (boolean manifestFirst : new boolean[] {true, false}) {
            E2bFilesystemSpec spec = new E2bFilesystemSpec();
            WorkspaceSpec manifest = supplied.copy();
            if (manifestFirst) {
                spec.workspaceSpec(manifest).workspaceRoot("/home/user");
            } else {
                spec.workspaceRoot("/home/user").workspaceSpec(manifest);
            }
            var context = spec.toSandboxContext();
            assertEquals("/home/user", context.getClientOptions().getWorkspaceRoot());
            assertEquals("/home/user", context.getWorkspaceSpec().getRoot());
            assertEquals("yes", context.getWorkspaceSpec().getEnvironment().get("KEEP"));
            assertEquals(
                    "keep",
                    ((FileEntry) context.getWorkspaceSpec().getEntries().get("README.md"))
                            .getContent());
            assertEquals("/workspace", manifest.getRoot());
            assertFalse(manifest.isRootExplicitlySet());
            assertEquals("/workspace", supplied.getRoot());
        }
    }

    @Test
    void explicitlySettingDefaultRootStillConflicts() {
        WorkspaceSpec supplied = new WorkspaceSpec();
        supplied.setRoot("/workspace");
        for (boolean manifestFirst : new boolean[] {true, false}) {
            E2bFilesystemSpec spec = new E2bFilesystemSpec();
            if (manifestFirst) {
                spec.workspaceSpec(supplied.copy()).workspaceRoot("/home/user");
            } else {
                spec.workspaceRoot("/home/user").workspaceSpec(supplied.copy());
            }
            IllegalArgumentException failure =
                    assertThrows(IllegalArgumentException.class, spec::toSandboxContext);
            assertTrue(
                    failure.getMessage()
                            .contains("workspaceRoot and workspaceSpec.root must match"));
        }
    }

    @Test
    void defaultManifestAloneKeepsE2bDefaultRoot() {
        var context = new E2bFilesystemSpec().workspaceSpec(new WorkspaceSpec()).toSandboxContext();
        assertEquals("/home/user", context.getClientOptions().getWorkspaceRoot());
        assertEquals("/home/user", context.getWorkspaceSpec().getRoot());
    }

    @Test
    void invalidWorkspaceRootsFailBeforeSandboxCreation() {
        for (String root : new String[] {null, "", "relative"}) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new E2bFilesystemSpec().workspaceRoot(root).toSandboxContext());
        }
    }

    @Test
    void workspaceSpecAloneSetsExecutionRootWithoutMutatingCaller() {
        WorkspaceSpec supplied = new WorkspaceSpec();
        supplied.setRoot("/custom/root/");
        supplied.setEnvironment(java.util.Map.of("EXAMPLE", "value"));
        var context = new E2bFilesystemSpec().workspaceSpec(supplied).toSandboxContext();
        assertEquals("/custom/root", context.getClientOptions().getWorkspaceRoot());
        assertEquals("/custom/root", context.getWorkspaceSpec().getRoot());
        assertEquals("value", context.getWorkspaceSpec().getEnvironment().get("EXAMPLE"));
        assertEquals("/custom/root/", supplied.getRoot());
    }

    @Test
    void conflictingExplicitRootsFailInEitherSetterOrder() {
        WorkspaceSpec supplied = new WorkspaceSpec();
        supplied.setRoot("/other");
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new E2bFilesystemSpec()
                                .workspaceRoot("/home/user")
                                .workspaceSpec(supplied)
                                .toSandboxContext());
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new E2bFilesystemSpec()
                                .workspaceSpec(supplied)
                                .workspaceRoot("/home/user")
                                .toSandboxContext());
        supplied.setRoot("/home/user/");
        assertEquals(
                "/home/user",
                new E2bFilesystemSpec()
                        .workspaceSpec(supplied)
                        .workspaceRoot("/home/user")
                        .toSandboxContext()
                        .getWorkspaceSpec()
                        .getRoot());
    }

    @Test
    void resumedLegacyStateKeepsActualExecutionRoot() {
        E2bSandboxState state = new E2bSandboxState();
        state.setWorkspaceRoot("/old/session");
        WorkspaceSpec manifest = new WorkspaceSpec();
        manifest.setEnvironment(java.util.Map.of("KEEP", "yes"));
        state.setWorkspaceSpec(manifest);
        E2bSandboxClientOptions options = new E2bSandboxClientOptions();
        options.setWorkspaceRoot("/new/config");
        var sandbox = new E2bSandboxClient(options, null).resume(state);
        assertEquals("/old/session", state.getWorkspaceRoot());
        assertEquals("/old/session", sandbox.getState().getWorkspaceSpec().getRoot());
        assertEquals("yes", state.getWorkspaceSpec().getEnvironment().get("KEEP"));
        assertEquals("/workspace", manifest.getRoot());
    }

    // The sandbox root has to be an absolute in-sandbox path, which the client insists on. This
    // test uses a host directory for it so that it can read the materialized files, and a host
    // directory only passes for an in-sandbox path on a POSIX host (#4460).
    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void resumedLegacyStateMaterializesEntriesUnderSavedExecutionRoot(@TempDir Path temp)
            throws Exception {
        Path legacyRoot = temp.resolve("legacy-manifest");
        Path executionRoot = temp.resolve("saved-execution");
        WorkspaceSpec manifest = new WorkspaceSpec();
        manifest.setRoot(legacyRoot.toString());
        manifest.getEntries().put("restored.txt", new FileEntry("saved content"));
        E2bSandboxState state = new E2bSandboxState();
        state.setWorkspaceSpec(manifest);
        state.setWorkspaceRoot(executionRoot.toString());
        state.setSandboxId("saved-sandbox");

        try (var server = new okhttp3.mockwebserver.MockWebServer()) {
            server.start();
            server.enqueue(
                    new okhttp3.mockwebserver.MockResponse()
                            .setResponseCode(200)
                            .setBody("{\"sandboxID\":\"saved-sandbox\"}"));
            E2bSandboxClientOptions options = new E2bSandboxClientOptions();
            options.setApiKey("test-key");
            options.setApiBaseUrl(server.url("/").toString());
            E2bSandbox sandbox = spy(new E2bSandbox(state, options));
            // The local platform stub reconnects the sandbox; no envd process is required.
            doNothing().when(sandbox).doSetupWorkspace();

            sandbox.start();

            assertEquals("saved content", Files.readString(executionRoot.resolve("restored.txt")));
            assertFalse(Files.exists(legacyRoot.resolve("restored.txt")));
            assertEquals(legacyRoot.toString(), manifest.getRoot());
            assertTrue(sandbox.isRunning());
        }
    }

    @Test
    void defaultFilesystemWorkspaceMatchesClientRoot() {
        var context = new E2bFilesystemSpec().toSandboxContext();
        assertEquals(
                context.getClientOptions().getWorkspaceRoot(),
                context.getWorkspaceSpec().getRoot());
    }

    @Test
    void customFilesystemWorkspaceMatchesClientRoot() {
        var context = new E2bFilesystemSpec().workspaceRoot("/custom/workspace").toSandboxContext();
        assertEquals("/custom/workspace", context.getWorkspaceSpec().getRoot());
    }

    @Test
    void stateSnapshotIdsNullBecomesEmpty() {
        E2bSandboxState s = new E2bSandboxState();
        s.setSnapshotIds(null);
        assertNotNull(s.getSnapshotIds());
        assertTrue(s.getSnapshotIds().isEmpty());
        s.setSnapshotIds(List.of("a", "b"));
        assertEquals(List.of("a", "b"), s.getSnapshotIds());
    }

    @Test
    void stateCodecNullDefaultsToProto() {
        E2bSandboxState s = new E2bSandboxState();
        s.setCodec(null);
        assertEquals(E2bCodec.PROTO, s.getCodec());
        s.setCodec(E2bCodec.JSON);
        assertEquals(E2bCodec.JSON, s.getCodec());
    }

    @Test
    void statePersistenceModeNullDefaultsToTar() {
        E2bSandboxState s = new E2bSandboxState();
        s.setPersistenceMode(null);
        assertEquals(E2bPersistenceMode.TAR, s.getPersistenceMode());
    }

    @Test
    void optionsSnapshotRetentionAndCodec() {
        E2bSandboxClientOptions opt = new E2bSandboxClientOptions();
        assertEquals(0, opt.getSnapshotRetention());
        opt.setSnapshotRetention(3);
        assertEquals(3, opt.getSnapshotRetention());
        opt.setSnapshotRetention(0);
        assertEquals(0, opt.getSnapshotRetention());

        assertEquals(E2bCodec.PROTO, opt.getCodec());
        opt.setCodec(E2bCodec.JSON);
        assertEquals(E2bCodec.JSON, opt.getCodec());
        opt.setCodec(null);
        assertEquals(E2bCodec.PROTO, opt.getCodec());

        assertEquals(E2bPersistenceMode.TAR, opt.getPersistenceMode());
        opt.setPersistenceMode(E2bPersistenceMode.NATIVE_SNAPSHOT);
        assertEquals(E2bPersistenceMode.NATIVE_SNAPSHOT, opt.getPersistenceMode());
        opt.setPersistenceMode(null);
        assertEquals(E2bPersistenceMode.TAR, opt.getPersistenceMode());
    }

    @Test
    void optionsGetType() {
        assertEquals("e2b", new E2bSandboxClientOptions().getType());
    }

    @Test
    void filesystemSpecSnapshotRetentionAndCodec() {
        E2bFilesystemSpec spec = new E2bFilesystemSpec();
        spec.snapshotRetention(5);
        assertEquals(5, ((E2bSandboxClientOptions) spec.clientOptions()).getSnapshotRetention());
        spec.snapshotRetention(0);
        assertEquals(0, ((E2bSandboxClientOptions) spec.clientOptions()).getSnapshotRetention());

        spec.codec(E2bCodec.JSON);
        assertEquals(E2bCodec.JSON, ((E2bSandboxClientOptions) spec.clientOptions()).getCodec());
        spec.codec(E2bCodec.PROTO);
        assertEquals(E2bCodec.PROTO, ((E2bSandboxClientOptions) spec.clientOptions()).getCodec());

        spec.apiKey("k")
                .apiBaseUrl("https://example.com")
                .domain("example.com")
                .templateId("tpl")
                .workspaceRoot("/ws")
                .sandboxTimeoutSeconds(60)
                .runUser("u")
                .persistenceMode(E2bPersistenceMode.NATIVE_SNAPSHOT)
                .connectTimeoutSeconds(10)
                .readTimeoutSeconds(20)
                .maxRetries(2);
        E2bSandboxClientOptions o = (E2bSandboxClientOptions) spec.clientOptions();
        assertEquals("k", o.getApiKey());
        assertEquals("https://example.com", o.getApiBaseUrl());
        assertEquals("example.com", o.getDomain());
        assertEquals("tpl", o.getTemplateId());
        assertEquals("/ws", o.getWorkspaceRoot());
        assertEquals(60, o.getSandboxTimeoutSeconds());
        assertEquals("u", o.getRunUser());
        assertEquals(E2bPersistenceMode.NATIVE_SNAPSHOT, o.getPersistenceMode());
        assertEquals(10, o.getConnectTimeoutSeconds());
        assertEquals(20, o.getReadTimeoutSeconds());
        assertEquals(2, o.getMaxRetries());
        assertNotNull(spec.createClient());
        assertNotNull(spec.workspaceSpec());
        assertNotNull(spec.snapshotSpec());
    }

    @Test
    void filesystemSpecWorkspaceRootDrivesEffectiveWorkspaceSpec() {
        E2bFilesystemSpec spec = new E2bFilesystemSpec().workspaceRoot("/mnt/data/ws");
        SandboxContext context = spec.toSandboxContext();
        E2bSandboxClient client = (E2bSandboxClient) context.getClient();

        Sandbox sandbox =
                client.create(
                        context.getWorkspaceSpec(),
                        null,
                        (E2bSandboxClientOptions) context.getClientOptions());

        E2bSandboxState state = (E2bSandboxState) sandbox.getState();
        assertEquals("/mnt/data/ws", state.getWorkspaceRoot());
    }

    @Test
    void clientCreateAndResumePreservesCodec() throws Exception {
        E2bSandboxClientOptions defaults = new E2bSandboxClientOptions();
        defaults.setCodec(E2bCodec.JSON);
        defaults.setPersistenceMode(E2bPersistenceMode.NATIVE_SNAPSHOT);
        defaults.setTemplateId("tpl-1");
        defaults.setSnapshotRetention(2);
        E2bSandboxClient client = new E2bSandboxClient(defaults, null);

        // create without call options -> uses defaults
        io.agentscope.harness.agent.sandbox.Sandbox sandbox =
                client.create(new WorkspaceSpec(), null, null);
        assertNotNull(sandbox);
        E2bSandboxState created = getE2bState(sandbox);
        assertEquals("tpl-1", created.getTemplateId());
        String json = client.serializeState(created);
        assertTrue(json.contains("tpl-1"));

        // resume preserves codec from state
        E2bSandboxState state = new E2bSandboxState();
        state.setWorkspaceSpec(new WorkspaceSpec());
        state.setCodec(E2bCodec.JSON);
        state.setSandboxId("old");
        io.agentscope.harness.agent.sandbox.Sandbox resumed = client.resume(state);
        assertNotNull(resumed);
    }

    @Test
    void clientMergeOverridesAndNullHandling() throws Exception {
        E2bSandboxClientOptions defaults = new E2bSandboxClientOptions();
        defaults.setApiKey("default-key");
        defaults.setSnapshotRetention(1);
        defaults.setMaxRetries(1);
        E2bSandboxClient client = new E2bSandboxClient(defaults, null);

        E2bSandboxClientOptions call = new E2bSandboxClientOptions();
        call.setApiKey("call-key");
        call.setSnapshotRetention(5);
        call.setMaxRetries(3);
        call.setConnectTimeoutSeconds(99);
        call.setReadTimeoutSeconds(99);
        call.setPersistenceMode(E2bPersistenceMode.NATIVE_SNAPSHOT);
        call.setCodec(E2bCodec.JSON);

        io.agentscope.harness.agent.sandbox.Sandbox s =
                client.create(new WorkspaceSpec(), null, call);
        // verify merged values via state
        E2bSandboxState st = getE2bState(s);
        assertEquals(E2bCodec.JSON, st.getCodec());
        assertEquals(E2bPersistenceMode.NATIVE_SNAPSHOT, st.getPersistenceMode());

        // null call
        io.agentscope.harness.agent.sandbox.Sandbox s2 =
                client.create(new WorkspaceSpec(), null, null);
        assertNotNull(s2);

        // resume with wrong type
        try {
            client.resume(new io.agentscope.harness.agent.sandbox.SandboxState() {});
            assertTrue(false, "should throw");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("Expected E2bSandboxState"));
        }

        // delete is no-op
        client.delete(s);
        // serialize/deserialize round-trip with snapshotIds
        E2bSandboxState withIds = new E2bSandboxState();
        withIds.setWorkspaceSpec(new WorkspaceSpec());
        withIds.setSessionId("sid");
        withIds.setSnapshotIds(List.of("snap-1", "snap-2"));
        String ser = client.serializeState(withIds);
        assertTrue(ser.contains("snap-1"));
        io.agentscope.harness.agent.sandbox.SandboxState deser = client.deserializeState(ser);
        assertTrue(deser instanceof E2bSandboxState);
        assertEquals(List.of("snap-1", "snap-2"), ((E2bSandboxState) deser).getSnapshotIds());

        // create client with null defaults
        E2bSandboxClient c2 = new E2bSandboxClient(null, null);
        assertNotNull(c2.create(new WorkspaceSpec(), null, null));
    }

    @Test
    void snapshotNameFormat() throws Exception {
        // via reflection invoke private snapshotName
        java.lang.reflect.Method m = E2bSandbox.class.getDeclaredMethod("snapshotName");
        m.setAccessible(true);
        String name = (String) m.invoke(null);
        assertTrue(name.matches("^agentscope-[0-9a-f]{8}-\\d{13}$"), name);
    }

    @Test
    void shutdownSkipsWhenNotOwnedOrNoSandboxId() throws Exception {
        E2bSandboxState state = new E2bSandboxState();
        state.setWorkspaceSpec(new WorkspaceSpec());
        state.setSandboxOwned(false);
        state.setSandboxId("sbx-1");
        E2bSandboxClientOptions opt = new E2bSandboxClientOptions();
        opt.setSnapshotRetention(2);
        E2bSandbox sandbox = new E2bSandbox(state, opt);
        sandbox.shutdown(); // should return immediately

        state.setSandboxOwned(true);
        state.setSandboxId(null);
        sandbox.shutdown(); // no kill

        state.setSandboxId("   ");
        sandbox.shutdown();
    }

    @Test
    void clientMergeRetentionCallUnsetKeepsDefault() throws Exception {
        E2bSandboxClientOptions defaults = new E2bSandboxClientOptions();
        defaults.setSnapshotRetention(2);
        E2bSandboxClient client = new E2bSandboxClient(defaults, null);

        io.agentscope.harness.agent.sandbox.Sandbox unset =
                client.create(new WorkspaceSpec(), null, new E2bSandboxClientOptions());
        assertEquals(2, mergedRetention(unset));

        E2bSandboxClientOptions call = new E2bSandboxClientOptions();
        call.setSnapshotRetention(5);
        io.agentscope.harness.agent.sandbox.Sandbox over =
                client.create(new WorkspaceSpec(), null, call);
        assertEquals(5, mergedRetention(over));
    }

    private static int mergedRetention(io.agentscope.harness.agent.sandbox.Sandbox sandbox)
            throws Exception {
        java.lang.reflect.Field f = E2bSandbox.class.getDeclaredField("opt");
        f.setAccessible(true);
        return ((E2bSandboxClientOptions) f.get(sandbox)).getSnapshotRetention();
    }

    private static E2bSandboxState getE2bState(io.agentscope.harness.agent.sandbox.Sandbox sandbox)
            throws Exception {
        java.lang.reflect.Field f = E2bSandbox.class.getDeclaredField("e2bState");
        f.setAccessible(true);
        return (E2bSandboxState) f.get(sandbox);
    }

    @Test
    void shutdownCleanupWithMockServer() throws Exception {
        okhttp3.mockwebserver.MockWebServer server = new okhttp3.mockwebserver.MockWebServer();
        server.start();
        try {
            server.enqueue(new okhttp3.mockwebserver.MockResponse().setResponseCode(200));
            server.enqueue(new okhttp3.mockwebserver.MockResponse().setResponseCode(200));
            server.enqueue(new okhttp3.mockwebserver.MockResponse().setResponseCode(200));

            E2bSandboxState state = new E2bSandboxState();
            state.setWorkspaceSpec(new WorkspaceSpec());
            state.setSandboxOwned(true);
            state.setSandboxId("sbx-123");
            state.setSnapshotIds(
                    new java.util.ArrayList<>(List.of("snap-1", "snap-2", "snap-3", "snap-4")));

            E2bSandboxClientOptions opt = new E2bSandboxClientOptions();
            opt.setApiKey("test-key");
            opt.setApiBaseUrl(server.url("/").toString());
            opt.setSnapshotRetention(2);
            opt.setMaxRetries(1);

            E2bSandbox sandbox = new E2bSandbox(state, opt);
            sandbox.shutdown();

            // kill + 2 deletes = 3 requests
            assertEquals(3, server.getRequestCount());
            assertEquals(List.of("snap-3", "snap-4"), state.getSnapshotIds());
        } finally {
            server.shutdown();
        }
    }

    @Test
    void shutdownCleanupSkippedWhenRetentionZero() throws Exception {
        okhttp3.mockwebserver.MockWebServer server = new okhttp3.mockwebserver.MockWebServer();
        server.start();
        try {
            server.enqueue(new okhttp3.mockwebserver.MockResponse().setResponseCode(200));
            E2bSandboxState state = new E2bSandboxState();
            state.setWorkspaceSpec(new WorkspaceSpec());
            state.setSandboxOwned(true);
            state.setSandboxId("sbx-1");
            state.setSnapshotIds(new java.util.ArrayList<>(List.of("snap-1", "snap-2")));

            E2bSandboxClientOptions opt = new E2bSandboxClientOptions();
            opt.setApiKey("k");
            opt.setApiBaseUrl(server.url("/").toString());
            opt.setSnapshotRetention(0);
            E2bSandbox sb = new E2bSandbox(state, opt);
            sb.shutdown();
            // only kill, no cleanup
            assertEquals(1, server.getRequestCount());
            assertEquals(List.of("snap-1", "snap-2"), state.getSnapshotIds());
        } finally {
            server.shutdown();
        }
    }

    @Test
    void persistWorkspaceNativeSnapshotAddsId() throws Exception {
        okhttp3.mockwebserver.MockWebServer server = new okhttp3.mockwebserver.MockWebServer();
        server.start();
        try {
            server.enqueue(
                    new okhttp3.mockwebserver.MockResponse()
                            .setBody("{\"snapshotID\":\"team/agentscope-abc:tag\"}"));

            E2bSandboxState state = new E2bSandboxState();
            state.setWorkspaceSpec(new WorkspaceSpec());
            state.setSandboxId("sbx-1");
            state.setPersistenceMode(E2bPersistenceMode.NATIVE_SNAPSHOT);
            state.setCodec(E2bCodec.PROTO);

            E2bSandboxClientOptions opt = new E2bSandboxClientOptions();
            opt.setApiKey("k");
            opt.setApiBaseUrl(server.url("/").toString());
            opt.setMaxRetries(1);
            E2bSandbox sandbox = new E2bSandbox(state, opt);

            java.lang.reflect.Method m = E2bSandbox.class.getDeclaredMethod("doPersistWorkspace");
            m.setAccessible(true);
            try (java.io.InputStream in = (java.io.InputStream) m.invoke(sandbox)) {
                byte[] bytes = in.readAllBytes();
                String decoded = E2bSnapshotRefs.decodeSnapshotIdIfPresent(bytes);
                assertEquals("team/agentscope-abc:tag", decoded);
                assertEquals(List.of("team/agentscope-abc:tag"), state.getSnapshotIds());
            }
            assertEquals("/sandboxes/sbx-1/snapshots", server.takeRequest().getPath());
        } finally {
            server.shutdown();
        }
    }

    @Test
    void persistWorkspaceNativeSnapshotThrowsWhenMissingId() throws Exception {
        okhttp3.mockwebserver.MockWebServer server = new okhttp3.mockwebserver.MockWebServer();
        server.start();
        try {
            server.enqueue(new okhttp3.mockwebserver.MockResponse().setBody("{}"));
            E2bSandboxState state = new E2bSandboxState();
            state.setWorkspaceSpec(new WorkspaceSpec());
            state.setSandboxId("sbx-1");
            state.setPersistenceMode(E2bPersistenceMode.NATIVE_SNAPSHOT);
            E2bSandboxClientOptions opt = new E2bSandboxClientOptions();
            opt.setApiKey("k");
            opt.setApiBaseUrl(server.url("/").toString());
            opt.setMaxRetries(1);
            E2bSandbox sandbox = new E2bSandbox(state, opt);
            java.lang.reflect.Method m = E2bSandbox.class.getDeclaredMethod("doPersistWorkspace");
            m.setAccessible(true);
            try {
                m.invoke(sandbox);
                assertTrue(false, "should throw");
            } catch (java.lang.reflect.InvocationTargetException e) {
                assertTrue(
                        e.getCause().getMessage().contains("missing snapshotID"),
                        e.getCause().getMessage());
            }
        } finally {
            server.shutdown();
        }
    }

    @Test
    void stopFailureRollsBackRecordAndKeepsReferencedSnapshot() throws Exception {
        okhttp3.mockwebserver.MockWebServer server = new okhttp3.mockwebserver.MockWebServer();
        server.start();
        try {
            server.enqueue(
                    new okhttp3.mockwebserver.MockResponse()
                            .setBody("{\"snapshotID\":\"team/new-snap:tag\"}"));
            server.enqueue(new okhttp3.mockwebserver.MockResponse().setResponseCode(200));

            E2bSandboxState state = new E2bSandboxState();
            state.setWorkspaceSpec(new WorkspaceSpec());
            state.setSandboxOwned(true);
            state.setSandboxId("sbx-1");
            state.setPersistenceMode(E2bPersistenceMode.NATIVE_SNAPSHOT);
            state.setSnapshotIds(new java.util.ArrayList<>(List.of("team/old-snap:tag")));
            state.setSnapshot(new FailingSnapshot());

            E2bSandboxClientOptions opt = new E2bSandboxClientOptions();
            opt.setApiKey("k");
            opt.setApiBaseUrl(server.url("/").toString());
            opt.setMaxRetries(1);
            opt.setSnapshotRetention(1);
            E2bSandbox sandbox = new E2bSandbox(state, opt);

            try {
                sandbox.stop();
                assertTrue(false, "stop should propagate the archive persist failure");
            } catch (IOException expected) {
            }
            sandbox.shutdown();

            // snapshot create + kill only: the failed stop rolls its record back, so the list
            // never exceeds retention and no template is deleted; the still-referenced old
            // snapshot is kept.
            assertEquals(2, server.getRequestCount());
            assertEquals("/sandboxes/sbx-1/snapshots", server.takeRequest().getPath());
            assertEquals("/sandboxes/sbx-1", server.takeRequest().getPath());
            assertEquals(List.of("team/old-snap:tag"), state.getSnapshotIds());
        } finally {
            server.shutdown();
        }
    }

    @Test
    void stopThenShutdownCleansUpToRetention() throws Exception {
        okhttp3.mockwebserver.MockWebServer server = new okhttp3.mockwebserver.MockWebServer();
        server.start();
        try {
            server.enqueue(
                    new okhttp3.mockwebserver.MockResponse()
                            .setBody("{\"snapshotID\":\"team/new-snap:tag\"}"));
            server.enqueue(new okhttp3.mockwebserver.MockResponse().setResponseCode(200));
            server.enqueue(new okhttp3.mockwebserver.MockResponse().setResponseCode(200));

            E2bSandboxState state = new E2bSandboxState();
            state.setWorkspaceSpec(new WorkspaceSpec());
            state.setSandboxOwned(true);
            state.setSandboxId("sbx-1");
            state.setPersistenceMode(E2bPersistenceMode.NATIVE_SNAPSHOT);
            state.setSnapshotIds(new java.util.ArrayList<>(List.of("team/old-snap:tag")));
            state.setSnapshot(new CapturingSnapshot());

            E2bSandboxClientOptions opt = new E2bSandboxClientOptions();
            opt.setApiKey("k");
            opt.setApiBaseUrl(server.url("/").toString());
            opt.setMaxRetries(1);
            opt.setSnapshotRetention(1);
            E2bSandbox sandbox = new E2bSandbox(state, opt);

            sandbox.stop();
            sandbox.shutdown();

            // snapshot create + kill + one template delete; only the newest id is kept.
            assertEquals(3, server.getRequestCount());
            assertEquals("/sandboxes/sbx-1/snapshots", server.takeRequest().getPath());
            assertEquals("/sandboxes/sbx-1", server.takeRequest().getPath());
            assertEquals("/templates/team%2Fold-snap:tag", server.takeRequest().getPath());
            assertEquals(List.of("team/new-snap:tag"), state.getSnapshotIds());
        } finally {
            server.shutdown();
        }
    }

    @Test
    void stopFailureDropsOnlyTheIdItsOwnPersistRecorded() throws Exception {
        okhttp3.mockwebserver.MockWebServer server = new okhttp3.mockwebserver.MockWebServer();
        server.start();
        try {
            server.enqueue(
                    new okhttp3.mockwebserver.MockResponse()
                            .setBody("{\"snapshotID\":\"team/new-snap:tag\"}"));

            E2bSandboxState state = new E2bSandboxState();
            state.setWorkspaceSpec(new WorkspaceSpec());
            state.setSandboxId("sbx-1");
            state.setPersistenceMode(E2bPersistenceMode.NATIVE_SNAPSHOT);
            state.setSnapshotIds(new java.util.ArrayList<>(List.of("team/old-snap:tag")));
            // Another session over the same state object records its snapshot while this
            // instance's archive persist is in flight.
            state.setSnapshot(new FailingSnapshot("team/other-snap:tag", state));

            E2bSandboxClientOptions opt = new E2bSandboxClientOptions();
            opt.setApiKey("k");
            opt.setApiBaseUrl(server.url("/").toString());
            opt.setMaxRetries(1);
            E2bSandbox sandbox = new E2bSandbox(state, opt);

            try {
                sandbox.stop();
                assertTrue(false, "stop should propagate the archive persist failure");
            } catch (IOException expected) {
            }

            assertEquals(
                    List.of("team/old-snap:tag", "team/other-snap:tag"),
                    state.getSnapshotIds(),
                    "the failed persist drops its own id only, not the one another writer"
                            + " appended");
        } finally {
            server.shutdown();
        }
    }

    @Test
    void failedStopPersistsRolledBackRecordThroughSandboxManager() throws Exception {
        okhttp3.mockwebserver.MockWebServer server = new okhttp3.mockwebserver.MockWebServer();
        server.start();
        try {
            server.enqueue(
                    new okhttp3.mockwebserver.MockResponse()
                            .setBody("{\"snapshotID\":\"team/new-snap:tag\"}"));
            server.enqueue(new okhttp3.mockwebserver.MockResponse().setResponseCode(200));

            E2bSandboxClientOptions opt = new E2bSandboxClientOptions();
            opt.setApiKey("k");
            opt.setApiBaseUrl(server.url("/").toString());
            opt.setMaxRetries(1);
            E2bSandboxClient client = new E2bSandboxClient(opt, null);

            E2bSandboxState state = new E2bSandboxState();
            state.setWorkspaceSpec(new WorkspaceSpec());
            state.setSandboxOwned(true);
            state.setSandboxId("sbx-1");
            state.setPersistenceMode(E2bPersistenceMode.NATIVE_SNAPSHOT);
            state.setSnapshotIds(new java.util.ArrayList<>(List.of("team/old-snap:tag")));
            state.setSnapshot(new FailingSnapshot());
            E2bSandbox sandbox = new E2bSandbox(state, opt);

            SessionSandboxStateStore store = mock(SessionSandboxStateStore.class);
            when(store.getAgentId()).thenReturn("e2b-agent");
            SandboxManager manager = new SandboxManager(client, store, "e2b-agent");
            SandboxAcquireResult acquired = SandboxAcquireResult.selfManaged(sandbox);

            // release swallows the stop failure (logging it) and still shuts down; the middleware
            // persists the state after release, so the rollback must be visible to the store.
            manager.release(acquired);
            manager.persistState(acquired, null, RuntimeContext.builder().sessionId("s1").build());

            ArgumentCaptor<String> persisted = ArgumentCaptor.forClass(String.class);
            verify(store).save(any(), persisted.capture());
            assertTrue(persisted.getValue().contains("team/old-snap:tag"), persisted.getValue());
            assertFalse(
                    persisted.getValue().contains("team/new-snap:tag"),
                    "the persisted record must not reference the never-persisted snapshot: "
                            + persisted.getValue());
        } finally {
            server.shutdown();
        }
    }

    /**
     * {@link SandboxSnapshot} whose archive persist always fails; optionally emulating a second
     * writer recording its own snapshot id in the shared state while the persist is in flight.
     */
    private static final class FailingSnapshot implements SandboxSnapshot {

        private final String concurrentlyRecordedId;
        private final E2bSandboxState sharedState;

        FailingSnapshot() {
            this(null, null);
        }

        FailingSnapshot(String concurrentlyRecordedId, E2bSandboxState sharedState) {
            this.concurrentlyRecordedId = concurrentlyRecordedId;
            this.sharedState = sharedState;
        }

        @Override
        public void persist(InputStream workspaceArchive) throws Exception {
            if (concurrentlyRecordedId != null) {
                sharedState.getSnapshotIds().add(concurrentlyRecordedId);
            }
            throw new IOException("disk full");
        }

        @Override
        public InputStream restore() {
            return InputStream.nullInputStream();
        }

        @Override
        public boolean isRestorable() {
            return false;
        }

        @Override
        public String getId() {
            return "failing";
        }

        @Override
        public String getType() {
            return "failing";
        }
    }

    /** {@link SandboxSnapshot} that accepts the archive. */
    private static final class CapturingSnapshot implements SandboxSnapshot {

        @Override
        public void persist(InputStream workspaceArchive) throws Exception {
            workspaceArchive.readAllBytes();
        }

        @Override
        public InputStream restore() {
            return InputStream.nullInputStream();
        }

        @Override
        public boolean isRestorable() {
            return true;
        }

        @Override
        public String getId() {
            return "capturing";
        }

        @Override
        public String getType() {
            return "capturing";
        }
    }
}
