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

package io.agentscope.durable.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HandsBearerTokenFileTest {
    private static final URI BASE = URI.create("https://brain.invalid/hands/");
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    @TempDir Path directory;

    @Test
    void reloadsEachRequestAndFailsClosedAfterRemoval() throws Exception {
        Path file = directory.resolve("token");
        var headers = new HandsBearerTokenFile(BASE, CLIENT, file);
        for (String path : List.of("commands/stream", "receipts", "events")) {
            Files.writeString(file, path + "==\r\n");
            var request = HttpRequest.newBuilder(BASE.resolve(path)).header("Authorization", "old");
            headers.accept(request);
            assertEquals(
                    List.of("Bearer " + path + "=="),
                    request.build().headers().allValues("Authorization"));
        }
        Files.delete(file);
        assertThrows(
                IllegalStateException.class, () -> headers.accept(HttpRequest.newBuilder(BASE)));
    }

    @Test
    void rejectsMalformedOrOversizedSecretsWithoutEcho() throws Exception {
        Path file = directory.resolve("token");
        var headers = new HandsBearerTokenFile(BASE, CLIENT, file);
        for (String value :
                List.of(
                        "",
                        "secret\nother",
                        "secret value",
                        "secret" + "a".repeat(8192),
                        "secret\r\nX: bad")) {
            Files.writeString(file, value);
            var error =
                    assertThrows(
                            IllegalStateException.class,
                            () -> headers.accept(HttpRequest.newBuilder(BASE)));
            assertFalse(error.toString().contains("secret"));
        }
    }

    @Test
    void requiresTlsAndNoRedirects() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new HandsBearerTokenFile(
                                URI.create("http://brain.invalid/"), CLIENT, directory));
        var redirects = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build();
        assertThrows(
                IllegalArgumentException.class,
                () -> new HandsBearerTokenFile(BASE, redirects, directory));
    }
}
