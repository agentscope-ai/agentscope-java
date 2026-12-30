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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.extensions.sandbox.kubernetes.client.Sandbox;
import io.agentscope.extensions.sandbox.kubernetes.client.SandboxClient;
import io.agentscope.extensions.sandbox.kubernetes.client.config.DirectConnectionConfig;
import io.agentscope.extensions.sandbox.kubernetes.client.internal.K8sHelper;
import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class KubernetesCommandTimeoutTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CAPABILITIES =
            "{\"execute\":{\"timeout_seconds\":true,\"max_timeout_seconds\":900,\"cleanup_timeout_seconds\":6}}";

    @Test
    void createAndResumePassTheMergedTimeoutToTheSdkClient() {
        KubernetesSandboxClientOptions defaults = new KubernetesSandboxClientOptions();
        defaults.setKubernetesClient(mock(KubernetesClient.class));
        defaults.setWarmPoolName("pool");
        KubernetesSandboxClientOptions override = new KubernetesSandboxClientOptions();
        override.setCommandTimeoutSeconds(900L);
        KubernetesSandboxState state = state();

        List<Duration> timeouts = new ArrayList<>();
        try (var clients =
                mockConstruction(
                        SandboxClient.class,
                        (sdk, context) -> timeouts.add((Duration) context.arguments().get(4)))) {
            KubernetesSandboxClient client = new KubernetesSandboxClient(defaults);
            client.resume(state);
            defaults.setCommandTimeoutSeconds(600L);
            client.create(new WorkspaceSpec(), null, null);
            client.resume(state);
            // Options that leave the timeout unset inherit the client default.
            client.resume(state, new KubernetesSandboxClientOptions());
            client.resume(state, override);
        }

        assertEquals(
                Arrays.asList(
                        null,
                        Duration.ofSeconds(600),
                        Duration.ofSeconds(600),
                        Duration.ofSeconds(600),
                        Duration.ofSeconds(900)),
                timeouts);
    }

    @Test
    void filesystemSpecExposesTheTimeout() {
        KubernetesFilesystemSpec spec = new KubernetesFilesystemSpec().commandTimeoutSeconds(600L);

        KubernetesSandboxClientOptions options =
                (KubernetesSandboxClientOptions) spec.toSandboxContext().getClientOptions();

        assertEquals(600L, options.getCommandTimeoutSeconds());
        assertThrows(IllegalArgumentException.class, () -> spec.commandTimeoutSeconds(0L));
    }

    @Test
    void workspaceArchivingUsesTheConfiguredTimeoutAndShellCommandsKeepTheirOwn() throws Exception {
        List<Integer> timeouts = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    boolean execute = exchange.getRequestURI().getPath().endsWith("/execute");
                    if (execute) {
                        JsonNode request = MAPPER.readTree(exchange.getRequestBody());
                        timeouts.add(request.path("timeout_seconds").asInt());
                    }
                    byte[] body =
                            (execute
                                            ? "{\"stdout\":\"\",\"stderr\":\"\",\"exit_code\":0}"
                                            : CAPABILITIES)
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();
        try {
            Sandbox sdk =
                    new Sandbox(
                            "claim-1",
                            "sandbox-1",
                            "default",
                            new DirectConnectionConfig(
                                    "http://127.0.0.1:" + server.getAddress().getPort()),
                            mock(K8sHelper.class),
                            Duration.ofSeconds(5),
                            Duration.ofSeconds(5),
                            Duration.ofSeconds(600));
            KubernetesSandboxState state = state();
            state.setFileApiBaseDir(null);
            KubernetesSandbox sandbox = new KubernetesSandbox(state, sdk);

            sandbox.doPersistWorkspace().close();
            sandbox.doHydrateWorkspace(new ByteArrayInputStream(new byte[] {1}));
            assertEquals(Set.of(600), Set.copyOf(timeouts));

            timeouts.clear();
            sandbox.doExec(null, "ls", 7);
            assertEquals(List.of(7), timeouts);
        } finally {
            server.stop(0);
        }
    }

    private static KubernetesSandboxState state() {
        KubernetesSandboxState state = new KubernetesSandboxState();
        state.setSessionId("session-1");
        state.setClaimName("claim-1");
        state.setNamespace("default");
        state.setClaimOwned(true);
        state.setWorkspaceRoot("/workspace");
        state.setWorkspaceSpec(new WorkspaceSpec());
        return state;
    }
}
