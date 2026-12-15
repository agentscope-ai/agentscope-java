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
package io.agentscope.extensions.sandbox.kubernetes.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.extensions.sandbox.kubernetes.client.config.DirectConnectionConfig;
import io.agentscope.extensions.sandbox.kubernetes.client.crd.SandboxClaim;
import io.agentscope.extensions.sandbox.kubernetes.client.crd.SandboxResource;
import io.agentscope.extensions.sandbox.kubernetes.client.exceptions.SandboxCreationException;
import io.agentscope.extensions.sandbox.kubernetes.client.exceptions.SandboxException;
import io.agentscope.extensions.sandbox.kubernetes.client.internal.K8sHelper;
import io.agentscope.extensions.sandbox.kubernetes.client.internal.SandboxConnector;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;

class SandboxClientRetentionTest {

    @Test
    void ambiguousClaimCreationFailureDoesNotDeleteRemoteClaim() throws Exception {
        try (MockedConstruction<K8sHelper> helpers =
                mockConstruction(
                        K8sHelper.class,
                        (helper, context) ->
                                doThrow(new IllegalStateException("create response lost"))
                                        .when(helper)
                                        .createSandboxClaim(
                                                anyString(),
                                                anyString(),
                                                anyString(),
                                                any(),
                                                any(),
                                                any(),
                                                any(),
                                                any()))) {
            SandboxClient client = client();

            assertThrows(SandboxException.class, () -> client.createSandbox(options()));

            K8sHelper helper = helpers.constructed().get(0);
            verify(helper, never()).deleteSandboxClaim(anyString(), anyString());
            verify(helper, never()).resolveSandboxName(anyString(), anyString(), anyLong());
        }
    }

    @Test
    void confirmedClaimCreationIsCleanedUpWhenReadinessFails() throws Exception {
        try (MockedConstruction<K8sHelper> helpers =
                mockConstruction(
                        K8sHelper.class,
                        (helper, context) -> {
                            when(helper.createSandboxClaim(
                                            anyString(),
                                            anyString(),
                                            anyString(),
                                            any(),
                                            any(),
                                            any(),
                                            any(),
                                            any()))
                                    .thenReturn(new SandboxClaim());
                            when(helper.resolveSandboxName(anyString(), anyString(), anyLong()))
                                    .thenThrow(new IllegalStateException("readiness failed"));
                        })) {
            SandboxClient client = client();

            assertThrows(SandboxException.class, () -> client.createSandbox(options()));

            verify(helpers.constructed().get(0)).deleteSandboxClaim("claim-1", "default");
        }
    }

    @Test
    void cleanupFailureKeepsTheConfirmedAllocationHandle() throws Exception {
        try (MockedConstruction<K8sHelper> helpers =
                mockConstruction(
                        K8sHelper.class,
                        (helper, context) -> {
                            when(helper.createSandboxClaim(
                                            anyString(),
                                            anyString(),
                                            anyString(),
                                            any(),
                                            any(),
                                            any(),
                                            any(),
                                            any()))
                                    .thenReturn(new SandboxClaim());
                            when(helper.resolveSandboxName(anyString(), anyString(), anyLong()))
                                    .thenThrow(new IllegalStateException("readiness failed"));
                            doThrow(new IllegalStateException("cleanup failed"))
                                    .when(helper)
                                    .deleteSandboxClaim("claim-1", "default");
                        })) {
            SandboxClient client = client();

            SandboxCreationException error =
                    assertThrows(
                            SandboxCreationException.class, () -> client.createSandbox(options()));

            assertEquals("claim-1", error.getSandbox().claimName());
            assertEquals("default", error.getSandbox().namespace());
            assertEquals(1, error.getCause().getSuppressed().length);
            assertEquals("cleanup failed", error.getCause().getSuppressed()[0].getMessage());
        }
    }

    @Test
    void reattachResolutionFailureClosesConnectionWithoutTerminatingClaim() throws Exception {
        try (MockedConstruction<K8sHelper> helpers =
                        mockConstruction(
                                K8sHelper.class,
                                (helper, context) -> {
                                    when(helper.resolveSandboxName("claim-1", "default", 30))
                                            .thenReturn("sandbox-1")
                                            .thenThrow(
                                                    new IllegalStateException("resolution failed"));
                                    when(helper.getSandbox("sandbox-1", "default"))
                                            .thenReturn(new SandboxResource());
                                });
                MockedConstruction<Sandbox> sandboxes =
                        mockConstruction(
                                Sandbox.class,
                                (sandbox, context) -> {
                                    SandboxConnector connector = mock(SandboxConnector.class);
                                    when(sandbox.getConnector()).thenReturn(connector);
                                    when(sandbox.isActive()).thenReturn(true);
                                })) {
            SandboxClient client = client();
            Sandbox existing = client.getSandbox("claim-1", "default");
            doThrow(new IllegalStateException("close failed")).when(existing).closeConnection();

            SandboxException error =
                    assertThrows(
                            SandboxException.class, () -> client.getSandbox("claim-1", "default"));

            verify(existing).closeConnection();
            verify(existing, never()).terminate();
            verify(helpers.constructed().get(0), never())
                    .deleteSandboxClaim(anyString(), anyString());
            assertEquals(1, sandboxes.constructed().size());
            assertEquals(1, error.getCause().getSuppressed().length);
            assertEquals("close failed", error.getCause().getSuppressed()[0].getMessage());
        }
    }

    @Test
    void failedInitialConnectClosesLocalHandleAndDeletesConfirmedClaim() throws Exception {
        try (MockedConstruction<K8sHelper> helpers =
                        mockConstruction(
                                K8sHelper.class,
                                (helper, context) -> {
                                    when(helper.createSandboxClaim(
                                                    anyString(),
                                                    anyString(),
                                                    anyString(),
                                                    any(),
                                                    any(),
                                                    any(),
                                                    any(),
                                                    any()))
                                            .thenReturn(new SandboxClaim());
                                    when(helper.resolveSandboxName(
                                                    anyString(), anyString(), anyLong()))
                                            .thenReturn("sandbox-1");
                                    when(helper.waitForSandboxReady(
                                                    eq("sandbox-1"), eq("default"), anyLong()))
                                            .thenReturn(null);
                                });
                MockedConstruction<Sandbox> sandboxes =
                        mockConstruction(
                                Sandbox.class,
                                (sandbox, context) -> {
                                    SandboxConnector connector = mock(SandboxConnector.class);
                                    doThrow(new IllegalStateException("connect failed"))
                                            .when(connector)
                                            .connect();
                                    when(sandbox.getConnector()).thenReturn(connector);
                                })) {
            SandboxClient client = client();

            assertThrows(SandboxException.class, () -> client.createSandbox(options()));

            Sandbox sandbox = sandboxes.constructed().get(0);
            verify(sandbox).closeConnection();
            verify(sandbox, never()).terminate();
            verify(helpers.constructed().get(0)).deleteSandboxClaim("claim-1", "default");
        }
    }

    @Test
    void failedReattachConnectClosesNewHandleWithoutDeletingClaim() throws Exception {
        try (MockedConstruction<K8sHelper> helpers =
                        mockConstruction(
                                K8sHelper.class,
                                (helper, context) -> {
                                    when(helper.resolveSandboxName("claim-1", "default", 30))
                                            .thenReturn("sandbox-1");
                                    when(helper.getSandbox("sandbox-1", "default"))
                                            .thenReturn(new SandboxResource());
                                });
                MockedConstruction<Sandbox> sandboxes =
                        mockConstruction(
                                Sandbox.class,
                                (sandbox, context) -> {
                                    SandboxConnector connector = mock(SandboxConnector.class);
                                    doThrow(new IllegalStateException("connect failed"))
                                            .when(connector)
                                            .connect();
                                    when(sandbox.getConnector()).thenReturn(connector);
                                })) {
            SandboxClient client = client();

            assertThrows(SandboxException.class, () -> client.getSandbox("claim-1", "default"));

            Sandbox sandbox = sandboxes.constructed().get(0);
            verify(sandbox).closeConnection();
            verify(sandbox, never()).terminate();
            verify(helpers.constructed().get(0), never())
                    .deleteSandboxClaim(anyString(), anyString());
        }
    }

    private static SandboxClient client() {
        return new SandboxClient(
                new DirectConnectionConfig("http://127.0.0.1"), mock(KubernetesClient.class));
    }

    private static CreateSandboxOptions options() {
        return CreateSandboxOptions.builder("pool")
                .claimName("claim-1")
                .namespace("default")
                .build();
    }
}
