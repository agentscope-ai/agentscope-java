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

import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.modern.McpStdio;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.CodingErrorAction;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/** The SDK's StdioClientTransport decodes stdout before its first customization hook. */
final class Utf8StdioClientTransport implements McpClientTransport {
    private final ServerParameters params;
    private final McpJsonMapper mapper;
    private final CodingErrorAction action;
    private final Duration timeout;
    private final Sinks.One<Process> ready = Sinks.one();
    private final Map<Object, Sinks.Empty<Void>> pending = new ConcurrentHashMap<>();
    private volatile Throwable failure;
    private Process process;

    Utf8StdioClientTransport(
            ServerParameters params,
            McpJsonMapper mapper,
            CodingErrorAction action,
            Duration timeout) {
        this.params = params;
        this.mapper = mapper;
        this.action = action;
        this.timeout = timeout;
    }

    @Override
    public Mono<Void> connect(Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler) {
        return Mono.fromCallable(() -> start(handler))
                .subscribeOn(Schedulers.boundedElastic())
                .doOnError(ready::tryEmitError)
                .then();
    }

    private synchronized Process start(Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler)
            throws IOException {
        if (failure != null || process != null) {
            throw new IllegalStateException(
                    "STDIO transport is closed or already connected", failure);
        }
        var command = new ArrayList<String>();
        command.add(params.getCommand());
        command.addAll(params.getArgs());
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().putAll(params.getEnv());
        process = builder.start();
        // A long-lived blocking read must not occupy the shared boundedElastic pool.
        var reader = new Thread(() -> readMessages(handler), "mcp-stdio-" + process.pid());
        reader.setDaemon(true);
        reader.start();
        ready.tryEmitValue(process);
        return process;
    }

    private void readMessages(Function<Mono<JSONRPCMessage>, Mono<JSONRPCMessage>> handler) {
        var decoder = UTF_8.newDecoder().onMalformedInput(action).onUnmappableCharacter(action);
        try (var input =
                new BufferedReader(new InputStreamReader(process.getInputStream(), decoder))) {
            while (failure == null) {
                String line = readLine(input, McpStdio.DEFAULT_INPUT_MAX_SIZE);
                JSONRPCMessage message = McpSchema.deserializeJsonRpcMessage(mapper, line);
                if (message instanceof JSONRPCResponse response && response.id() != null) {
                    Sinks.Empty<Void> exchange = pending.remove(response.id());
                    if (exchange != null) {
                        exchange.tryEmitEmpty();
                    }
                }
                handler.apply(Mono.just(message)).subscribe(ignored -> {}, this::terminate);
            }
        } catch (Exception e) {
            terminate(e);
        }
    }

    // The SDK's public McpStdio.readLine silently drops oversized frames. Fail immediately
    // instead, like the legacy transport, even if the peer never sends a newline.
    static String readLine(BufferedReader input, int limit) throws IOException {
        var line = new StringBuilder();
        for (int c; (c = input.read()) != -1; ) {
            if (c == '\n' || c == '\r') {
                if (!line.isEmpty()) {
                    return line.toString();
                }
            } else if (line.length() == limit) {
                throw new IOException("STDIO message exceeds " + limit + " characters");
            } else {
                line.append((char) c);
            }
        }
        if (line.isEmpty()) {
            throw new EOFException("MCP server closed stdout");
        }
        return line.toString();
    }

    @Override
    public Mono<Void> sendMessage(JSONRPCMessage message) {
        return ready.asMono()
                .publishOn(Schedulers.boundedElastic())
                .flatMap(peer -> send(peer, message));
    }

    private Mono<Void> send(Process peer, JSONRPCMessage message) {
        Mono<Void> write = Mono.fromCallable(() -> writeFrame(peer, message)).then();
        if (!(message instanceof JSONRPCRequest request)) {
            return failure == null ? write : Mono.error(failure);
        }

        // McpClientSession subscribes to sendMessage separately. Its exception handler
        // ignores decoder errors, so keep this error path open until the matching response.
        Sinks.Empty<Void> exchange = Sinks.empty();
        pending.put(request.id(), exchange);
        if (failure != null) {
            pending.remove(request.id());
            return Mono.error(failure);
        }
        return write.then(exchange.asMono())
                .timeout(timeout)
                .doFinally(signal -> pending.remove(request.id(), exchange));
    }

    private boolean writeFrame(Process peer, JSONRPCMessage message) throws IOException {
        byte[] frame = (mapper.writeValueAsString(message) + "\n").getBytes(UTF_8);
        OutputStream output = peer.getOutputStream();
        synchronized (output) {
            output.write(frame);
            output.flush();
        }
        return true;
    }

    private void terminate(Throwable cause) {
        synchronized (this) {
            if (failure != null) {
                return;
            }
            failure = cause;
            stopProcess();
        }
        // Deliver errors outside the lifecycle lock: a subscriber may close the client.
        ready.tryEmitError(cause);
        pending.values().forEach(exchange -> exchange.tryEmitError(cause));
        pending.clear();
    }

    private void stopProcess() {
        if (process != null) {
            process.destroy();
            try {
                if (!process.waitFor(1, TimeUnit.SECONDS)) {
                    process.destroyForcibly().waitFor(1, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public Mono<Void> closeGracefully() {
        return Mono.<Void>fromRunnable(() -> terminate(new EOFException("STDIO transport closed")))
                .subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) {
        return mapper.convertValue(data, typeRef);
    }
}
