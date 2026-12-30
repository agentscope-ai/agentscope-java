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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.util.JsonUtils;
import java.net.InetSocketAddress;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FetchUrlToolTest {
    private static final String URL = "https://example.test/page?one=1&two=2";

    @Test
    void unsetOrBlankPathKeepsPlainHttpAndStatusErrors() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    try (exchange) {
                        byte[] html =
                                "<title>Order</title><p>Loading</p>"
                                        .getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, html.length);
                        exchange.getResponseBody().write(html);
                    }
                });
        server.createContext(
                "/missing",
                exchange -> {
                    try (exchange) {
                        exchange.sendResponseHeaders(404, -1);
                    }
                });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            FetchUrlTool tool = new FetchUrlTool(MoliRenderer.fromPath(null));
            assertEquals("Order Loading", tool.fetch_url(url));
            assertEquals(
                    "Error: HTTP 404 for " + url + "/missing", tool.fetch_url(url + "/missing"));
            assertEquals(
                    "Order Loading", new FetchUrlTool(MoliRenderer.fromPath(" ")).fetch_url(url));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void registeredToolCleansAndTruncatesRenderedHtml() throws Exception {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(withFakeMoli(Duration.ofSeconds(10)));
        var call =
                ToolUseBlock.builder()
                        .id("test")
                        .name("fetch_url")
                        .input(Map.of("url", URL))
                        .build();
        var param = ToolCallParam.builder().toolUseBlock(call).input(call.getInput()).build();
        var result = toolkit.callTool(param).block(Duration.ofSeconds(15));
        String json = ((TextBlock) result.getOutput().get(0)).getText();
        String prefix = "Confirmed & ready ";
        assertEquals(
                prefix + "x".repeat(20000 - prefix.length()) + "\n... (truncated)",
                JsonUtils.getJsonCodec().fromJson(json, String.class));
    }

    @Test
    void rejectsOversizedOrEmptyBrowserOutput() throws Exception {
        FetchUrlTool tool = withFakeMoli(Duration.ofSeconds(10));
        assertEquals(
                "Error fetching URL: Moli HTML exceeds 8 MiB",
                tool.fetch_url("https://example.test/large"));
        assertEquals(
                "Error fetching URL: Moli returned no HTML",
                tool.fetch_url("https://example.test/empty"));
    }

    @Test
    void reportsFailureWithoutReturningPartialOutputOrRetryingHttp() throws Exception {
        FetchUrlTool tool = withFakeMoli(Duration.ofSeconds(10));
        assertEquals(
                "Error fetching URL: Moli rendering failed (exit code 22)",
                tool.fetch_url("https://example.test/missing"));
    }

    @Test
    void boundsTimeEvenIfTheBrowserNeverClosesStdout() throws Exception {
        FetchUrlTool tool = withFakeMoli(Duration.ofMillis(300));
        assertEquals(
                "Error fetching URL: Moli rendering timed out",
                tool.fetch_url("https://example.test/slow"));
    }

    @Test
    void preservesInterruptionWhileWaitingForTheBrowser() throws Exception {
        FetchUrlTool tool = withFakeMoli(Duration.ofSeconds(10));
        Thread.currentThread().interrupt();
        try {
            assertEquals(
                    "Error fetching URL: interrupted", tool.fetch_url("https://example.test/slow"));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void rejectsInvalidInputsBeforeStartingTheBrowser(@TempDir Path dir) {
        FetchUrlTool tool =
                new FetchUrlTool(MoliRenderer.fromPath(dir.resolve("missing").toString()));
        for (String url :
                List.of("file:///secret", "data:text/html,test", "--help", "http:/missing-host")) {
            assertEquals(
                    "Error fetching URL: Moli requires an HTTP or HTTPS URL", tool.fetch_url(url));
        }
        assertEquals(
                "Error fetching URL: Cannot start Moli. Check CODING_MOLI_PATH",
                tool.fetch_url(URL));
        assertEquals(
                "Error fetching URL: CODING_MOLI_PATH must be an absolute path",
                new FetchUrlTool(MoliRenderer.fromPath("moli")).fetch_url(URL));
    }

    private static FetchUrlTool withFakeMoli(Duration timeout) throws URISyntaxException {
        String executable =
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", executable);
        Path classes =
                Path.of(FakeMoli.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return new FetchUrlTool(
                new MoliRenderer(
                        List.of(
                                java.toString(),
                                "-cp",
                                classes.toString(),
                                FakeMoli.class.getName()),
                        timeout));
    }

    /** Stand-in for the CLI so tests need neither an installed browser nor a public website. */
    public static class FakeMoli {
        public static void main(String[] args) throws Exception {
            System.err.println("diagnostic output");
            switch (args[args.length - 1]) {
                case "https://example.test/missing" -> {
                    System.out.print("partial output");
                    System.exit(22);
                }
                case "https://example.test/slow" -> Thread.sleep(30000);
                case "https://example.test/large" ->
                        System.out.write(new byte[8 * 1024 * 1024 + 1]);
                case "https://example.test/empty" -> {}
                default -> {
                    String expected =
                            "fetch --dump html --wait networkidle --strip-mode js,css --fail"
                                    + " --block-host-file-access --block-private-networks -- "
                                    + URL;
                    if (!List.of(args).equals(List.of(expected.split(" ")))) System.exit(2);
                    System.out.print(
                            "<p>Confirmed &amp; ready</p><p>" + "x".repeat(131072) + "</p>");
                }
            }
        }
    }
}
