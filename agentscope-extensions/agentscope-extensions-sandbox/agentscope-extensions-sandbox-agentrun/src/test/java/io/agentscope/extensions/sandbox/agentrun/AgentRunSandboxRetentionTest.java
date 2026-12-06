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
package io.agentscope.extensions.sandbox.agentrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.middleware.SandboxLifecycleMiddleware;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxAcquireResult;
import io.agentscope.harness.agent.sandbox.SandboxContext;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxManager;
import io.agentscope.harness.agent.sandbox.SandboxReleasePolicy;
import io.agentscope.harness.agent.sandbox.SandboxState;
import io.agentscope.harness.agent.sandbox.SessionSandboxStateStore;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.layout.FileEntry;
import io.agentscope.harness.agent.sandbox.layout.WorkspaceProjectionEntry;
import io.agentscope.harness.agent.sandbox.snapshot.LocalSnapshotSpec;
import io.agentscope.harness.agent.sandbox.snapshot.NoopSnapshotSpec;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotClient;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotSpec;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshot;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AgentRunSandboxRetentionTest {

    @TempDir Path temp;
    private MockWebServer server;
    private AgentRunSandboxClientOptions options;
    private AgentRunSandboxClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        options = newOptions();
        client = new AgentRunSandboxClient(options, null);
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    private AgentRunSandboxClientOptions newOptions() {
        return new AgentRunSandboxClientOptions()
                .setApiKey("test-key")
                .setAccountId("123456789012")
                .setRegion("cn-hangzhou")
                .setTemplateName("agentscope-default")
                .setMcpServerUrl("https://example.com/mcp")
                .setDataPlaneBaseUrl(baseUrl())
                .setHttpClient(new OkHttpClient())
                .setMaxRetries(1);
    }

    private String baseUrl() {
        String url = server.url("/").toString();
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private AgentRunSandboxState ownedState(String id) {
        AgentRunSandboxState state =
                (AgentRunSandboxState) client.create(new WorkspaceSpec(), null, null).getState();
        state.setSandboxId(id);
        state.setWorkspaceRootReady(true);
        state.setWorkspaceProjectionHash("projection");
        return state;
    }

    private SessionSandboxStateStore mockStore() {
        SessionSandboxStateStore store = mock(SessionSandboxStateStore.class);
        when(store.getAgentId()).thenReturn("agent");
        return store;
    }

    private void respond(int status) {
        server.enqueue(new MockResponse().setResponseCode(status));
    }

    private void respondJson(int status, String json) {
        server.enqueue(
                new MockResponse()
                        .setResponseCode(status)
                        .setHeader("Content-Type", "application/json")
                        .setBody(json));
    }

    private RecordedRequest request(String method, String path) throws Exception {
        RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals(method, request.getMethod());
        assertEquals(path, request.getPath());
        return request;
    }

    @Test
    void specDefaultsToDeleteAndPassesRetainThroughToContext() {
        AgentRunFilesystemSpec spec =
                new AgentRunFilesystemSpec()
                        .apiKey("test-key")
                        .templateName("agentscope-default")
                        .mcpServerUrl("https://example.com/mcp");
        assertEquals(SandboxReleasePolicy.DELETE, spec.toSandboxContext().getReleasePolicy());
        assertSame(spec, spec.releasePolicy(SandboxReleasePolicy.RETAIN));
        assertEquals(SandboxReleasePolicy.RETAIN, spec.toSandboxContext().getReleasePolicy());
        assertTrue(spec.toSandboxContext().getClient().supportsRetention());
        assertTrue(client.supportsRetention());
        assertThrows(NullPointerException.class, () -> spec.releasePolicy(null));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void twoCallsReuseSameRemoteSandboxThenExpiryRecreatesDeterministicIdAndRestoresSnapshot(
            boolean remote) throws Exception {
        Map<String, byte[]> archives = new HashMap<>();
        RemoteSnapshotClient storage =
                new RemoteSnapshotClient() {
                    @Override
                    public void upload(String id, InputStream data) throws Exception {
                        archives.put(id, data.readAllBytes());
                    }

                    @Override
                    public InputStream download(String id) {
                        return new ByteArrayInputStream(archives.get(id));
                    }

                    @Override
                    public boolean exists(String id) {
                        return archives.containsKey(id);
                    }
                };
        SandboxSnapshotSpec snapshots =
                remote ? new RemoteSnapshotSpec(storage) : new LocalSnapshotSpec(temp);
        WorkspaceClient localClient = new WorkspaceClient(options);
        SandboxManager manager =
                new SandboxManager(
                        localClient,
                        new SessionSandboxStateStore(new InMemoryAgentStateStore(), "agent"),
                        "agent");
        SandboxContext context =
                SandboxContext.builder()
                        .isolationScope(IsolationScope.SESSION)
                        .snapshotSpec(snapshots)
                        .releasePolicy(SandboxReleasePolicy.RETAIN)
                        .build();
        RuntimeContext runtime = RuntimeContext.builder().sessionId("same-session").build();

        // Call 1: fresh create -> start -> release(RETAIN) closes local MCP, preserves remote
        respond(404);
        respondJson(200, "{\"status\":\"CREATING\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        SandboxAcquireResult first = manager.acquire(context, runtime);
        String expectedId = ((AgentRunSandboxState) first.getSandbox().getState()).getSandboxId();
        assertNotNull(expectedId);
        first.getSandbox().start();
        localClient.workspace = "first-call-file";
        manager.release(first);
        manager.persistState(first, context, runtime);
        assertFalse(first.getSandbox().isRunning());
        assertEquals(1, localClient.mcpConnections);
        assertEquals(1, localClient.mcpCloses);
        assertEquals(
                expectedId, ((AgentRunSandboxState) first.getSandbox().getState()).getSandboxId());
        request("GET", "/sandboxes/" + expectedId);
        RecordedRequest firstCreate = request("POST", "/sandboxes");
        assertTrue(
                firstCreate.getBody().readUtf8().contains("\"sandboxId\":\"" + expectedId + "\""));
        request("GET", "/sandboxes/" + expectedId);
        assertEquals(3, server.getRequestCount());

        // Call 2: resume reuses the live sandbox without restoring snapshot, then closes local MCP
        respondJson(200, "{\"status\":\"READY\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        SandboxAcquireResult second = manager.acquire(context, runtime);
        assertNotSame(first.getSandbox(), second.getSandbox());
        assertEquals(
                expectedId, ((AgentRunSandboxState) second.getSandbox().getState()).getSandboxId());
        second.getSandbox().start();
        assertEquals("first-call-file", localClient.workspace);
        assertEquals(0, localClient.restores);
        localClient.workspace = "second-call-file";
        manager.release(second);
        manager.persistState(second, context, runtime);
        assertEquals(2, localClient.mcpConnections);
        assertEquals(2, localClient.mcpCloses);
        request("GET", "/sandboxes/" + expectedId);
        request("GET", "/sandboxes/" + expectedId);
        assertEquals(5, server.getRequestCount());

        assertEquals(
                first.getSandbox().getState().getSnapshot().getId(),
                second.getSandbox().getState().getSnapshot().getId());
        if (remote) {
            assertEquals(1, archives.size());
            assertEquals(
                    "second-call-file",
                    new String(archives.values().iterator().next(), StandardCharsets.UTF_8));
        }

        // Call 3: provider idle expiry (404) recreates with the same deterministic ID + snapshot
        localClient.workspace = null;
        respond(404);
        respondJson(200, "{\"status\":\"CREATING\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        SandboxAcquireResult third = manager.acquire(context, runtime);
        third.getSandbox().start();
        assertEquals("second-call-file", localClient.workspace);
        assertEquals(1, localClient.restores);
        assertEquals(
                expectedId, ((AgentRunSandboxState) third.getSandbox().getState()).getSandboxId());
        assertTrue(third.getSandbox().isRunning());
        request("GET", "/sandboxes/" + expectedId);
        RecordedRequest recreate = request("POST", "/sandboxes");
        assertTrue(recreate.getBody().readUtf8().contains("\"sandboxId\":\"" + expectedId + "\""));
        request("GET", "/sandboxes/" + expectedId);

        // Explicit delete destroys the remote sandbox, closes local MCP, and clears sandboxId
        respond(204);
        localClient.delete(third.getSandbox());
        assertFalse(third.getSandbox().isRunning());
        assertEquals(3, localClient.mcpCloses);
        assertNull(((AgentRunSandboxState) third.getSandbox().getState()).getSandboxId());
        assertFalse(third.getSandbox().getState().isWorkspaceRootReady());
        request("DELETE", "/sandboxes/" + expectedId);
    }

    @Test
    void callerCanPersistExplicitStateResumeAndDeleteWithoutIsolationKey() throws Exception {
        WorkspaceClient localClient = new WorkspaceClient(options);
        SandboxSnapshotSpec snapshots = new LocalSnapshotSpec(temp);
        SandboxState initial = localClient.create(new WorkspaceSpec(), snapshots, null).getState();
        String expectedId = ((AgentRunSandboxState) initial).getSandboxId();
        SessionSandboxStateStore store = mockStore();
        SandboxLifecycleMiddleware lifecycle =
                new SandboxLifecycleMiddleware(
                        new SandboxManager(localClient, store, "agent"),
                        new SandboxBackedFilesystem());

        RuntimeContext firstCall = RuntimeContext.empty();
        firstCall.put(
                SandboxContext.class,
                SandboxContext.builder()
                        .externalSandboxState(initial)
                        .releasePolicy(SandboxReleasePolicy.RETAIN)
                        .build());
        respond(404);
        respondJson(200, "{\"status\":\"READY\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        lifecycle.acquireForCall(firstCall);
        Sandbox first = firstCall.get(SandboxAcquireResult.class).getSandbox();
        localClient.workspace = "retained files";
        lifecycle.releaseForCall(firstCall);
        assertFalse(first.isRunning());
        assertEquals(1, localClient.mcpCloses);

        Path record = temp.resolve("agentrun-state.json");
        Files.writeString(record, localClient.serializeState(first.getState()));

        SandboxState saved = localClient.deserializeState(Files.readString(record), snapshots);
        assertNotSame(initial, saved);
        RuntimeContext secondCall = RuntimeContext.empty();
        secondCall.put(
                SandboxContext.class,
                SandboxContext.builder()
                        .externalSandboxState(saved)
                        .releasePolicy(SandboxReleasePolicy.RETAIN)
                        .build());
        respondJson(200, "{\"status\":\"READY\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        lifecycle.acquireForCall(secondCall);
        assertEquals("retained files", localClient.workspace);
        assertEquals(0, localClient.restores);
        lifecycle.releaseForCall(secondCall);
        assertEquals(2, localClient.mcpCloses);
        Files.writeString(record, localClient.serializeState(saved));

        Sandbox cleanup =
                localClient.resume(
                        localClient.deserializeState(Files.readString(record), snapshots));
        respond(204);
        localClient.delete(cleanup);
        Files.delete(record);
        assertNull(((AgentRunSandboxState) cleanup.getState()).getSandboxId());
        assertFalse(Files.exists(record));

        request("GET", "/sandboxes/" + expectedId);
        request("POST", "/sandboxes");
        request("GET", "/sandboxes/" + expectedId);
        request("GET", "/sandboxes/" + expectedId);
        request("GET", "/sandboxes/" + expectedId);
        request("DELETE", "/sandboxes/" + expectedId);
        assertEquals(6, server.getRequestCount());
        verify(store, never()).load(any());
        verify(store, never()).save(any(), any());
    }

    @Test
    void deletePolicyShutdownClearsIdAndNextResumeRederivesSameDeterministicId() throws Exception {
        WorkspaceClient localClient = new WorkspaceClient(options);
        SandboxSnapshotSpec snapshots = new LocalSnapshotSpec(temp);
        SandboxManager manager =
                new SandboxManager(
                        localClient,
                        new SessionSandboxStateStore(new InMemoryAgentStateStore(), "agent"),
                        "agent");
        SandboxContext context =
                SandboxContext.builder()
                        .isolationScope(IsolationScope.SESSION)
                        .snapshotSpec(snapshots)
                        .releasePolicy(SandboxReleasePolicy.DELETE)
                        .build();
        RuntimeContext runtime = RuntimeContext.builder().sessionId("delete-session").build();

        respond(404);
        respondJson(200, "{\"status\":\"READY\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        respond(204);
        SandboxAcquireResult first = manager.acquire(context, runtime);
        String expectedId = ((AgentRunSandboxState) first.getSandbox().getState()).getSandboxId();
        first.getSandbox().start();
        localClient.workspace = "from-first-delete-call";
        manager.release(first);
        manager.persistState(first, context, runtime);
        assertNull(((AgentRunSandboxState) first.getSandbox().getState()).getSandboxId());
        request("GET", "/sandboxes/" + expectedId);
        request("POST", "/sandboxes");
        request("GET", "/sandboxes/" + expectedId);
        request("DELETE", "/sandboxes/" + expectedId);

        // Next call after DELETE resume derives the same deterministic ID and restores snapshot
        localClient.workspace = null;
        respond(404);
        respondJson(200, "{\"status\":\"READY\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        SandboxAcquireResult second = manager.acquire(context, runtime);
        second.getSandbox().start();
        assertEquals(
                expectedId, ((AgentRunSandboxState) second.getSandbox().getState()).getSandboxId());
        assertEquals("from-first-delete-call", localClient.workspace);
        assertEquals(1, localClient.restores);
        request("GET", "/sandboxes/" + expectedId);
        RecordedRequest recreate = request("POST", "/sandboxes");
        assertTrue(recreate.getBody().readUtf8().contains("\"sandboxId\":\"" + expectedId + "\""));
        request("GET", "/sandboxes/" + expectedId);
    }

    @Test
    void explicitDeleteSkipsStopSyncAndSnapshotAndIsIdempotentIncluding404() throws Exception {
        AgentRunMcpChannel mcp = mock(AgentRunMcpChannel.class);
        AgentRunDataPlaneHttp http = new AgentRunDataPlaneHttp(options);
        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);
        when(snapshot.isPersistenceEnabled()).thenReturn(true);

        AgentRunSandboxState state = ownedState("sbx-expired");
        state.setWorkspaceOnNas(true);
        state.setSnapshot(snapshot);
        AgentRunSandbox sandbox = new AgentRunSandbox(state, options, http, mcp);

        respond(404);
        client.delete(sandbox);
        client.delete(sandbox);

        request("DELETE", "/sandboxes/sbx-expired");
        assertEquals(1, server.getRequestCount());
        assertNull(state.getSandboxId());
        assertFalse(state.isWorkspaceRootReady());
        assertNull(state.getWorkspaceProjectionHash());
        verify(mcp, times(2)).close();
        verify(mcp, never()).exec(any(), any(), anyInt());
        verify(snapshot, never()).persist(any());
    }

    @Test
    void failedDeleteKeepsSandboxIdForRetry() throws Exception {
        AgentRunMcpChannel mcp = mock(AgentRunMcpChannel.class);
        AgentRunDataPlaneHttp http = new AgentRunDataPlaneHttp(options);
        AgentRunSandboxState state = ownedState("sbx-live");
        AgentRunSandbox sandbox = new AgentRunSandbox(state, options, http, mcp);

        respond(500);
        assertThrows(SandboxException.class, () -> client.delete(sandbox));
        assertEquals("sbx-live", state.getSandboxId());
        assertEquals(1, server.getRequestCount());

        respond(204);
        client.delete(sandbox);
        assertNull(state.getSandboxId());
        assertFalse(state.isWorkspaceRootReady());
        assertNull(state.getWorkspaceProjectionHash());
        request("DELETE", "/sandboxes/sbx-live");
        request("DELETE", "/sandboxes/sbx-live");
    }

    @Test
    void unownedSandboxPreservesRemoteInstanceAndExternalMcpWhileClientOwnedMcpStillCloses()
            throws Exception {
        AgentRunMcpChannel externalMcp = mock(AgentRunMcpChannel.class);
        AgentRunSandboxState unowned = ownedState("sbx-external");
        unowned.setSandboxOwned(false);
        AgentRunSandbox direct =
                new AgentRunSandbox(
                        unowned, options, new AgentRunDataPlaneHttp(options), externalMcp);
        direct.onRetained();
        client.delete(direct);
        verify(externalMcp, never()).close();
        assertEquals(0, server.getRequestCount());
        assertEquals("sbx-external", unowned.getSandboxId());

        // Resumed via client: AgentRunSandboxClient owns the per-handle AgentRunMcpChannel it
        // allocated, so onRetained() still closes the local channel while leaving the remote
        // sandbox untouched.
        WorkspaceClient trackedClient = new WorkspaceClient(options);
        AgentRunSandbox resumed = (AgentRunSandbox) trackedClient.resume(unowned);
        resumed.onRetained();
        assertEquals(1, trackedClient.mcpCloses);
        trackedClient.delete(resumed);
        assertEquals(2, trackedClient.mcpCloses);
        assertEquals(0, server.getRequestCount());
        assertEquals("sbx-external", unowned.getSandboxId());
    }

    @Test
    void failedStopUnderRetainStillClosesLocalMcpWithoutDeletingRemoteSandbox() throws Exception {
        AgentRunMcpChannel mcp = mock(AgentRunMcpChannel.class);
        AgentRunDataPlaneHttp http = new AgentRunDataPlaneHttp(options);
        SandboxSnapshot snapshot = mock(SandboxSnapshot.class);
        when(snapshot.isPersistenceEnabled()).thenReturn(true);
        doThrow(new java.io.IOException("snapshot store unavailable"))
                .when(snapshot)
                .persist(any());

        AgentRunSandboxState state = ownedState("sbx-live");
        state.setWorkspaceOnNas(true);
        state.setSnapshot(snapshot);
        AgentRunSandbox sandbox = new AgentRunSandbox(state, options, http, mcp, true);

        SandboxManager manager = new SandboxManager(client, mockStore(), "agent");
        manager.release(
                SandboxAcquireResult.selfManaged(sandbox, null, SandboxReleasePolicy.RETAIN));

        verify(mcp, times(1)).close();
        assertEquals("sbx-live", state.getSandboxId());
        assertEquals(0, server.getRequestCount());
    }

    @Test
    void deleteAcceptsNullAndRejectsOtherBackend() {
        client.delete(null);
        assertThrows(IllegalArgumentException.class, () -> client.delete(mock(Sandbox.class)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void persistentMountWorkspaceReusesRetainedSandboxAndRecreatesWithSameIdAndMountsOnExpiry(
            boolean useOssMount) throws Exception {
        String mountDir = useOssMount ? "/mnt/oss" : "/mnt/nas";
        String workspaceRoot = mountDir + "/project";
        AgentRunSandboxClientOptions mountOptions = newOptions().setWorkspaceRoot(workspaceRoot);
        if (useOssMount) {
            mountOptions.addOssMount(
                    new AgentRunOssMountConfig()
                            .setBucketName("bucket-a")
                            .setBucketPath("/prefix")
                            .setEndpoint("oss-cn-hangzhou-internal.aliyuncs.com")
                            .setMountDir(mountDir)
                            .setReadOnly(false));
        } else {
            mountOptions.setNasConfig(
                    new AgentRunNasMountConfig()
                            .setServerAddr("1234-abcd.cn-hangzhou.nas.aliyuncs.com")
                            .setMountDir(mountDir)
                            .setRemotePath("/agentscope")
                            .setEnableTLS(true));
        }

        List<String> mcpCommands = new ArrayList<>();
        WorkspaceClient mountClient =
                new WorkspaceClient(mountOptions) {
                    @Override
                    protected void onExec(String command) {
                        mcpCommands.add(command);
                    }
                };
        SandboxManager manager =
                new SandboxManager(
                        mountClient,
                        new SessionSandboxStateStore(new InMemoryAgentStateStore(), "agent"),
                        "agent");
        SandboxContext context =
                SandboxContext.builder()
                        .isolationScope(IsolationScope.SESSION)
                        .workspaceSpec(workspaceSpec(workspaceRoot))
                        .snapshotSpec(new LocalSnapshotSpec(temp))
                        .releasePolicy(SandboxReleasePolicy.RETAIN)
                        .build();
        RuntimeContext runtime = RuntimeContext.builder().sessionId("mount-session").build();

        // Call 1: creates sandbox with NAS/OSS mount and workspaceOnNas=true
        respond(404);
        respondJson(200, "{\"status\":\"READY\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        SandboxAcquireResult first = manager.acquire(context, runtime);
        AgentRunSandboxState firstState = (AgentRunSandboxState) first.getSandbox().getState();
        assertTrue(firstState.isWorkspaceOnNas());
        String expectedId = firstState.getSandboxId();
        first.getSandbox().start();
        mountClient.workspace = "durable-mount-data";
        manager.release(first);
        manager.persistState(first, context, runtime);
        assertTrue(mcpCommands.contains("sync"));
        assertEquals(1, mountClient.mcpCloses);
        request("GET", "/sandboxes/" + expectedId);
        String createBody = request("POST", "/sandboxes").getBody().readUtf8();
        assertTrue(
                createBody.contains(useOssMount ? "ossMountConfig" : "nasMountConfig"),
                "create payload must carry mount config: " + createBody);
        request("GET", "/sandboxes/" + expectedId);

        // Call 2: retained sandbox still alive -> reuses sandbox without probing or tar restore
        respondJson(200, "{\"status\":\"READY\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        SandboxAcquireResult second = manager.acquire(context, runtime);
        second.getSandbox().start();
        assertEquals("durable-mount-data", mountClient.workspace);
        assertEquals(0, mountClient.restores);
        assertEquals(0, mountClient.probes);
        manager.release(second);
        manager.persistState(second, context, runtime);
        assertEquals(2, mountClient.mcpCloses);
        request("GET", "/sandboxes/" + expectedId);
        request("GET", "/sandboxes/" + expectedId);

        // Call 3: sandbox expired (404) -> recreates same deterministic id + mount, preserves mount
        // contents because doSetupWorkspace mkdir -p keeps existing data and empty archive is no-op
        respond(404);
        respondJson(200, "{\"status\":\"READY\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        SandboxAcquireResult third = manager.acquire(context, runtime);
        third.getSandbox().start();
        assertEquals(
                expectedId, ((AgentRunSandboxState) third.getSandbox().getState()).getSandboxId());
        assertEquals("durable-mount-data", mountClient.workspace);
        assertEquals(2, mountClient.setups);
        request("GET", "/sandboxes/" + expectedId);
        String recreateBody = request("POST", "/sandboxes").getBody().readUtf8();
        assertTrue(recreateBody.contains("\"sandboxId\":\"" + expectedId + "\""));
        assertTrue(recreateBody.contains(useOssMount ? "ossMountConfig" : "nasMountConfig"));
        request("GET", "/sandboxes/" + expectedId);
    }

    @Test
    void mountDetectionEnforcesPathBoundariesAndSkipsReadOnlyOssMounts() {
        AgentRunSandboxClientOptions opts =
                newOptions()
                        .setNasConfig(new AgentRunNasMountConfig().setMountDir("/mnt/data"))
                        .addOssMount(
                                new AgentRunOssMountConfig()
                                        .setMountDir("/mnt/oss-ro")
                                        .setReadOnly(true));
        AgentRunSandboxClient localClient = new AgentRunSandboxClient(opts, null);

        AgentRunSandboxState sibling =
                (AgentRunSandboxState)
                        localClient.create(workspaceSpec("/mnt/data2/ws"), null, null).getState();
        assertFalse(sibling.isWorkspaceOnNas());

        AgentRunSandboxState readOnlyOss =
                (AgentRunSandboxState)
                        localClient.create(workspaceSpec("/mnt/oss-ro/ws"), null, null).getState();
        assertFalse(readOnlyOss.isWorkspaceOnNas());

        AgentRunSandboxState exactNas =
                (AgentRunSandboxState)
                        localClient.create(workspaceSpec("/mnt/data"), null, null).getState();
        assertTrue(exactNas.isWorkspaceOnNas());

        AgentRunSandboxState repeatedSlashes =
                (AgentRunSandboxState)
                        localClient
                                .create(workspaceSpec("/mnt//data///sub/"), null, null)
                                .getState();
        assertTrue(repeatedSlashes.isWorkspaceOnNas());

        AgentRunSandboxState traversal =
                (AgentRunSandboxState)
                        localClient
                                .create(workspaceSpec("/mnt/data/../other/ws"), null, null)
                                .getState();
        assertFalse(traversal.isWorkspaceOnNas());

        AgentRunSandboxClient trailingSlashMountClient =
                new AgentRunSandboxClient(
                        newOptions()
                                .setNasConfig(new AgentRunNasMountConfig().setMountDir("/mnt/a/")),
                        null);
        AgentRunSandboxState trailingSlashMounted =
                (AgentRunSandboxState)
                        trailingSlashMountClient
                                .create(workspaceSpec("/mnt/a"), null, null)
                                .getState();
        assertTrue(trailingSlashMounted.isWorkspaceOnNas());
    }

    @Test
    void resumePrefersPersistedSandboxCoordinatesOverClientDefaults() throws Exception {
        AgentRunSandboxClientOptions defaults =
                newOptions()
                        .setTemplateName("default-tpl")
                        .setAccountId("111111")
                        .setRegion("cn-hangzhou")
                        .setMcpServerUrl(baseUrl() + "/default-mcp")
                        .setReadTimeoutSeconds(2);
        AgentRunSandboxClient clientWithDefaults = new AgentRunSandboxClient(defaults, null);

        AgentRunSandboxClientOptions perCall =
                newOptions()
                        .setTemplateName("gpu-tpl")
                        .setAccountId("999888777")
                        .setRegion("cn-beijing")
                        .setMcpServerUrl(baseUrl() + "/beijing-mcp")
                        .setReadTimeoutSeconds(2);
        Sandbox created = clientWithDefaults.create(workspaceSpec("/mnt/nas/ws"), null, perCall);
        String expectedId = ((AgentRunSandboxState) created.getState()).getSandboxId();

        String json = clientWithDefaults.serializeState(created.getState());
        Sandbox resumed = clientWithDefaults.resume(clientWithDefaults.deserializeState(json));

        respond(404);
        respondJson(200, "{\"status\":\"READY\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        respond(500);
        // Verify both data-plane HTTP and MCP connect use persisted coordinates over defaults
        assertThrows(RuntimeException.class, resumed::start);
        RecordedRequest getReq = request("GET", "/sandboxes/" + expectedId);
        assertEquals("999888777", getReq.getHeader("X-Acs-Parent-Id"));
        RecordedRequest createReq = request("POST", "/sandboxes");
        assertEquals("999888777", createReq.getHeader("X-Acs-Parent-Id"));
        assertTrue(createReq.getBody().readUtf8().contains("\"templateName\":\"gpu-tpl\""));
        request("GET", "/sandboxes/" + expectedId);
        RecordedRequest mcpReq = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(mcpReq);
        assertEquals("/beijing-mcp/mcp", mcpReq.getPath());
        assertEquals("999888777", mcpReq.getHeader("X-Acs-Parent-Id"));
    }

    @Test
    void untouchedDefaultWorkspaceSpecPreservesConfiguredNasRootAcrossCreateSpecAndResume()
            throws Exception {
        AgentRunSandboxClientOptions nasOpts =
                newOptions()
                        .setNasConfig(new AgentRunNasMountConfig().setMountDir("/mnt/nas"))
                        .setWorkspaceRoot("/mnt/nas/ws");
        WorkspaceClient nasClient = new WorkspaceClient(nasOpts);
        SandboxManager manager =
                new SandboxManager(
                        nasClient,
                        new SessionSandboxStateStore(new InMemoryAgentStateStore(), "agent"),
                        "agent");

        // Context without explicit workspaceSpec -> SandboxManager passes untouched new
        // WorkspaceSpec()
        SandboxContext firstCtx =
                SandboxContext.builder()
                        .isolationScope(IsolationScope.SESSION)
                        .releasePolicy(SandboxReleasePolicy.RETAIN)
                        .build();
        RuntimeContext runtime = RuntimeContext.builder().sessionId("nas-default-spec").build();

        respond(404);
        respondJson(200, "{\"status\":\"READY\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        SandboxAcquireResult first = manager.acquire(firstCtx, runtime);
        AgentRunSandboxState firstState = (AgentRunSandboxState) first.getSandbox().getState();
        assertEquals("/mnt/nas/ws", firstState.getWorkspaceRoot());
        assertEquals("/mnt/nas/ws", firstState.getWorkspaceSpec().getRoot());
        assertTrue(firstState.isWorkspaceOnNas());
        first.getSandbox().start();
        manager.release(first);
        manager.persistState(first, firstCtx, runtime);

        // Next call supplies an entries-only WorkspaceSpec (root untouched) -> must NOT clobber NAS
        // root
        WorkspaceSpec entriesOnly = new WorkspaceSpec();
        FileEntry hint = new FileEntry("ephemeral");
        hint.setEphemeral(true);
        entriesOnly.getEntries().put("hint.txt", hint);
        SandboxContext secondCtx =
                SandboxContext.builder()
                        .isolationScope(IsolationScope.SESSION)
                        .workspaceSpec(entriesOnly)
                        .releasePolicy(SandboxReleasePolicy.RETAIN)
                        .build();
        respondJson(200, "{\"status\":\"READY\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        SandboxAcquireResult second = manager.acquire(secondCtx, runtime);
        AgentRunSandboxState secondState = (AgentRunSandboxState) second.getSandbox().getState();
        assertEquals("/mnt/nas/ws", secondState.getWorkspaceRoot());
        assertEquals("/mnt/nas/ws", secondState.getWorkspaceSpec().getRoot());
        assertTrue(secondState.isWorkspaceOnNas());
        assertTrue(secondState.isWorkspaceRootReady());

        // AgentRunFilesystemSpec with default root or entries-only workspaceSpec also preserves
        // root
        AgentRunFilesystemSpec fsSpec =
                new AgentRunFilesystemSpec()
                        .apiKey("test-key")
                        .templateName("agentscope-default")
                        .mcpServerUrl("https://example.com/mcp")
                        .nasConfig(new AgentRunNasMountConfig().setMountDir("/mnt/nas"))
                        .workspaceRoot("/mnt/nas/ws")
                        .workspaceSpec(entriesOnly);
        assertEquals("/mnt/nas/ws", fsSpec.toSandboxContext().getWorkspaceSpec().getRoot());
    }

    @Test
    void expiryWithNoopSnapshotClearsProjectionHashAndReappliesProjection() throws Exception {
        Path source = Files.createDirectory(temp.resolve("host-proj"));
        Files.writeString(source.resolve("AGENTS.md"), "rules");

        WorkspaceSpec spec = workspaceSpec("/home/agentscope/workspace");
        WorkspaceProjectionEntry projection = new WorkspaceProjectionEntry();
        projection.setSourceRoot(source.toString());
        projection.setIncludeRoots(List.of("AGENTS.md"));
        spec.getEntries().put("proj", projection);

        WorkspaceClient localClient = new WorkspaceClient(options);
        SandboxManager manager =
                new SandboxManager(
                        localClient,
                        new SessionSandboxStateStore(new InMemoryAgentStateStore(), "agent"),
                        "agent");
        SandboxContext ctx =
                SandboxContext.builder()
                        .isolationScope(IsolationScope.SESSION)
                        .workspaceSpec(spec)
                        .snapshotSpec(new NoopSnapshotSpec())
                        .releasePolicy(SandboxReleasePolicy.RETAIN)
                        .build();
        RuntimeContext runtime = RuntimeContext.builder().sessionId("proj-session").build();

        // Call 1 projects AGENTS.md via doHydrateWorkspace and records workspaceProjectionHash
        respond(404);
        respondJson(200, "{\"status\":\"READY\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        SandboxAcquireResult first = manager.acquire(ctx, runtime);
        first.getSandbox().start();
        assertEquals(1, localClient.restores);
        assertNotNull(first.getSandbox().getState().getWorkspaceProjectionHash());
        manager.release(first);
        manager.persistState(first, ctx, runtime);

        // Call 2 reuses live sandbox -> unchanged projection hash skips re-hydrating
        respondJson(200, "{\"status\":\"READY\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        SandboxAcquireResult second = manager.acquire(ctx, runtime);
        second.getSandbox().start();
        assertEquals(1, localClient.restores);
        manager.release(second);
        manager.persistState(second, ctx, runtime);

        // Call 3: remote container expired (404) with NoopSnapshotSpec -> markWorkspaceUnready()
        // clears workspaceProjectionHash so projection is hydrated into the fresh container
        localClient.workspace = null;
        respond(404);
        respondJson(200, "{\"status\":\"READY\"}");
        respondJson(200, "{\"status\":\"READY\"}");
        SandboxAcquireResult third = manager.acquire(ctx, runtime);
        third.getSandbox().start();
        assertEquals(
                2,
                localClient.restores,
                "404 recreation must clear workspaceProjectionHash so projection is re-applied");
    }

    @Test
    void createWithNullWorkspaceSpecAlignsSpecRootWithOptionsRoot() {
        AgentRunSandboxClientOptions opts = newOptions().setWorkspaceRoot("/mnt/nas/custom-root");
        AgentRunSandboxClient localClient = new AgentRunSandboxClient(opts, null);

        Sandbox sandbox = localClient.create(null, null, null);
        AgentRunSandboxState created = (AgentRunSandboxState) sandbox.getState();

        assertEquals("/mnt/nas/custom-root", created.getWorkspaceRoot());
        assertNotNull(created.getWorkspaceSpec());
        assertEquals("/mnt/nas/custom-root", created.getWorkspaceSpec().getRoot());
    }

    private static WorkspaceSpec workspaceSpec(String root) {
        WorkspaceSpec spec = new WorkspaceSpec();
        spec.setRoot(root);
        return spec;
    }

    private class WorkspaceClient extends AgentRunSandboxClient {
        private final AgentRunSandboxClientOptions opts;
        String workspace;
        int restores;
        int probes;
        int setups;
        int mcpConnections;
        int mcpCloses;

        WorkspaceClient(AgentRunSandboxClientOptions opts) {
            super(opts, null);
            this.opts = opts;
        }

        protected void onExec(String command) {}

        @Override
        public Sandbox create(
                WorkspaceSpec spec,
                SandboxSnapshotSpec snapshots,
                AgentRunSandboxClientOptions call) {
            return wrap((AgentRunSandboxState) super.create(spec, snapshots, call).getState());
        }

        @Override
        public Sandbox resume(SandboxState state) {
            return wrap((AgentRunSandboxState) super.resume(state).getState());
        }

        private Sandbox wrap(AgentRunSandboxState state) {
            AgentRunDataPlaneHttp http = new AgentRunDataPlaneHttp(opts);
            AgentRunMcpChannel fakeMcp = mock(AgentRunMcpChannel.class);
            doAnswer(
                            invocation -> {
                                mcpConnections++;
                                return null;
                            })
                    .when(fakeMcp)
                    .connect();
            when(fakeMcp.exec(anyString(), any(), anyInt()))
                    .thenAnswer(
                            invocation -> {
                                String command = invocation.getArgument(0);
                                onExec(command);
                                if (command != null && command.startsWith("test -d ")) {
                                    probes++;
                                    return new AgentRunMcpChannel.ExecResult(
                                            workspace != null ? 0 : 1, "", "");
                                }
                                return new AgentRunMcpChannel.ExecResult(0, "", "");
                            });
            doAnswer(
                            invocation -> {
                                mcpCloses++;
                                return null;
                            })
                    .when(fakeMcp)
                    .close();
            return new AgentRunSandbox(state, opts, http, fakeMcp, true) {
                @Override
                protected void doSetupWorkspace() {
                    setups++;
                    if (workspace == null) {
                        workspace = "";
                    }
                }

                @Override
                protected InputStream doPersistWorkspace() {
                    if (state.isWorkspaceOnNas()) {
                        return InputStream.nullInputStream();
                    }
                    return new ByteArrayInputStream(workspace.getBytes(StandardCharsets.UTF_8));
                }

                @Override
                protected void doHydrateWorkspace(InputStream archive) throws Exception {
                    byte[] bytes = archive.readAllBytes();
                    if (bytes.length == 0) {
                        return;
                    }
                    workspace = new String(bytes, StandardCharsets.UTF_8);
                    restores++;
                }
            };
        }
    }
}
