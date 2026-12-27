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

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Pattern;

final class HandsBearerTokenFile implements Consumer<HttpRequest.Builder> {
    private static final int MAX_BYTES = 8192;
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._~+/-]+=*(?:\r?\n)?");
    private final Path file;

    HandsBearerTokenFile(URI endpoint, HttpClient client, Path file) {
        if (!"https".equalsIgnoreCase(endpoint.getScheme())
                || endpoint.getHost() == null
                || endpoint.getUserInfo() != null
                || client.followRedirects() != HttpClient.Redirect.NEVER)
            throw new IllegalArgumentException(
                    "Bearer credentials require HTTPS without user info or redirects");
        this.file = Objects.requireNonNull(file);
    }

    @Override
    public void accept(HttpRequest.Builder request) {
        try (var input = Files.newInputStream(file)) {
            byte[] bytes = input.readNBytes(MAX_BYTES + 1);
            String token = new String(bytes, StandardCharsets.US_ASCII);
            if (bytes.length > MAX_BYTES || !TOKEN.matcher(token).matches())
                throw new IllegalStateException("Invalid Hands bearer credential");
            request.setHeader("Authorization", "Bearer " + token.stripTrailing());
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read Hands bearer credential", e);
        }
    }
}
