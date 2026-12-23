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
package io.agentscope.harness.coding.tools;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Runs the optional local browser once per fetch, without sharing browser state across calls. */
record MoliRenderer(List<String> command, Duration timeout) {
    private static final int MAX_HTML_BYTES = 8 * 1024 * 1024;

    static MoliRenderer fromPath(String path) {
        if (path == null || path.isBlank()) return null;
        return new MoliRenderer(List.of(path), Duration.ofSeconds(30));
    }

    String render(URI uri) throws IOException, InterruptedException {
        if (!Path.of(command.get(0)).isAbsolute()) {
            throw new IOException("CODING_MOLI_PATH must be an absolute path");
        }
        if (uri.getHost() == null
                || !("http".equalsIgnoreCase(uri.getScheme())
                        || "https".equalsIgnoreCase(uri.getScheme()))) {
            throw new IOException("Moli requires an HTTP or HTTPS URL");
        }

        List<String> args = new ArrayList<>(command);
        args.addAll(
                List.of(
                        "fetch",
                        "--dump",
                        "html",
                        "--wait",
                        "networkidle",
                        "--strip-mode",
                        "js,css",
                        "--fail",
                        "--block-host-file-access",
                        "--block-private-networks",
                        "--",
                        uri.toString()));
        ProcessBuilder builder =
                new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD);
        // The browser runs on the application host. Do not pass along model or GitHub credentials.
        builder.environment().clear();
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            throw new IOException("Cannot start Moli. Check CODING_MOLI_PATH", e);
        }
        try {
            // Drain stdout while the browser is running. Both reading and exit share one deadline.
            FutureTask<String> result = new FutureTask<>(() -> readHtml(process));
            Thread reader = new Thread(result, "codingagent-moli-output");
            reader.setDaemon(true);
            reader.start();
            return result.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new IOException("Moli rendering timed out", e);
        } catch (ExecutionException e) {
            throw new IOException(e.getCause().getMessage(), e.getCause());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static String readHtml(Process process) throws IOException, InterruptedException {
        try (InputStream stdout = process.getInputStream()) {
            byte[] html = stdout.readNBytes(MAX_HTML_BYTES + 1);
            if (html.length > MAX_HTML_BYTES) {
                throw new IOException("Moli HTML exceeds 8 MiB");
            }
            int status = process.waitFor();
            if (status != 0) {
                throw new IOException("Moli rendering failed (exit code " + status + ")");
            }
            if (html.length == 0) throw new IOException("Moli returned no HTML");
            return new String(html, StandardCharsets.UTF_8);
        }
    }
}
