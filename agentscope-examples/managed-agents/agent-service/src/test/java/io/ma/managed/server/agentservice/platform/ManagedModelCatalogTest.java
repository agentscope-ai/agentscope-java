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
package io.ma.managed.server.agentservice.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.durable.DurableJson;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedModelCatalogTest {
    @Test
    void listsOnlyModelIdsFromATrustedEndpoint() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/v1/models",
                exchange -> {
                    try (exchange) {
                        if (!"Bearer test-key"
                                .equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                            exchange.sendResponseHeaders(401, -1);
                            return;
                        }
                        var body =
                                """
                                {"data":[{"id":"small","other":"private"},{"id":"large"},{}]}
                                """
                                        .getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                    }
                });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var crypto = ManagedDurablePlatformTest.crypto();
            var model =
                    (ObjectNode)
                            DurableJson.value(
                                    ManagedDurablePlatformTest.profile("template").model());
            model.put("baseUrl", base);
            var catalog =
                    new ManagedModelCatalog(
                            DurableJson.value(Map.of("default", model)), null, crypto);
            var provider =
                    model.deepCopy()
                            .put("api", "openai-completions")
                            .put("sealed", crypto.encrypt("test-key"));
            assertEquals(List.of("small", "large"), catalog.discover(provider));
            provider.put("sealed", crypto.encrypt("other-key"));
            assertEquals(List.of(), catalog.discover(provider));
            provider.put("baseUrl", base + "/elsewhere");
            assertThrows(IllegalArgumentException.class, () -> catalog.discover(provider));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void pinnedModelUsesProtectedCredentialsAcrossRevisions(@TempDir Path dir) {
        try (var records = JdbcRecordStore.sqlite(dir.resolve("models.db"))) {
            var crypto = ManagedDurablePlatformTest.crypto();
            var deployed =
                    DurableJson.value(
                            Map.of(
                                    "default",
                                    ManagedDurablePlatformTest.profile("template").model()));
            var catalog = new ManagedModelCatalog(deployed, records, crypto);
            var doc =
                    (ObjectNode)
                            DurableJson.parse(
                                    """
                                    {"revision":2,"providers":[{"id":"vendor","api":"openai-completions","baseUrl":"https://example.org/v1"}],
                                     "models":[{"alias":"fast","provider":"vendor","id":"small","scopes":["t/n"]}],"defaultAlias":"default"}
                                    """);
            var secret = crypto.encrypt("test-key");
            doc.withObject("/providers/0").put("sealed", secret);
            catalog.update(doc, true);
            var original = catalog.resolve(catalog.snapshot(), "t", "n", "fast");
            assertEquals("small", original.path("id").asText());
            assertEquals("test-key", catalog.apply(original.path("credentialEnv").asText()));
            assertThrows(
                    SecurityException.class,
                    () -> catalog.resolve(catalog.snapshot(), "t", "other", "fast"));
            assertFalse(catalog.options("t", "other").toString().contains("fast"));
            assertFalse(catalog.options("t", "n").toString().contains("credentialEnv"));
            assertFalse(catalog.snapshot().toString().contains(secret));
            doc.put("revision", 3).put("defaultAlias", "fast");
            assertThrows(IllegalArgumentException.class, () -> catalog.update(doc, true));
            doc.withObject("/models/0").put("id", "large").remove("scopes");
            catalog.update(doc, true);
            doc.put("revision", 1).put("defaultAlias", "default");
            catalog.update(doc, true);
            var restarted = new ManagedModelCatalog(deployed, records, crypto);
            assertEquals(
                    "large",
                    restarted
                            .resolve(restarted.snapshot(), "t", "n", "default")
                            .path("id")
                            .asText());
            assertEquals("small", original.path("id").asText());
            doc.withObject("/providers/0").put("baseUrl", "http://untrusted.example");
            assertThrows(IllegalArgumentException.class, () -> catalog.update(doc, false));
            doc.put("revision", 4).putArray("models");
            doc.putArray("providers");
            restarted.update(doc, true);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> restarted.resolve(restarted.snapshot(), "t", "n", "fast"));
            assertEquals("test-key", restarted.apply(original.path("credentialEnv").asText()));
        }
    }
}
