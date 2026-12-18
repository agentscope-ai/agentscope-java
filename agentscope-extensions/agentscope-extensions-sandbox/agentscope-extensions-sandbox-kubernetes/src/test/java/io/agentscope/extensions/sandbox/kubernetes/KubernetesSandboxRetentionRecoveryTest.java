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
package io.agentscope.extensions.sandbox.kubernetes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.extensions.sandbox.kubernetes.client.CommandExecutor;
import io.agentscope.extensions.sandbox.kubernetes.client.CreateSandboxOptions;
import io.agentscope.extensions.sandbox.kubernetes.client.SandboxClient;
import io.agentscope.extensions.sandbox.kubernetes.client.config.DirectConnectionConfig;
import io.agentscope.extensions.sandbox.kubernetes.client.config.GatewayConnectionConfig;
import io.agentscope.extensions.sandbox.kubernetes.client.config.LocalTunnelConnectionConfig;
import io.agentscope.extensions.sandbox.kubernetes.client.config.SandboxConnectionConfig;
import io.agentscope.extensions.sandbox.kubernetes.client.crd.SandboxClaim;
import io.agentscope.extensions.sandbox.kubernetes.client.crd.SandboxClaimSpec.EnvVar;
import io.agentscope.extensions.sandbox.kubernetes.client.exceptions.SandboxCreationException;
import io.agentscope.extensions.sandbox.kubernetes.client.internal.K8sHelper;
import io.agentscope.extensions.sandbox.kubernetes.client.internal.SandboxConnector;
import io.agentscope.extensions.sandbox.kubernetes.client.model.ExecutionResult;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.middleware.SandboxLifecycleMiddleware;
import io.agentscope.harness.agent.sandbox.LazySandboxBinding;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxAcquireResult;
import io.agentscope.harness.agent.sandbox.SandboxContext;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxIsolationKey;
import io.agentscope.harness.agent.sandbox.SandboxManager;
import io.agentscope.harness.agent.sandbox.SandboxReleasePolicy;
import io.agentscope.harness.agent.sandbox.SandboxState;
import io.agentscope.harness.agent.sandbox.SessionSandboxStateStore;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotClient;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotSpec;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;

class KubernetesSandboxRetentionRecoveryTest {

    private static final String AGENT_ID = "retention-recovery";
    private static final String SESSION_ID = "same-session";
    private static final String NAMESPACE = "retained-namespace";
    private static final String WARM_POOL = "retained-pool";

    @ParameterizedTest
    @EnumSource(SandboxReleasePolicy.class)
    void resumeWithoutCallOptionsPreservesLegacyClientOverride(SandboxReleasePolicy policy)
            throws Exception {
        KubernetesSandboxClientOptions options = new KubernetesSandboxClientOptions();
        options.setKubernetesClient(mock(KubernetesClient.class));
        Sandbox expected = mock(Sandbox.class);
        AtomicInteger resumes = new AtomicInteger();
        KubernetesSandboxClient client =
                new KubernetesSandboxClient(options) {
                    @Override
                    public Sandbox resume(SandboxState state) {
                        resumes.incrementAndGet();
                        return expected;
                    }
                };
        SessionSandboxStateStore store = store();
        SandboxContext config =
                SandboxContext.builder()
                        .workspaceSpec(new WorkspaceSpec())
                        .isolationScope(IsolationScope.SESSION)
                        .releasePolicy(policy)
                        .build();
        RuntimeContext ctx = context(config);
        KubernetesSandboxState saved = new KubernetesSandboxState();
        saved.setWorkspaceSpec(new WorkspaceSpec());
        saved.setNamespace(NAMESPACE);
        saved.setClaimName("existing-claim");
        store.save(key(ctx), client.serializeState(saved));

        try (var clients = mockConstruction(SandboxClient.class)) {
            SandboxAcquireResult result =
                    new SandboxManager(client, store, AGENT_ID).acquire(config, ctx);

            assertSame(expected, result.getSandbox());
            assertEquals(1, resumes.get());
            assertTrue(clients.constructed().isEmpty());
            assertEquals("existing-claim", storedState(client, store, ctx).getClaimName());
        }
    }

    @Test
    void legacyResumeKeepsClientDefaultsSeparateFromPersistedClaimNamespace() {
        KubernetesSandboxClient client = client();
        KubernetesSandboxState state = new KubernetesSandboxState();
        state.setWorkspaceSpec(new WorkspaceSpec());
        state.setNamespace("workload-namespace");
        state.setClaimName("existing-claim");
        state.setClaimOwned(true);
        var existing = sdkSandbox("retained-sandbox");

        try (MockedConstruction<SandboxClient> clients =
                mockConstruction(
                        SandboxClient.class,
                        (sdk, construction) -> {
                            LocalTunnelConnectionConfig connection =
                                    (LocalTunnelConnectionConfig) construction.arguments().get(0);
                            assertEquals(NAMESPACE, connection.routerNamespace());
                            when(sdk.getSandbox("existing-claim", "workload-namespace"))
                                    .thenReturn(existing);
                        })) {
            assertSame(state, client.resume(state).getState());

            verify(clients.constructed().get(0)).getSandbox("existing-claim", "workload-namespace");
            verify(clients.constructed().get(0), never())
                    .createSandbox(any(CreateSandboxOptions.class));
            verify(existing, never()).terminate();
        }
    }

    @ParameterizedTest
    @CsvSource({"readiness,false", "readiness,true", "metadata,false", "metadata,true"})
    void failedCreateCleanupReachesDiscardAndPersistsRetryableState(
            String failureStage, boolean discardFails) throws Exception {
        KubernetesSandboxClientOptions options = new KubernetesSandboxClientOptions();
        options.setKubernetesClient(mock(KubernetesClient.class));
        options.setNamespace(NAMESPACE);
        options.setWarmPoolName(WARM_POOL);
        options.setApiUrl("http://localhost:12345");
        KubernetesSandboxClient client = new KubernetesSandboxClient(options);
        SessionSandboxStateStore store = store();
        SandboxLifecycleMiddleware middleware = middleware(client, store);
        RemoteSnapshotClient snapshots = mock(RemoteSnapshotClient.class);
        RuntimeContext ctx =
                context(
                        SandboxContext.builder()
                                .workspaceSpec(new WorkspaceSpec())
                                .snapshotSpec(new RemoteSnapshotSpec(snapshots))
                                .isolationScope(IsolationScope.SESSION)
                                .releasePolicy(SandboxReleasePolicy.RETAIN)
                                .build());
        IllegalStateException creationFailure = new IllegalStateException(failureStage + " failed");
        IllegalStateException cleanup = new IllegalStateException("cleanup failed");

        try (var helpers =
                        mockConstruction(
                                K8sHelper.class,
                                (helper, construction) -> {
                                    when(helper.createSandboxClaim(
                                                    any(), any(), any(), any(), any(), any(), any(),
                                                    any()))
                                            .thenReturn(new SandboxClaim());
                                    if (failureStage.equals("metadata")) {
                                        when(helper.resolveSandboxName(
                                                        anyString(), anyString(), anyLong()))
                                                .thenReturn("allocated-sandbox");
                                        when(helper.getSandbox(anyString(), anyString()))
                                                .thenThrow(creationFailure);
                                    } else {
                                        when(helper.resolveSandboxName(
                                                        anyString(), anyString(), anyLong()))
                                                .thenThrow(creationFailure);
                                    }
                                    var deletion = doThrow(cleanup);
                                    if (!discardFails) {
                                        deletion = deletion.doNothing();
                                    }
                                    deletion.when(helper)
                                            .deleteSandboxClaim(anyString(), anyString());
                                });
                var connectors = mockConstruction(SandboxConnector.class)) {
            RuntimeException error =
                    assertThrows(RuntimeException.class, () -> middleware.acquireForCall(ctx));

            SandboxCreationException creation =
                    assertInstanceOf(SandboxCreationException.class, error.getCause());
            assertSame(creationFailure, creation.getCause());
            assertSame(cleanup, creationFailure.getSuppressed()[0]);
            KubernetesSandboxState saved = storedState(client, store, ctx);
            ArgumentCaptor<String> claim = ArgumentCaptor.forClass(String.class);
            K8sHelper helper = helpers.constructed().get(0);
            verify(helper)
                    .createSandboxClaim(
                            claim.capture(), any(), any(), any(), any(), any(), any(), any());
            verify(helper, times(2)).deleteSandboxClaim(claim.getValue(), NAMESPACE);
            if (discardFails) {
                assertEquals(claim.getValue(), saved.getClaimName());
                assertSame(cleanup, creation.getSuppressed()[0]);
            } else {
                assertNull(saved.getClaimName());
            }
            assertFalse(saved.isWorkspaceRootReady());
            assertNotNull(saved.getSnapshot().getId());
            verifyNoInteractions(snapshots);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "direct", "gateway"})
    void successfulRetainedCallResumesSameClaimWithCallConnectionOptions(String connectionMode)
            throws Exception {
        KubernetesSandboxClient client = client();
        SessionSandboxStateStore store = store();
        SandboxLifecycleMiddleware middleware = middleware(client, store);
        KubernetesClient callClient = mock(KubernetesClient.class);
        KubernetesSandboxClientOptions callOptions = new KubernetesSandboxClientOptions();
        callOptions.setKubernetesClient(callClient);
        callOptions.setNamespace("session-namespace");
        callOptions.setFileApiBaseDir("");
        callOptions.setServerPort(9000);
        if ("direct".equals(connectionMode)) {
            callOptions.setApiUrl("https://session-router.example");
        } else if ("gateway".equals(connectionMode)) {
            callOptions.setGatewayName("session-gateway");
            callOptions.setGatewayNamespace("gateway-namespace");
            callOptions.setGatewayScheme("https");
        }
        SandboxContext config =
                SandboxContext.builder()
                        .workspaceSpec(new WorkspaceSpec())
                        .clientOptions(callOptions)
                        .isolationScope(IsolationScope.SESSION)
                        .releasePolicy(SandboxReleasePolicy.RETAIN)
                        .build();
        var firstSandbox = sdkSandbox("retained-sandbox");
        var resumedSandbox = sdkSandbox("retained-sandbox");
        List<List<?>> connectionArguments = new ArrayList<>(2);

        try (MockedConstruction<SandboxClient> clients =
                mockConstruction(
                        SandboxClient.class,
                        (sdk, construction) -> {
                            connectionArguments.add(construction.arguments());
                            when(sdk.createSandbox(any(CreateSandboxOptions.class)))
                                    .thenReturn(firstSandbox);
                            when(sdk.getSandbox(anyString(), anyString()))
                                    .thenReturn(resumedSandbox);
                        })) {
            RuntimeContext first = context(config);
            middleware.acquireForCall(first);
            middleware.releaseForCall(first);
            KubernetesSandboxState retained = storedState(client, store, first);
            assertNotNull(retained.getClaimName());
            assertTrue(retained.isClaimOwned());

            RuntimeContext next = context(config);
            middleware.acquireForCall(next);
            middleware.releaseForCall(next);

            assertEquals(retained.getClaimName(), storedState(client, store, next).getClaimName());
            assertEquals("session-namespace", storedState(client, store, next).getNamespace());
            assertEquals(2, clients.constructed().size());
            verify(clients.constructed().get(0)).createSandbox(any(CreateSandboxOptions.class));
            verify(clients.constructed().get(1))
                    .getSandbox(retained.getClaimName(), "session-namespace");
            verify(clients.constructed().get(1), never())
                    .createSandbox(any(CreateSandboxOptions.class));
            verify(firstSandbox, never()).terminate();
            verify(resumedSandbox, never()).terminate();
            verify(firstSandbox).closeConnection();
            verify(resumedSandbox).closeConnection();
            for (List<?> arguments : connectionArguments) {
                assertSame(callClient, arguments.get(1));
                SandboxConnectionConfig connection =
                        assertInstanceOf(SandboxConnectionConfig.class, arguments.get(0));
                assertEquals(9000, connection.serverPort());
                switch (connectionMode) {
                    case "direct" -> {
                        DirectConnectionConfig direct =
                                assertInstanceOf(DirectConnectionConfig.class, connection);
                        assertEquals("https://session-router.example", direct.apiUrl());
                    }
                    case "gateway" -> {
                        GatewayConnectionConfig gateway =
                                assertInstanceOf(GatewayConnectionConfig.class, connection);
                        assertEquals("session-gateway", gateway.gatewayName());
                        assertEquals("gateway-namespace", gateway.gatewayNamespace());
                        assertEquals("https", gateway.gatewayScheme());
                    }
                    default -> {
                        LocalTunnelConnectionConfig tunnel =
                                assertInstanceOf(LocalTunnelConnectionConfig.class, connection);
                        assertEquals("session-namespace", tunnel.routerNamespace());
                    }
                }
            }
        }
    }

    @Test
    void failedRetainedReconnectPreservesClaimAndStateForNextCall() throws Exception {
        KubernetesSandboxClient client = client();
        SessionSandboxStateStore store = store();
        SandboxLifecycleMiddleware middleware = middleware(client, store);
        KubernetesFilesystemSpec spec =
                new KubernetesFilesystemSpec()
                        .client(client)
                        .namespace("session-namespace")
                        .fileApiBaseDir("")
                        .releasePolicy(SandboxReleasePolicy.RETAIN);
        spec.isolationScope(IsolationScope.SESSION);
        SandboxContext config = spec.toSandboxContext();
        var firstSandbox = sdkSandbox("retained-sandbox");
        var recovered = sdkSandbox("retained-sandbox");
        IllegalStateException connectionFailure = new IllegalStateException("router unavailable");

        try (MockedConstruction<SandboxClient> clients =
                mockConstruction(
                        SandboxClient.class,
                        (sdk, construction) -> {
                            when(sdk.createSandbox(any(CreateSandboxOptions.class)))
                                    .thenReturn(firstSandbox);
                            if (construction.getCount() == 2) {
                                when(sdk.getSandbox(anyString(), anyString()))
                                        .thenThrow(connectionFailure);
                            } else {
                                when(sdk.getSandbox(anyString(), anyString()))
                                        .thenReturn(recovered);
                            }
                        })) {
            RuntimeContext first = context(config);
            middleware.acquireForCall(first);
            first.get(LazySandboxBinding.class).get();
            middleware.releaseForCall(first);
            String saved = store.load(key(first)).orElseThrow();
            KubernetesSandboxState retained = storedState(client, store, first);

            RuntimeContext failed = context(config);
            middleware.acquireForCall(failed);
            RuntimeException failure =
                    assertThrows(
                            RuntimeException.class,
                            () -> failed.get(LazySandboxBinding.class).get());
            var resumeFailure =
                    assertInstanceOf(
                            SandboxException.SandboxRuntimeException.class, failure.getCause());
            assertSame(connectionFailure, resumeFailure.getCause());
            assertEquals(saved, store.load(key(failed)).orElseThrow());

            RuntimeContext retry = context(config);
            middleware.acquireForCall(retry);
            retry.get(LazySandboxBinding.class).get();
            middleware.releaseForCall(retry);

            assertEquals(retained.getClaimName(), storedState(client, store, retry).getClaimName());
            assertEquals(3, clients.constructed().size());
            for (SandboxClient sdk : clients.constructed().subList(1, 3)) {
                verify(sdk).getSandbox(retained.getClaimName(), "session-namespace");
                verify(sdk, never()).createSandbox(any(CreateSandboxOptions.class));
            }
            verify(firstSandbox, never()).terminate();
            verify(recovered, never()).terminate();
        }
    }

    @Test
    void retryAfterFailedFirstStartRecreatesClearedClaimInSameIsolationSlot() throws Exception {
        KubernetesSandboxClient client = client();
        SessionSandboxStateStore store = store();
        SandboxLifecycleMiddleware middleware = middleware(client, store);
        RemoteSnapshotClient snapshots = mock(RemoteSnapshotClient.class);
        when(snapshots.exists(anyString())).thenReturn(true);
        when(snapshots.download(anyString()))
                .thenAnswer(
                        invocation ->
                                new ByteArrayInputStream(
                                        "snapshot-data".getBytes(StandardCharsets.UTF_8)));
        KubernetesSandboxClientOptions allocationOptions = new KubernetesSandboxClientOptions();
        allocationOptions.setNamespace("session-namespace");
        allocationOptions.setWarmPoolName("session-pool");
        allocationOptions.setWorkspaceRoot("/session-workspace");
        allocationOptions.setFileApiBaseDir("");
        allocationOptions.setClaimEnv(List.of(new EnvVar("WORKSPACE_MODE", "retained", null)));
        allocationOptions.setShutdownAfterSeconds(600L);
        SandboxContext config =
                SandboxContext.builder()
                        .workspaceSpec(new WorkspaceSpec())
                        .clientOptions(allocationOptions)
                        .snapshotSpec(new RemoteSnapshotSpec(snapshots))
                        .isolationScope(IsolationScope.SESSION)
                        .releasePolicy(SandboxReleasePolicy.RETAIN)
                        .build();
        var failed = sdkSandbox("failed-sandbox");
        when(failed.commands().run(anyString()))
                .thenThrow(new IllegalStateException("temporary mkdir failure"));
        var recovered = sdkSandbox("recovered-sandbox");

        try (MockedConstruction<SandboxClient> clients =
                mockConstruction(
                        SandboxClient.class,
                        (sdk, context) -> {
                            when(sdk.createSandbox(any(CreateSandboxOptions.class)))
                                    .thenReturn(context.getCount() == 1 ? failed : recovered);
                        })) {
            RuntimeContext first = context(config);
            assertThrows(RuntimeException.class, () -> middleware.acquireForCall(first));
            verify(failed).terminate();
            KubernetesSandboxState cleared = storedState(client, store, first);
            assertNull(cleared.getClaimName());
            assertFalse(cleared.isWorkspaceRootReady());
            String snapshotId = cleared.getSnapshot().getId();

            RuntimeContext retry = context(config);
            middleware.acquireForCall(retry);
            KubernetesSandboxState restored =
                    (KubernetesSandboxState)
                            retry.get(SandboxAcquireResult.class).getSandbox().getState();
            assertEquals(snapshotId, restored.getSnapshot().getId());
            assertEquals(allocationOptions.getNamespace(), restored.getNamespace());
            assertEquals(allocationOptions.getWarmPoolName(), restored.getWarmPoolName());
            assertEquals(allocationOptions.getWorkspaceRoot(), restored.getWorkspaceRoot());
            assertNotNull(restored.getClaimName());
            verify(snapshots, times(2)).exists(snapshotId);
            verify(snapshots, times(2)).download(snapshotId);
            middleware.releaseForCall(retry);

            KubernetesSandboxState saved = storedState(client, store, retry);
            assertEquals(restored.getClaimName(), saved.getClaimName());
            assertTrue(saved.isWorkspaceRootReady());
            ArgumentCaptor<CreateSandboxOptions> options =
                    ArgumentCaptor.forClass(CreateSandboxOptions.class);
            verify(clients.constructed().get(1)).createSandbox(options.capture());
            assertEquals(allocationOptions.getNamespace(), options.getValue().namespace());
            assertEquals(allocationOptions.getWarmPoolName(), options.getValue().warmPool());
            assertEquals(allocationOptions.getClaimEnv(), options.getValue().env());
            assertEquals(
                    allocationOptions.getShutdownAfterSeconds(),
                    options.getValue().shutdownAfterSeconds());
            verify(recovered, never()).terminate();
            verify(recovered).closeConnection();
        }
    }

    @Test
    void retryAfterRetainedClaimStartFailureReusesExistingClaimWithoutDeletion() throws Exception {
        KubernetesSandboxClient client = client();
        SessionSandboxStateStore store = store();
        SandboxLifecycleMiddleware middleware = middleware(client, store);
        SandboxContext config = config();
        RuntimeContext first = context(config);
        KubernetesSandboxState existing = new KubernetesSandboxState();
        existing.setSessionId("retained-session");
        existing.setWorkspaceSpec(new WorkspaceSpec());
        existing.setNamespace(NAMESPACE);
        existing.setClaimName("existing-claim");
        existing.setClaimOwned(true);
        existing.setWorkspaceRootReady(true);
        existing.setWorkspaceProjectionHash("retained-projection");
        store.save(key(first), client.serializeState(existing));
        var failed = sdkSandbox("retained-sandbox");
        when(failed.commands().run(anyString(), any(Duration.class)))
                .thenThrow(new IllegalStateException("temporary probe failure"));
        var recovered = sdkSandbox("retained-sandbox");

        try (MockedConstruction<SandboxClient> clients =
                mockConstruction(
                        SandboxClient.class,
                        (sdk, context) ->
                                when(sdk.getSandbox("existing-claim", NAMESPACE))
                                        .thenReturn(
                                                context.getCount() == 1 ? failed : recovered))) {
            assertThrows(RuntimeException.class, () -> middleware.acquireForCall(first));
            KubernetesSandboxState preserved = storedState(client, store, first);
            assertEquals("existing-claim", preserved.getClaimName());
            assertTrue(preserved.isWorkspaceRootReady());
            assertEquals("retained-projection", preserved.getWorkspaceProjectionHash());

            RuntimeContext retry = context(config);
            middleware.acquireForCall(retry);
            middleware.releaseForCall(retry);

            assertEquals("existing-claim", storedState(client, store, retry).getClaimName());
            for (SandboxClient sdk : clients.constructed()) {
                verify(sdk).getSandbox("existing-claim", NAMESPACE);
                verify(sdk, never()).createSandbox(any(CreateSandboxOptions.class));
            }
            verify(failed, never()).terminate();
            verify(recovered, never()).terminate();
        }
    }

    @Test
    void retryAfterFailedCleanupReattachesClaimInsteadOfReplacingOrDeletingIt() throws Exception {
        KubernetesSandboxClient client = client();
        SessionSandboxStateStore store = store();
        SandboxLifecycleMiddleware middleware = middleware(client, store);
        SandboxContext config = config();
        var failed = sdkSandbox("failed-sandbox");
        when(failed.commands().run(anyString()))
                .thenThrow(new IllegalStateException("temporary mkdir failure"));
        doThrow(new IllegalStateException("delete failed")).when(failed).terminate();
        var recovered = sdkSandbox("recovered-sandbox");

        try (MockedConstruction<SandboxClient> clients =
                mockConstruction(
                        SandboxClient.class,
                        (sdk, context) -> {
                            when(sdk.createSandbox(any(CreateSandboxOptions.class)))
                                    .thenReturn(failed);
                            when(sdk.getSandbox(anyString(), anyString())).thenReturn(recovered);
                        })) {
            RuntimeContext first = context(config);
            assertThrows(RuntimeException.class, () -> middleware.acquireForCall(first));
            KubernetesSandboxState preserved = storedState(client, store, first);
            assertNotNull(preserved.getClaimName());

            RuntimeContext retry = context(config);
            middleware.acquireForCall(retry);
            middleware.releaseForCall(retry);

            verify(clients.constructed().get(1))
                    .getSandbox(preserved.getClaimName(), preserved.getNamespace());
            verify(clients.constructed().get(1), never())
                    .createSandbox(any(CreateSandboxOptions.class));
            verify(failed).terminate();
            verify(recovered, never()).terminate();
            assertEquals(
                    preserved.getClaimName(), storedState(client, store, retry).getClaimName());
        }
    }

    @Test
    void missingRetainedClaimDoesNotCreateReplacementOrOverwriteState() throws Exception {
        KubernetesSandboxClient client = client();
        SessionSandboxStateStore store = store();
        SandboxLifecycleMiddleware middleware = middleware(client, store);
        RuntimeContext ctx = context(config());
        KubernetesSandboxState existing = new KubernetesSandboxState();
        existing.setSessionId("retained-session");
        existing.setWorkspaceSpec(new WorkspaceSpec());
        existing.setNamespace(NAMESPACE);
        existing.setClaimName("existing-claim");
        existing.setClaimOwned(true);
        String saved = client.serializeState(existing);
        store.save(key(ctx), saved);

        try (MockedConstruction<SandboxClient> clients =
                mockConstruction(
                        SandboxClient.class,
                        (sdk, construction) ->
                                when(sdk.getSandbox("existing-claim", NAMESPACE))
                                        .thenThrow(
                                                new KubernetesClientException(
                                                        "not found", 404, null)))) {
            assertThrows(RuntimeException.class, () -> middleware.acquireForCall(ctx));

            verify(clients.constructed().get(0), never())
                    .createSandbox(any(CreateSandboxOptions.class));
            assertEquals(saved, store.load(key(ctx)).orElseThrow());
        }
    }

    @Test
    void defaultDeleteRecreatesClearedClaimUsingCurrentCallOptions() throws Exception {
        KubernetesSandboxClient client = client();
        SessionSandboxStateStore store = store();
        SandboxLifecycleMiddleware middleware = middleware(client, store);
        SandboxContext firstConfig =
                SandboxContext.builder()
                        .workspaceSpec(new WorkspaceSpec())
                        .isolationScope(IsolationScope.SESSION)
                        .build();
        KubernetesSandboxClientOptions nextOptions = new KubernetesSandboxClientOptions();
        nextOptions.setNamespace("new-namespace");
        nextOptions.setWarmPoolName("new-pool");
        nextOptions.setWorkspaceRoot("/new-workspace");
        nextOptions.setClaimEnv(List.of(new EnvVar("MODE", "new", null)));
        nextOptions.setShutdownAfterSeconds(900L);
        SandboxContext nextConfig =
                SandboxContext.builder()
                        .workspaceSpec(new WorkspaceSpec())
                        .clientOptions(nextOptions)
                        .isolationScope(IsolationScope.SESSION)
                        .build();
        var firstSandbox = sdkSandbox("first-sandbox");
        var nextSandbox = sdkSandbox("next-sandbox");
        List<LocalTunnelConnectionConfig> connections = new ArrayList<>(2);

        try (MockedConstruction<SandboxClient> clients =
                mockConstruction(
                        SandboxClient.class,
                        (sdk, construction) -> {
                            connections.add(
                                    (LocalTunnelConnectionConfig) construction.arguments().get(0));
                            when(sdk.createSandbox(any(CreateSandboxOptions.class)))
                                    .thenReturn(
                                            construction.getCount() == 1
                                                    ? firstSandbox
                                                    : nextSandbox);
                        })) {
            RuntimeContext first = context(firstConfig);
            middleware.acquireForCall(first);
            middleware.releaseForCall(first);
            assertNull(storedState(client, store, first).getClaimName());
            verify(firstSandbox).terminate();

            RuntimeContext next = context(nextConfig);
            middleware.acquireForCall(next);
            middleware.releaseForCall(next);

            ArgumentCaptor<CreateSandboxOptions> options =
                    ArgumentCaptor.forClass(CreateSandboxOptions.class);
            verify(clients.constructed().get(1)).createSandbox(options.capture());
            assertEquals(nextOptions.getNamespace(), options.getValue().namespace());
            assertEquals(nextOptions.getWarmPoolName(), options.getValue().warmPool());
            assertEquals(nextOptions.getClaimEnv(), options.getValue().env());
            assertEquals(
                    nextOptions.getShutdownAfterSeconds(),
                    options.getValue().shutdownAfterSeconds());
            assertEquals(NAMESPACE, connections.get(0).routerNamespace());
            assertEquals("new-namespace", connections.get(1).routerNamespace());
            verify(clients.constructed().get(1), never()).getSandbox(anyString(), anyString());
            verify(nextSandbox).terminate();
        }
    }

    private static KubernetesSandboxClient client() {
        KubernetesSandboxClientOptions options = new KubernetesSandboxClientOptions();
        options.setKubernetesClient(mock(KubernetesClient.class));
        options.setNamespace(NAMESPACE);
        options.setWarmPoolName(WARM_POOL);
        options.setFileApiBaseDir(null);
        return new KubernetesSandboxClient(options);
    }

    private static SessionSandboxStateStore store() {
        return new SessionSandboxStateStore(new InMemoryAgentStateStore(), AGENT_ID);
    }

    private static SandboxLifecycleMiddleware middleware(
            KubernetesSandboxClient client, SessionSandboxStateStore store) {
        return new SandboxLifecycleMiddleware(
                new SandboxManager(client, store, AGENT_ID), new SandboxBackedFilesystem());
    }

    private static SandboxContext config() {
        return SandboxContext.builder()
                .workspaceSpec(new WorkspaceSpec())
                .isolationScope(IsolationScope.SESSION)
                .releasePolicy(SandboxReleasePolicy.RETAIN)
                .build();
    }

    private static RuntimeContext context(SandboxContext config) {
        return RuntimeContext.builder()
                .sessionId(SESSION_ID)
                .put(SandboxContext.class, config)
                .build();
    }

    private static SandboxIsolationKey key(RuntimeContext context) {
        return SandboxIsolationKey.resolve(IsolationScope.SESSION, context, AGENT_ID).orElseThrow();
    }

    private static KubernetesSandboxState storedState(
            KubernetesSandboxClient client, SessionSandboxStateStore store, RuntimeContext context)
            throws Exception {
        return (KubernetesSandboxState)
                client.deserializeState(store.load(key(context)).orElseThrow());
    }

    private static io.agentscope.extensions.sandbox.kubernetes.client.Sandbox sdkSandbox(
            String id) {
        var sandbox = mock(io.agentscope.extensions.sandbox.kubernetes.client.Sandbox.class);
        when(sandbox.isActive()).thenReturn(true);
        when(sandbox.sandboxId()).thenReturn(id);
        CommandExecutor commands = mock(CommandExecutor.class);
        when(commands.run(anyString())).thenReturn(new ExecutionResult("", "", 0));
        when(commands.run(anyString(), any(Duration.class)))
                .thenReturn(new ExecutionResult("", "", 0));
        when(sandbox.commands()).thenReturn(commands);
        return sandbox;
    }
}
