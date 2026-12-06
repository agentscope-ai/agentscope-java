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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.middleware.SandboxLifecycleMiddleware;
import io.agentscope.harness.agent.sandbox.ExecResult;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxAcquireResult;
import io.agentscope.harness.agent.sandbox.SandboxContext;
import io.agentscope.harness.agent.sandbox.SandboxLease;
import io.agentscope.harness.agent.sandbox.SandboxManager;
import io.agentscope.harness.agent.sandbox.SandboxReleasePolicy;
import io.agentscope.harness.agent.sandbox.SandboxState;
import io.agentscope.harness.agent.sandbox.SessionSandboxStateStore;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.layout.FileEntry;
import io.agentscope.harness.agent.sandbox.layout.LocalFileEntry;
import io.agentscope.harness.agent.sandbox.layout.WorkspaceProjectionEntry;
import io.agentscope.harness.agent.sandbox.snapshot.LocalSnapshotSpec;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshot;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class AgentRunSandboxStartFailureTest {

    @TempDir Path temp;
    private MockWebServer server;
    private AgentRunSandboxClientOptions options;
    private AgentRunSandboxState state;
    private boolean failMcpConnect;
    private boolean failProbe;
    private boolean missingWorkspace;
    private int probeExitCode;
    private boolean failSetup;
    private boolean failRestore;
    private int restores;
    private int persists;
    private int mcpExecs;
    private int mcpCloses;
    private AgentRunSandboxClient client;
    private SessionSandboxStateStore store;
    private SandboxLease lease;
    private SandboxLifecycleMiddleware middleware;
    private RuntimeContext context;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        options =
                new AgentRunSandboxClientOptions()
                        .setApiKey("test-key")
                        .setAccountId("123456789012")
                        .setRegion("cn-hangzhou")
                        .setTemplateName("agentscope-default")
                        .setMcpServerUrl("https://example.com/mcp")
                        .setDataPlaneBaseUrl(baseUrl())
                        .setHttpClient(new OkHttpClient())
                        .setMaxRetries(1);
        client =
                new AgentRunSandboxClient(options, null) {
                    @Override
                    public Sandbox resume(SandboxState restored) {
                        state = (AgentRunSandboxState) restored;
                        return sandbox();
                    }
                };
        state = (AgentRunSandboxState) client.create(new WorkspaceSpec(), null, null).getState();
        state.setSandboxId("retained-live");
        state.setWorkspaceRootReady(true);
        state.setWorkspaceProjectionHash("previous-projection");
        store = mock(SessionSandboxStateStore.class);
        when(store.getAgentId()).thenReturn("agent");
        lease = mock(SandboxLease.class);
        middleware =
                new SandboxLifecycleMiddleware(
                        new SandboxManager(client, store, "agent", key -> lease),
                        new SandboxBackedFilesystem());
        context = RuntimeContext.builder().sessionId("session").build();
        context.put(
                SandboxContext.class,
                SandboxContext.builder()
                        .isolationScope(IsolationScope.SESSION)
                        .releasePolicy(SandboxReleasePolicy.RETAIN)
                        .build());
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    private String baseUrl() {
        String url = server.url("/").toString();
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private Sandbox sandbox() {
        AgentRunDataPlaneHttp http = new AgentRunDataPlaneHttp(options);
        AgentRunMcpChannel mcp = mock(AgentRunMcpChannel.class);
        doAnswer(
                        invocation -> {
                            if (failMcpConnect) {
                                throw new IllegalStateException("mcp connect failed");
                            }
                            return null;
                        })
                .when(mcp)
                .connect();
        doAnswer(
                        invocation -> {
                            mcpExecs++;
                            return new AgentRunMcpChannel.ExecResult(0, "", "");
                        })
                .when(mcp)
                .exec(any(), any(), anyInt());
        doAnswer(
                        invocation -> {
                            mcpCloses++;
                            return null;
                        })
                .when(mcp)
                .close();
        return new AgentRunSandbox(state, options, http, mcp, true) {
            @Override
            protected ExecResult doExec(RuntimeContext ctx, String command, int timeout)
                    throws Exception {
                if (failProbe) {
                    throw new IOException("temporary guest connection failure");
                }
                return new ExecResult(missingWorkspace ? 1 : probeExitCode, "", "", false);
            }

            @Override
            protected void doSetupWorkspace() throws Exception {
                if (failSetup) {
                    throw new IOException("temporary initialization failure");
                }
            }

            @Override
            protected void doHydrateWorkspace(InputStream archive) throws Exception {
                restores++;
                if (failRestore) {
                    throw new IOException("temporary restore failure");
                }
            }

            @Override
            protected InputStream doPersistWorkspace() throws Exception {
                persists++;
                return super.doPersistWorkspace();
            }
        };
    }

    private void saved() throws Exception {
        String serialized = client.serializeState(state);
        when(store.load(any())).thenReturn(Optional.of(serialized));
    }

    private void ready(String id) {
        server.enqueue(
                new MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "application/json")
                        .setBody("{\"sandboxId\":\"" + id + "\",\"status\":\"READY\"}"));
    }

    private void request(String method, String path) throws Exception {
        RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals(method, request.getMethod());
        assertEquals(path, request.getPath());
    }

    private void failedCallPreservesStoredState() throws Exception {
        assertThrows(RuntimeException.class, () -> middleware.acquireForCall(context));
        verify(lease).close();
        verify(store).save(any(), any());
        assertNull(context.get(SandboxAcquireResult.class));
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 429, 500, 503})
    void failedGetPreservesLiveSandboxAndCanRetry(int status) throws Exception {
        saved();
        server.enqueue(new MockResponse().setResponseCode(status));
        failedCallPreservesStoredState();
        assertEquals("retained-live", state.getSandboxId());
        assertTrue(state.isWorkspaceRootReady());
        assertEquals("previous-projection", state.getWorkspaceProjectionHash());
        assertEquals(1, mcpCloses);
        assertEquals(1, server.getRequestCount());
        request("GET", "/sandboxes/retained-live");

        ready("retained-live");
        ready("retained-live");
        middleware.acquireForCall(context);
        assertEquals("retained-live", state.getSandboxId());
        assertTrue(context.get(SandboxAcquireResult.class).getSandbox().isRunning());
        assertEquals(3, server.getRequestCount());
        assertEquals(0, restores);
    }

    @Test
    void transportFailurePreservesLiveSandbox() throws Exception {
        saved();
        options.setHttpClient(
                new OkHttpClient.Builder()
                        .addInterceptor(
                                chain -> {
                                    throw new IOException("network unavailable");
                                })
                        .build());
        failedCallPreservesStoredState();
        assertEquals("retained-live", state.getSandboxId());
        assertTrue(state.isWorkspaceRootReady());
        assertEquals(1, mcpCloses);
        assertEquals(0, server.getRequestCount());
    }

    @Test
    void terminalStateOnExistingSandboxPreservesIdAndClosesMcpWithoutDeleting() throws Exception {
        saved();
        ready("retained-live");
        server.enqueue(
                new MockResponse().setResponseCode(200).setBody("{\"status\":\"TERMINATED\"}"));
        failedCallPreservesStoredState();
        assertEquals("retained-live", state.getSandboxId());
        assertEquals(1, mcpCloses);
        assertEquals(2, server.getRequestCount());
        request("GET", "/sandboxes/retained-live");
        request("GET", "/sandboxes/retained-live");
    }

    @Test
    void mcpConnectFailureOnExistingSandboxPreservesSandboxAndWorkspaceMetadata() throws Exception {
        saved();
        failMcpConnect = true;
        ready("retained-live");
        ready("retained-live");
        failedCallPreservesStoredState();
        assertEquals("retained-live", state.getSandboxId());
        assertTrue(state.isWorkspaceRootReady());
        assertEquals("previous-projection", state.getWorkspaceProjectionHash());
        assertEquals(1, mcpCloses);
        assertEquals(2, server.getRequestCount());

        failMcpConnect = false;
        ready("retained-live");
        ready("retained-live");
        middleware.acquireForCall(context);
        assertTrue(context.get(SandboxAcquireResult.class).getSandbox().isRunning());
        assertEquals(0, restores);
    }

    @Test
    void abnormalProbeExitPreservesWorkspaceAndRemoteSandboxForRetry() throws Exception {
        saved();
        probeExitCode = 127;
        ready("retained-live");
        ready("retained-live");
        failedCallPreservesStoredState();
        assertEquals("retained-live", state.getSandboxId());
        assertTrue(state.isWorkspaceRootReady());
        assertEquals("previous-projection", state.getWorkspaceProjectionHash());
        assertEquals(0, restores);
        assertEquals(1, mcpCloses);
        assertEquals(2, server.getRequestCount());

        probeExitCode = 0;
        ready("retained-live");
        ready("retained-live");
        middleware.acquireForCall(context);
        assertTrue(context.get(SandboxAcquireResult.class).getSandbox().isRunning());
        assertEquals(0, restores);
        assertEquals(4, server.getRequestCount());
    }

    @ParameterizedTest
    @ValueSource(strings = {"restore", "entries", "projection"})
    void retryAfterWorkspaceMutationFailureRestoresInsteadOfTrustingPartialTree(String stage)
            throws Exception {
        String workspaceRoot = temp.resolve("workspace").toString();
        state.setWorkspaceRoot(workspaceRoot);
        state.getWorkspaceSpec().setRoot(workspaceRoot);
        state.setSnapshot(new LocalSnapshotSpec(temp).build("saved-archive"));
        state.getSnapshot().persist(new ByteArrayInputStream(new byte[] {1}));
        if (stage.equals("entries")) {
            FileEntry first = new FileEntry("partially initialized");
            first.setEphemeral(true);
            LocalFileEntry second = new LocalFileEntry();
            second.setSourcePath(temp.resolve("missing-source").toString());
            second.setEphemeral(true);
            state.getWorkspaceSpec().setEntries(new LinkedHashMap<>());
            state.getWorkspaceSpec().getEntries().put("first.txt", first);
            state.getWorkspaceSpec().getEntries().put("second.txt", second);
        } else {
            failRestore = true;
            if (stage.equals("restore")) {
                missingWorkspace = true;
            } else {
                Path source = Files.createDirectory(temp.resolve("projection"));
                Files.writeString(source.resolve("AGENTS.md"), "project instructions");
                WorkspaceProjectionEntry projection = new WorkspaceProjectionEntry();
                projection.setSourceRoot(source.toString());
                projection.setIncludeRoots(List.of("AGENTS.md"));
                state.getWorkspaceSpec().getEntries().put("projection", projection);
            }
        }
        saved();
        ready("retained-live");
        ready("retained-live");
        assertThrows(RuntimeException.class, () -> middleware.acquireForCall(context));
        if (stage.equals("entries")) {
            assertEquals(
                    "partially initialized", Files.readString(temp.resolve("workspace/first.txt")));
        }
        ArgumentCaptor<String> savedJson = ArgumentCaptor.forClass(String.class);
        verify(store).save(any(), savedJson.capture());
        assertFalse(state.isWorkspaceRootReady(), "a partially initialized tree must be restored");
        assertNull(state.getWorkspaceProjectionHash(), "retry must reapply the projection");
        assertEquals("retained-live", state.getSandboxId());
        assertEquals(1, mcpCloses);
        assertEquals(2, server.getRequestCount(), "do not destroy the pre-existing instance");

        int restoresBeforeRetry = restores;
        failRestore = false;
        missingWorkspace = false;
        Files.writeString(temp.resolve("missing-source"), "complete");
        when(store.load(any())).thenReturn(Optional.of(savedJson.getValue()));
        ready("retained-live");
        ready("retained-live");
        middleware.acquireForCall(context);
        assertEquals(restoresBeforeRetry + (stage.equals("projection") ? 2 : 1), restores);
        assertTrue(state.isWorkspaceRootReady());
        assertTrue(context.get(SandboxAcquireResult.class).getSandbox().isRunning());
        assertEquals(4, server.getRequestCount());
    }

    @Test
    void non404ErrorWithNotFoundInBodyPreservesWorkspaceMetadataAndSkipsCreate() throws Exception {
        saved();
        server.enqueue(
                new MockResponse()
                        .setResponseCode(403)
                        .setHeader("Content-Type", "application/json")
                        .setBody("{\"code\":\"RamRoleNotFound\",\"message\":\"NotFound\"}"));
        failedCallPreservesStoredState();
        assertEquals("retained-live", state.getSandboxId());
        assertTrue(state.isWorkspaceRootReady());
        assertEquals("previous-projection", state.getWorkspaceProjectionHash());
        assertEquals(1, mcpCloses);
        assertEquals(1, server.getRequestCount());
        request("GET", "/sandboxes/retained-live");
    }

    @Test
    void lostCreateResponseDeletesOrReattachesDeterministicSandboxWithout409Deadlock()
            throws Exception {
        // Sub-case A: sandboxId is null, GET returns 404, POST creates on remote then fails (e.g.
        // retry hits 409 Conflict) -> cleanupAfterStartFailure deletes the derived sandboxId
        state.setSandboxId(null);
        state.setWorkspaceRootReady(false);
        String expectedId = AgentRunSandboxClient.deriveSandboxId(state.getSessionId());
        saved();
        server.enqueue(new MockResponse().setResponseCode(404));
        server.enqueue(new MockResponse().setResponseCode(409).setBody("{\"code\":\"Conflict\"}"));
        server.enqueue(new MockResponse().setResponseCode(204));

        failedCallPreservesStoredState();
        assertNull(state.getSandboxId());
        assertEquals(1, mcpCloses);
        request("GET", "/sandboxes/" + expectedId);
        request("POST", "/sandboxes");
        request("DELETE", "/sandboxes/" + expectedId);

        // Sub-case B: even if delete had failed or process crashed leaving sandboxId == null in
        // store while the remote sandbox is already READY, the next call probes GET first,
        // reattaches without calling POST (avoiding 409), and re-initializes the workspace
        ArgumentCaptor<String> savedJson = ArgumentCaptor.forClass(String.class);
        verify(store).save(any(), savedJson.capture());
        when(store.load(any())).thenReturn(Optional.of(savedJson.getValue()));

        ready(expectedId);
        ready(expectedId);
        middleware.acquireForCall(context);
        assertEquals(expectedId, state.getSandboxId());
        assertTrue(state.isWorkspaceRootReady());
        assertTrue(context.get(SandboxAcquireResult.class).getSandbox().isRunning());
        request("GET", "/sandboxes/" + expectedId);
        request("GET", "/sandboxes/" + expectedId);
        assertEquals(5, server.getRequestCount());
    }

    @Test
    void failedSetupOfNewAllocationClearsStaleMetadataAndDeletesOnlyNewAllocation()
            throws Exception {
        state.setSandboxId(null);
        state.setWorkspaceRootReady(true);
        state.setWorkspaceProjectionHash("old-instance-projection");
        failSetup = true;
        String expectedId = AgentRunSandboxClient.deriveSandboxId(state.getSessionId());
        server.enqueue(new MockResponse().setResponseCode(404));
        ready(expectedId);
        ready(expectedId);

        AgentRunSandbox sandbox = (AgentRunSandbox) sandbox();
        assertThrows(Exception.class, sandbox::start);
        assertTrue(sandbox.isSandboxAllocationCreatedDuringStart());
        assertFalse(state.isWorkspaceRootReady());
        assertNull(state.getWorkspaceProjectionHash());

        server.enqueue(new MockResponse().setResponseCode(204));
        sandbox.cleanupAfterStartFailure();
        assertFalse(sandbox.isSandboxAllocationCreatedDuringStart());
        assertNull(state.getSandboxId());
        assertEquals(1, mcpCloses);
        request("GET", "/sandboxes/" + expectedId);
        request("POST", "/sandboxes");
        request("GET", "/sandboxes/" + expectedId);
        request("DELETE", "/sandboxes/" + expectedId);
        assertEquals(4, server.getRequestCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedNewAllocationIsDeletedAndRetryRederivesDeterministicId(boolean expired)
            throws Exception {
        String expectedId;
        if (expired) {
            expectedId = "retained-live";
            state.setSnapshot(new LocalSnapshotSpec(temp).build("archive"));
            state.getSnapshot().persist(new ByteArrayInputStream(new byte[] {1}));
            failRestore = true;
            server.enqueue(new MockResponse().setResponseCode(404));
        } else {
            expectedId = AgentRunSandboxClient.deriveSandboxId(state.getSessionId());
            state.setSandboxId(null);
            state.setWorkspaceRootReady(false);
            failMcpConnect = true;
            server.enqueue(new MockResponse().setResponseCode(404));
        }
        saved();
        ready(expectedId);
        ready(expectedId);
        server.enqueue(new MockResponse().setResponseCode(204));

        failedCallPreservesStoredState();
        assertNull(state.getSandboxId());
        assertFalse(state.isWorkspaceRootReady());
        assertNull(state.getWorkspaceProjectionHash());
        assertEquals(1, mcpCloses);
        request("GET", "/sandboxes/" + expectedId);
        request("POST", "/sandboxes");
        request("GET", "/sandboxes/" + expectedId);
        request("DELETE", "/sandboxes/" + expectedId);
        assertEquals(4, server.getRequestCount());

        // Subsequent retry re-derives the deterministic sandboxId from sessionId and succeeds
        failRestore = false;
        failMcpConnect = false;
        ArgumentCaptor<String> savedJson = ArgumentCaptor.forClass(String.class);
        verify(store).save(any(), savedJson.capture());
        when(store.load(any())).thenReturn(Optional.of(savedJson.getValue()));

        String retryId = AgentRunSandboxClient.deriveSandboxId(state.getSessionId());
        server.enqueue(new MockResponse().setResponseCode(404));
        ready(retryId);
        ready(retryId);
        middleware.acquireForCall(context);
        assertEquals(retryId, state.getSandboxId());
        assertTrue(context.get(SandboxAcquireResult.class).getSandbox().isRunning());
        request("GET", "/sandboxes/" + retryId);
        request("POST", "/sandboxes");
        request("GET", "/sandboxes/" + retryId);
    }

    @Test
    void failedWaitUntilReadyAfterCreateStillDeletesNewlyAllocatedSandbox() throws Exception {
        state.setSandboxId(null);
        state.setWorkspaceRootReady(false);
        String expectedId = AgentRunSandboxClient.deriveSandboxId(state.getSessionId());
        saved();
        server.enqueue(new MockResponse().setResponseCode(404));
        ready(expectedId);
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"status\":\"FAILED\"}"));
        server.enqueue(new MockResponse().setResponseCode(204));

        failedCallPreservesStoredState();
        assertNull(state.getSandboxId());
        assertEquals(1, mcpCloses);
        request("GET", "/sandboxes/" + expectedId);
        request("POST", "/sandboxes");
        request("GET", "/sandboxes/" + expectedId);
        request("DELETE", "/sandboxes/" + expectedId);
    }

    @Test
    void failedCleanupDeletePreservesCreatedIdUntilRetrySucceeds() throws Exception {
        state.setSandboxId(null);
        state.setWorkspaceRootReady(false);
        failSetup = true;
        String expectedId = AgentRunSandboxClient.deriveSandboxId(state.getSessionId());
        server.enqueue(new MockResponse().setResponseCode(404));
        ready(expectedId);
        ready(expectedId);
        Sandbox sandbox = sandbox();
        assertThrows(Exception.class, sandbox::start);
        assertEquals(expectedId, state.getSandboxId());

        server.enqueue(new MockResponse().setResponseCode(500));
        assertThrows(Exception.class, sandbox::cleanupAfterStartFailure);
        assertEquals(expectedId, state.getSandboxId());
        assertEquals(1, mcpCloses);

        server.enqueue(new MockResponse().setResponseCode(204));
        sandbox.cleanupAfterStartFailure();
        assertNull(state.getSandboxId());
        request("GET", "/sandboxes/" + expectedId);
        request("POST", "/sandboxes");
        request("GET", "/sandboxes/" + expectedId);
        request("DELETE", "/sandboxes/" + expectedId);
        request("DELETE", "/sandboxes/" + expectedId);
    }

    @Test
    void cleanupTargetsItsOwnAllocationWithoutClearingReplacementState() throws Exception {
        state.setSandboxId(null);
        state.setWorkspaceRootReady(false);
        failSetup = true;
        String expectedId = AgentRunSandboxClient.deriveSandboxId(state.getSessionId());
        server.enqueue(new MockResponse().setResponseCode(404));
        ready(expectedId);
        ready(expectedId);
        Sandbox sandbox = sandbox();
        assertThrows(Exception.class, sandbox::start);

        state.setSandboxId("another-allocation");
        state.setWorkspaceRootReady(true);
        state.setWorkspaceProjectionHash("another-projection");
        server.enqueue(new MockResponse().setResponseCode(204));
        sandbox.cleanupAfterStartFailure();
        sandbox.cleanupAfterStartFailure();

        request("GET", "/sandboxes/" + expectedId);
        request("POST", "/sandboxes");
        request("GET", "/sandboxes/" + expectedId);
        request("DELETE", "/sandboxes/" + expectedId);
        assertEquals(4, server.getRequestCount());
        assertEquals("another-allocation", state.getSandboxId());
        assertTrue(state.isWorkspaceRootReady());
        assertEquals("another-projection", state.getWorkspaceProjectionHash());
    }

    @Test
    void failedStartNeverDeletesOrRecreatesCallerOwnedSandbox() throws Exception {
        state.setSandboxOwned(false);
        server.enqueue(new MockResponse().setResponseCode(404));
        Sandbox notFoundSandbox = sandbox();
        assertThrows(Exception.class, notFoundSandbox::start);
        notFoundSandbox.cleanupAfterStartFailure();
        assertEquals("retained-live", state.getSandboxId());
        assertEquals(1, server.getRequestCount());

        failProbe = true;
        ready("retained-live");
        ready("retained-live");
        Sandbox probeFailed = sandbox();
        assertThrows(Exception.class, probeFailed::start);
        probeFailed.cleanupAfterStartFailure();
        assertEquals("retained-live", state.getSandboxId());
        assertEquals(3, server.getRequestCount());
    }

    @Test
    void deletePolicyFailedStartOnNewAllocationDeletesOnceAndSkipsPersistence() throws Exception {
        context.put(
                SandboxContext.class,
                SandboxContext.builder()
                        .isolationScope(IsolationScope.SESSION)
                        .releasePolicy(SandboxReleasePolicy.DELETE)
                        .build());
        SandboxSnapshot snapshot = new LocalSnapshotSpec(temp).build("delete-new-archive");
        byte[] priorArchive = new byte[] {1, 2, 3};
        snapshot.persist(new ByteArrayInputStream(priorArchive));
        state.setSandboxId(null);
        state.setWorkspaceRootReady(false);
        state.setWorkspaceOnNas(true);
        state.setSnapshot(snapshot);
        failSetup = true;
        String expectedId = AgentRunSandboxClient.deriveSandboxId(state.getSessionId());
        saved();
        server.enqueue(new MockResponse().setResponseCode(404));
        ready(expectedId);
        ready(expectedId);
        server.enqueue(new MockResponse().setResponseCode(204));

        assertThrows(RuntimeException.class, () -> middleware.acquireForCall(context));
        verify(lease).close();
        verify(store, never()).save(any(), any());
        assertEquals(0, mcpExecs);
        assertEquals(0, persists);
        try (InputStream restored = snapshot.restore()) {
            assertArrayEquals(priorArchive, restored.readAllBytes());
        }
        assertNull(state.getSandboxId());
        assertFalse(state.isWorkspaceRootReady());
        assertNull(context.get(SandboxAcquireResult.class));
        request("GET", "/sandboxes/" + expectedId);
        request("POST", "/sandboxes");
        request("GET", "/sandboxes/" + expectedId);
        request("DELETE", "/sandboxes/" + expectedId);
        assertEquals(4, server.getRequestCount());
    }

    @Test
    void deletePolicyFailedStartOnPreExistingSandboxDeletesViaReleaseAndSkipsPersistence()
            throws Exception {
        context.put(
                SandboxContext.class,
                SandboxContext.builder()
                        .isolationScope(IsolationScope.SESSION)
                        .releasePolicy(SandboxReleasePolicy.DELETE)
                        .build());
        SandboxSnapshot snapshot = new LocalSnapshotSpec(temp).build("delete-existing-archive");
        byte[] priorArchive = new byte[] {4, 5, 6};
        snapshot.persist(new ByteArrayInputStream(priorArchive));
        state.setSnapshot(snapshot);
        failMcpConnect = true;
        saved();
        ready("retained-live");
        ready("retained-live");
        server.enqueue(new MockResponse().setResponseCode(204));

        assertThrows(RuntimeException.class, () -> middleware.acquireForCall(context));
        verify(lease).close();
        verify(store, never()).save(any(), any());
        assertEquals(0, persists);
        try (InputStream restored = snapshot.restore()) {
            assertArrayEquals(priorArchive, restored.readAllBytes());
        }
        assertNull(state.getSandboxId());
        assertNull(context.get(SandboxAcquireResult.class));
        request("GET", "/sandboxes/retained-live");
        request("GET", "/sandboxes/retained-live");
        request("DELETE", "/sandboxes/retained-live");
        assertEquals(3, server.getRequestCount());
    }

    @Test
    void retainPolicyFailedCleanupAttachesSuppressedExceptionAndPreservesCreatedId()
            throws Exception {
        state.setSandboxId(null);
        state.setWorkspaceRootReady(false);
        failSetup = true;
        String expectedId = AgentRunSandboxClient.deriveSandboxId(state.getSessionId());
        saved();
        server.enqueue(new MockResponse().setResponseCode(404));
        ready(expectedId);
        ready(expectedId);
        server.enqueue(new MockResponse().setResponseCode(500).setBody("delete failed"));

        RuntimeException thrown =
                assertThrows(RuntimeException.class, () -> middleware.acquireForCall(context));
        assertNotNull(thrown.getCause());
        assertEquals(1, thrown.getCause().getSuppressed().length);
        assertTrue(thrown.getCause().getSuppressed()[0].getMessage().contains("500"));
        verify(lease).close();
        verify(store).save(any(), any());
        assertEquals(expectedId, state.getSandboxId());
        assertFalse(state.isWorkspaceRootReady());
        assertEquals(1, mcpCloses);
        request("GET", "/sandboxes/" + expectedId);
        request("POST", "/sandboxes");
        request("GET", "/sandboxes/" + expectedId);
        request("DELETE", "/sandboxes/" + expectedId);
    }

    @Test
    void failedMcpInitializeClosesUnderlyingTransportWithoutRetainingClient() {
        server.setDispatcher(
                new Dispatcher() {
                    @Override
                    public MockResponse dispatch(RecordedRequest request) {
                        return new MockResponse().setResponseCode(500).setBody("boom");
                    }
                });
        AgentRunSandboxClientOptions mcpOpts =
                new AgentRunSandboxClientOptions()
                        .setApiKey("test-key")
                        .setTemplateName("agentscope-default")
                        .setMcpServerUrl(baseUrl() + "/mcp")
                        .setReadTimeoutSeconds(2);
        AgentRunMcpChannel channel = new AgentRunMcpChannel(mcpOpts);
        assertThrows(RuntimeException.class, channel::connect);
        int requestsAfterFirst = server.getRequestCount();
        assertTrue(requestsAfterFirst >= 1);
        // A second connect() must attempt initialization again rather than short-circuiting on a
        // retained failed client.
        assertThrows(RuntimeException.class, channel::connect);
        assertTrue(server.getRequestCount() > requestsAfterFirst);
        channel.close();
    }
}
