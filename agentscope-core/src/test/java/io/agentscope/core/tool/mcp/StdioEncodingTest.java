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
package io.agentscope.core.tool.mcp;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.tool.mcp.McpClientBuilder.EncodingErrorHandler;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.MalformedInputException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Mono;

class StdioEncodingTest {
    private static final Duration LIMIT = Duration.ofSeconds(10);

    private static McpClientBuilder builder() {
        return McpClientBuilder.create("encoding")
                .stdioTransport(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        Server.class.getName())
                .timeout(LIMIT);
    }

    @ParameterizedTest
    @CsvSource({
        "false,,",
        "true,,",
        "false,STRICT,",
        "true,STRICT,",
        "false,IGNORE,AB",
        "true,IGNORE,AB",
        "false,REPLACE,A�B",
        "true,REPLACE,A�B"
    })
    void decodesServerOutput(boolean async, EncodingErrorHandler handler, String expected) {
        McpClientBuilder builder = builder();
        if (handler != null) {
            builder.encodingErrorHandler(handler);
        }
        try (McpClientWrapper client =
                async ? builder.buildAsync().block(LIMIT) : builder.buildSync()) {
            client.initialize().block(LIMIT);
            assertEquals("A中B", call(client, "split"));
            assertEquals("A\uFFFDB", call(client, "literal"));
            if (expected != null) {
                assertEquals(expected, call(client, "bad"));
                assertEquals("A中B", call(client, "split"));
                return;
            }
            Throwable error = assertThrows(RuntimeException.class, () -> call(client, "bad"));
            while (error.getCause() != null) {
                error = error.getCause();
            }
            assertInstanceOf(MalformedInputException.class, error);
        }
    }

    @Test
    void strictFailureReachesAllPendingCallsAndStopsServer() {
        try (McpClientWrapper client = builder().buildAsync().block(LIMIT)) {
            client.initialize().block(LIMIT);
            var process = ProcessHandle.of(Long.parseLong(call(client, "pid"))).orElseThrow();
            var failures =
                    Mono.zip(
                                    client.callTool("badPair", Map.of()).materialize(),
                                    client.callTool("badPair", Map.of()).materialize())
                            .block(LIMIT);
            assertNotNull(failures);
            assertInstanceOf(MalformedInputException.class, failures.getT1().getThrowable());
            assertInstanceOf(MalformedInputException.class, failures.getT2().getThrowable());
            assertFalse(process.isAlive());
        }
    }

    @Test
    void routesOutOfOrderRepliesAndClosesTheProcess() {
        ProcessHandle process;
        try (McpClientWrapper client = builder().buildAsync().block(LIMIT)) {
            client.initialize().block(LIMIT);
            process = ProcessHandle.of(Long.parseLong(call(client, "pid"))).orElseThrow();
            var replies =
                    Mono.zip(
                                    client.callTool("first", Map.of()),
                                    client.callTool("second", Map.of()))
                            .block(LIMIT);
            assertEquals("first", ((TextContent) replies.getT1().content().get(0)).text());
            assertEquals("second", ((TextContent) replies.getT2().content().get(0)).text());
            var cancelled = client.callTool("wait", Map.of()).subscribe();
            cancelled.dispose();
            assertEquals("A中B", call(client, "split"));
        }
        assertFalse(process.isAlive());
    }

    @Test
    void boundsEachMessageWithoutWaitingForANewline() throws IOException {
        var input = new BufferedReader(new StringReader("abc\r\ndef\n1234"));
        assertEquals("abc", Utf8StdioClientTransport.readLine(input, 3));
        assertEquals("def", Utf8StdioClientTransport.readLine(input, 3));
        assertThrows(IOException.class, () -> Utf8StdioClientTransport.readLine(input, 3));
    }

    private static String call(McpClientWrapper client, String name) {
        return ((TextContent) client.callTool(name, Map.of()).block(LIMIT).content().get(0)).text();
    }

    /** A real subprocess so malformed bytes reach the transport before JSON parsing. */
    public static class Server {
        public static void main(String[] args) throws Exception {
            var input = new BufferedReader(new InputStreamReader(System.in, UTF_8));
            var mapper = new ObjectMapper();
            String first = null;
            int badRequests = 0;
            for (String line; (line = input.readLine()) != null; ) {
                JsonNode request = mapper.readTree(line);
                if (!request.has("id")) {
                    continue;
                }
                String prefix = "{\"jsonrpc\":\"2.0\",\"id\":" + request.get("id") + ",\"result\":";
                switch (request.get("method").asText()) {
                    case "initialize" ->
                            write(
                                    prefix
                                            + "{\"protocolVersion\":"
                                            + request.at("/params/protocolVersion")
                                            + ",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"fixture\",\"version\":\"1\"}}}\n");
                    case "tools/list" -> write(prefix + "{\"tools\":[]}}\n");
                    case "tools/call" -> {
                        String name = request.at("/params/name").asText();
                        String start = prefix + "{\"content\":[{\"type\":\"text\",\"text\":\"";
                        String end = "\"}]}}\n";
                        if (name.equals("pid")) {
                            write(start + ProcessHandle.current().pid() + end);
                            continue;
                        }
                        if (name.equals("wait") || (name.equals("badPair") && ++badRequests < 2)) {
                            continue;
                        }
                        if (name.equals("first") || name.equals("second")) {
                            if (first == null) {
                                first = start + name + end;
                            } else {
                                write(start + name + end + first);
                            }
                            continue;
                        }
                        write(start + "A");
                        switch (name) {
                            case "bad", "badPair" -> System.out.write(0xff);
                            case "literal" -> write("\ufffd");
                            case "split" -> {
                                for (byte b : "中".getBytes(UTF_8)) {
                                    System.out.write(b);
                                    System.out.flush();
                                }
                            }
                        }
                        write("B" + end);
                    }
                }
            }
        }

        private static void write(String value) {
            System.out.writeBytes(value.getBytes(UTF_8));
            System.out.flush();
        }
    }
}
