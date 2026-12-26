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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.sandbox.WorkspaceSpec;
import java.time.Instant;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;

class E2bSandboxPrewarmTest {
    @Test
    void checksRemainingLifetimeAndDeletesWithoutConnectingAgain() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            var options = new E2bSandboxClientOptions();
            options.setApiBaseUrl(server.url("/").toString());
            options.setApiKey("test-key");
            var client = new E2bSandboxClient(options, null);
            assertTrue(client.supportsPrewarm(null));
            server.enqueue(info(300));
            server.enqueue(info(280));
            server.enqueue(info(5));
            server.enqueue(new MockResponse().setResponseCode(204));

            var sandbox = (E2bSandbox) client.create(new WorkspaceSpec(), null, null);
            sandbox.prewarm();
            assertFalse(sandbox.getState().isWorkspaceRootReady());
            assertTrue(sandbox.isFresh());
            assertFalse(sandbox.isFresh());
            client.delete(sandbox);

            assertEquals(4, server.getRequestCount());
            assertEquals("POST /sandboxes HTTP/1.1", server.takeRequest().getRequestLine());
            assertEquals("GET /sandboxes/test-id HTTP/1.1", server.takeRequest().getRequestLine());
            assertEquals("GET /sandboxes/test-id HTTP/1.1", server.takeRequest().getRequestLine());
            assertEquals(
                    "DELETE /sandboxes/test-id HTTP/1.1", server.takeRequest().getRequestLine());
        }
    }

    private static MockResponse info(int seconds) {
        return new MockResponse()
                .setBody(
                        """
                        {"sandboxID":"test-id","state":"running","endAt":"%s"}
                        """
                                .formatted(Instant.now().plusSeconds(seconds)));
    }

    @Test
    void bypassesNativeSnapshotsAndNeverResolvesEnvironmentSuppliers() {
        var options = new E2bSandboxClientOptions();
        options.setPersistenceMode(E2bPersistenceMode.NATIVE_SNAPSHOT);
        assertFalse(new E2bSandboxClient().supportsPrewarm(options));
        options.setPersistenceMode(E2bPersistenceMode.TAR);
        options.getEnvs()
                .put(
                        "TOKEN",
                        () -> {
                            throw new AssertionError("premature env lookup");
                        });
        assertFalse(new E2bSandboxClient().supportsPrewarm(options));
        assertFalse(new E2bSandboxClient(options, null).supportsPrewarm(null));
    }
}
