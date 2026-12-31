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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.extensions.sandbox.kubernetes.client.CreateSandboxOptions;
import io.agentscope.extensions.sandbox.kubernetes.client.SandboxClient;
import io.agentscope.extensions.sandbox.kubernetes.client.config.DirectConnectionConfig;
import io.agentscope.extensions.sandbox.kubernetes.client.config.GatewayConnectionConfig;
import io.agentscope.extensions.sandbox.kubernetes.client.config.LocalTunnelConnectionConfig;
import io.agentscope.extensions.sandbox.kubernetes.client.config.SandboxConnectionConfig;
import io.agentscope.extensions.sandbox.kubernetes.client.exceptions.SandboxCreationException;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxErrorCode;
import io.agentscope.harness.agent.sandbox.SandboxException;
import io.agentscope.harness.agent.sandbox.SandboxState;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.agentscope.harness.agent.sandbox.json.HarnessSandboxJacksonModule;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSandboxSnapshot;
import io.agentscope.harness.agent.sandbox.snapshot.RemoteSnapshotSpec;
import io.agentscope.harness.agent.sandbox.snapshot.SandboxSnapshotSpec;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Harness {@link io.agentscope.harness.agent.sandbox.SandboxClient} for
 * agent-sandbox backed Kubernetes sandboxes.
 *
 * <p>Delegates lifecycle and transport to the Java agent-sandbox client SDK
 * ({@link SandboxClient}).
 */
public class KubernetesSandboxClient
        implements io.agentscope.harness.agent.sandbox.SandboxClient<
                KubernetesSandboxClientOptions> {

    private static final Logger log = LoggerFactory.getLogger(KubernetesSandboxClient.class);

    private final ObjectMapper objectMapper;
    private final KubernetesSandboxClientOptions defaultOptions;
    private volatile KubernetesClient sharedClient;
    private volatile Config sharedClientConfig;

    public KubernetesSandboxClient() {
        this(new KubernetesSandboxClientOptions(), null);
    }

    public KubernetesSandboxClient(KubernetesSandboxClientOptions defaultOptions) {
        this(defaultOptions, null);
    }

    /**
     * @param defaultOptions template options merged into create and resume calls
     * @param objectMapper optional mapper; when null a default mapper is created with harness and
     *     Kubernetes Jackson modules
     */
    public KubernetesSandboxClient(
            KubernetesSandboxClientOptions defaultOptions, ObjectMapper objectMapper) {
        this.defaultOptions =
                defaultOptions != null ? defaultOptions : new KubernetesSandboxClientOptions();
        this.objectMapper =
                objectMapper != null
                        ? objectMapper
                        : new ObjectMapper()
                                .findAndRegisterModules()
                                .registerModule(new HarnessSandboxJacksonModule())
                                .registerModule(new KubernetesHarnessSandboxJacksonModule());
    }

    /**
     * Creates the backing claim eagerly. If cleanup of a confirmed allocation fails,
     * returns a pre-start handle whose {@link Sandbox#start()} reports the creation failure so
     * the failed-start lifecycle can retry cleanup and preserve the allocation identity.
     */
    @Override
    public Sandbox create(
            WorkspaceSpec workspaceSpec,
            SandboxSnapshotSpec snapshotSpec,
            KubernetesSandboxClientOptions options) {
        String sessionId = UUID.randomUUID().toString();
        KubernetesSandboxClientOptions merged = merge(options);

        KubernetesSandboxState state = new KubernetesSandboxState();
        state.setSessionId(sessionId);
        state.setWorkspaceSpec(workspaceSpec);
        state.setNamespace(merged.getNamespace());
        state.setWorkspaceRoot(merged.getWorkspaceRoot());
        state.setFileApiBaseDir(merged.getFileApiBaseDir());
        state.setWarmPoolName(merged.getWarmPoolName());
        state.setClaimOwned(true);
        state.setWorkspaceRootReady(false);

        if (snapshotSpec != null) {
            state.setSnapshot(snapshotSpec.build(sessionId));
        }

        String claimName =
                "as-sbx-"
                        + sessionId
                                .replace("-", "")
                                .substring(0, Math.min(20, sessionId.replace("-", "").length()));
        state.setClaimName(claimName);

        log.debug(
                "[sandbox-k8s] Creating sandbox sessionId={} ns={} warmPool={} claim={}",
                sessionId,
                state.getNamespace(),
                state.getWarmPoolName(),
                claimName);

        KubernetesSandbox sandbox = null;
        try {
            SandboxClient sdkClient = buildSdkClient(merged);
            io.agentscope.extensions.sandbox.kubernetes.client.Sandbox sdkSandbox;
            try {
                sdkSandbox =
                        sdkClient.createSandbox(
                                CreateSandboxOptions.builder(merged.getWarmPoolName())
                                        .namespace(merged.getNamespace())
                                        .claimName(claimName)
                                        .env(merged.getClaimEnv())
                                        .sandboxReadyTimeoutSeconds(
                                                merged.getSandboxReadyTimeoutSeconds())
                                        .shutdownAfterSeconds(merged.getShutdownAfterSeconds())
                                        .build());
            } catch (SandboxCreationException e) {
                return new KubernetesSandbox(state, sdkClient, e);
            }
            sandbox = new KubernetesSandbox(state, sdkClient, sdkSandbox, true);
            sandbox.refreshSandboxCoordinates();
            return sandbox;
        } catch (Exception e) {
            if (sandbox != null) {
                try {
                    sandbox.cleanupAfterStartFailure();
                } catch (Exception cleanup) {
                    e.addSuppressed(cleanup);
                    sandbox.deferCreationFailure(e);
                    return sandbox;
                }
            }
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_START_ERROR,
                    "Failed to create agent-sandbox client: " + e.getMessage(),
                    e);
        }
    }

    @Override
    public Sandbox resume(SandboxState state) {
        return resume(state, null);
    }

    @Override
    public Sandbox resume(SandboxState state, KubernetesSandboxClientOptions options) {
        if (!(state instanceof KubernetesSandboxState k8s)) {
            throw new IllegalArgumentException(
                    "Expected KubernetesSandboxState but got: " + state.getClass().getName());
        }
        KubernetesSandboxClientOptions merged = merge(options);
        if (k8s.getClaimName() == null || k8s.getClaimName().isBlank()) {
            if (k8s.isClaimOwned()) {
                throw new SandboxException.SandboxNotAllocatedException(
                        "Owned Kubernetes sandbox has no allocated claim");
            }
            throw new SandboxException.SandboxConfigurationException(
                    "Kubernetes sandbox claim name is required for resume");
        }
        try {
            SandboxClient sdkClient = buildSdkClient(merged);
            io.agentscope.extensions.sandbox.kubernetes.client.Sandbox sdkSandbox =
                    sdkClient.getSandbox(k8s.getClaimName(), k8s.getNamespace());
            return new KubernetesSandbox(k8s, sdkClient, sdkSandbox, false);
        } catch (Exception e) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_START_ERROR,
                    "Failed to resume agent-sandbox client: " + e.getMessage(),
                    e);
        }
    }

    @Override
    public void delete(Sandbox sandbox) {
        if (!(sandbox instanceof KubernetesSandbox)) {
            throw new IllegalArgumentException("Expected a KubernetesSandbox");
        }
        try {
            // Explicit deletion must not persist a final workspace snapshot.
            sandbox.shutdown();
        } catch (Exception e) {
            throw new SandboxException.SandboxRuntimeException(
                    SandboxErrorCode.WORKSPACE_STOP_ERROR,
                    "Failed to delete Kubernetes sandbox",
                    e);
        }
    }

    /** Kubernetes supports reusing live claims between SDK-managed calls. */
    @Override
    public boolean supportsRetention() {
        return true;
    }

    @Override
    public String serializeState(SandboxState state) {
        try {
            return objectMapper.writeValueAsString(state);
        } catch (Exception e) {
            throw new SandboxException.SandboxConfigurationException(
                    "Failed to serialize Kubernetes sandbox state", e);
        }
    }

    @Override
    public SandboxState deserializeState(String json) {
        try {
            return objectMapper.readValue(json, SandboxState.class);
        } catch (Exception e) {
            throw new SandboxException.SandboxConfigurationException(
                    "Failed to deserialize Kubernetes sandbox state", e);
        }
    }

    /**
     * Restores the runtime storage client omitted from remote snapshot JSON while keeping the
     * persisted archive id. This is needed even when the existing Kubernetes claim resumes
     * successfully and the manager does not fall back to creating a new sandbox.
     */
    @Override
    public SandboxState deserializeState(String json, SandboxSnapshotSpec snapshotSpec) {
        SandboxState state = deserializeState(json);
        if (snapshotSpec instanceof RemoteSnapshotSpec remoteSpec
                && state.getSnapshot() instanceof RemoteSandboxSnapshot snapshot) {
            state.setSnapshot(new RemoteSandboxSnapshot(remoteSpec.getClient(), snapshot.getId()));
        }
        return state;
    }

    private SandboxClient buildSdkClient(KubernetesSandboxClientOptions opts) {
        KubernetesClient kc = resolveClient(opts);
        SandboxConnectionConfig connectionConfig = toConnectionConfig(opts);
        return new SandboxClient(
                connectionConfig,
                kc,
                Duration.ofSeconds(opts.getRequestTimeoutSeconds()),
                Duration.ofSeconds(opts.getPerAttemptTimeoutSeconds()));
    }

    /**
     * Maps harness options to an SDK connection config.
     *
     * @param opts harness options
     * @return SDK connection config
     */
    public static SandboxConnectionConfig toConnectionConfig(KubernetesSandboxClientOptions opts) {
        if (opts.getApiUrl() != null && !opts.getApiUrl().isBlank()) {
            return new DirectConnectionConfig(opts.getApiUrl(), opts.getServerPort());
        }
        if (opts.getGatewayName() != null && !opts.getGatewayName().isBlank()) {
            String gwNs =
                    opts.getGatewayNamespace() != null
                            ? opts.getGatewayNamespace()
                            : opts.getNamespace();
            return new GatewayConnectionConfig(
                    opts.getGatewayName(),
                    gwNs,
                    opts.getGatewayScheme(),
                    opts.getSandboxReadyTimeoutSeconds(),
                    opts.getServerPort());
        }
        // Preserve prior harness behaviour: port-forward into the sandbox namespace.
        return new LocalTunnelConnectionConfig(
                opts.getPortForwardTimeoutSeconds(),
                opts.getServerPort(),
                opts.getNamespace() != null ? opts.getNamespace() : "default");
    }

    private KubernetesSandboxClientOptions merge(KubernetesSandboxClientOptions callOptions) {
        KubernetesSandboxClientOptions base =
                defaultOptions != null ? defaultOptions : new KubernetesSandboxClientOptions();
        if (callOptions == null) {
            return copy(base);
        }
        KubernetesSandboxClientOptions o = copy(base);
        if (callOptions.getClaimEnv() != null) {
            o.setClaimEnv(callOptions.getClaimEnv());
        }
        if (callOptions.getKubernetesClient() != null) {
            o.setKubernetesClient(callOptions.getKubernetesClient());
        }
        if (callOptions.getKubernetesConfig() != null) {
            o.setKubernetesConfig(callOptions.getKubernetesConfig());
        }
        if (callOptions.getNamespace() != null) {
            o.setNamespace(callOptions.getNamespace());
        }
        if (callOptions.getWarmPoolName() != null) {
            o.setWarmPoolName(callOptions.getWarmPoolName());
        }
        if (callOptions.getWorkspaceRoot() != null) {
            o.setWorkspaceRoot(callOptions.getWorkspaceRoot());
        }
        if (callOptions.getFileApiBaseDir() != null) {
            o.setFileApiBaseDir(callOptions.getFileApiBaseDir());
        }
        if (callOptions.getApiUrl() != null) {
            o.setApiUrl(callOptions.getApiUrl());
        }
        if (callOptions.getGatewayName() != null) {
            o.setGatewayName(callOptions.getGatewayName());
        }
        if (callOptions.getGatewayNamespace() != null) {
            o.setGatewayNamespace(callOptions.getGatewayNamespace());
        }
        if (callOptions.getGatewayScheme() != null) {
            o.setGatewayScheme(callOptions.getGatewayScheme());
        }
        if (callOptions.getServerPort() > 0) {
            o.setServerPort(callOptions.getServerPort());
        }
        if (callOptions.getShutdownAfterSeconds() != null) {
            o.setShutdownAfterSeconds(callOptions.getShutdownAfterSeconds());
        }
        return o;
    }

    private static KubernetesSandboxClientOptions copy(KubernetesSandboxClientOptions src) {
        KubernetesSandboxClientOptions o = new KubernetesSandboxClientOptions();
        o.setKubernetesClient(src.getKubernetesClient());
        o.setKubernetesConfig(src.getKubernetesConfig());
        o.setNamespace(src.getNamespace());
        o.setWarmPoolName(src.getWarmPoolName());
        o.setClaimEnv(src.getClaimEnv());
        o.setWorkspaceRoot(src.getWorkspaceRoot());
        o.setFileApiBaseDir(src.getFileApiBaseDir());
        o.setApiUrl(src.getApiUrl());
        o.setGatewayName(src.getGatewayName());
        o.setGatewayNamespace(src.getGatewayNamespace());
        o.setGatewayScheme(src.getGatewayScheme());
        o.setServerPort(src.getServerPort());
        o.setSandboxReadyTimeoutSeconds(src.getSandboxReadyTimeoutSeconds());
        o.setCleanupTimeoutSeconds(src.getCleanupTimeoutSeconds());
        o.setRequestTimeoutSeconds(src.getRequestTimeoutSeconds());
        o.setPerAttemptTimeoutSeconds(src.getPerAttemptTimeoutSeconds());
        o.setPortForwardTimeoutSeconds(src.getPortForwardTimeoutSeconds());
        o.setShutdownAfterSeconds(src.getShutdownAfterSeconds());
        return o;
    }

    KubernetesClient resolveClient(KubernetesSandboxClientOptions merged) {
        KubernetesClient supplied = merged.getKubernetesClient();
        if (supplied != null) {
            return supplied;
        }
        Config config = merged.getKubernetesConfig();
        // A per-call config override must not reuse the template client.
        if (config != null && config != defaultOptions.getKubernetesConfig()) {
            return new KubernetesClientBuilder().withConfig(config).build();
        }
        KubernetesClient client = sharedClient;
        if (client != null && sharedClientConfig == config) {
            return client;
        }
        synchronized (this) {
            if (sharedClient != null && sharedClientConfig == config) {
                return sharedClient;
            }
            sharedClient =
                    config != null
                            ? new KubernetesClientBuilder().withConfig(config).build()
                            : new KubernetesClientBuilder().build();
            sharedClientConfig = config;
            return sharedClient;
        }
    }
}
