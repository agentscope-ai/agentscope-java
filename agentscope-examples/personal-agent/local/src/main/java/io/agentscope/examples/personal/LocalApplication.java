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
package io.agentscope.examples.personal;

import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import io.agentscope.core.tool.Tool;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.agentscope.AgentScopeAdapter;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import io.agentscope.extensions.durable.webflux.DurableWebFlux;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** One loopback host owns the Durable database for one workspace. */
@SpringBootApplication
public class LocalApplication {
    private static final Path HOME = Path.of("").toAbsolutePath();
    private static final Path WORKSPACE = Path.of(System.getenv("AGENTSCOPE_LOCAL_WORKSPACE"));
    private static final String MODEL = System.getenv("AGENTSCOPE_LOCAL_MODEL");
    private static final String TOKEN = UUID.randomUUID().toString();
    private static final String INSTANCE = UUID.randomUUID().toString();
    private static final CountDownLatch STOP = new CountDownLatch(1);

    public static void main(String[] args) throws Exception {
        try (var file =
                        FileChannel.open(
                                HOME.resolve("host.lock"),
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE);
                var lock = file.tryLock()) {
            if (lock == null) return;
            var modelFile = HOME.resolve("model");
            if (Files.exists(modelFile) && !MODEL.equals(Files.readString(modelFile))) {
                throw new IllegalArgumentException("Workspace model does not match saved sessions");
            }
            var descriptor = HOME.resolve("host.json");
            Files.deleteIfExists(descriptor);
            try (var context =
                    SpringApplication.run(
                            LocalApplication.class,
                            "--server.address=127.0.0.1",
                            "--server.port=0",
                            "--logging.level.root=WARN",
                            "--spring.config.location=optional:classpath:/application.properties",
                            "--spring.lifecycle.timeout-per-shutdown-phase=3s")) {
                if (!Files.exists(modelFile))
                    Files.writeString(modelFile, MODEL, StandardOpenOption.CREATE_NEW);
                var info =
                        Map.of(
                                "pid",
                                ProcessHandle.current().pid(),
                                "port",
                                context.getEnvironment()
                                        .getRequiredProperty("local.server.port", Integer.class),
                                "instance",
                                INSTANCE,
                                "token",
                                TOKEN,
                                "model",
                                MODEL,
                                "version",
                                1);
                var tmp = Files.createTempFile(HOME, "host-", ".tmp");
                Files.writeString(tmp, DurableJson.value(info).toString());
                Files.move(tmp, descriptor, StandardCopyOption.ATOMIC_MOVE);
                STOP.await();
            } finally {
                Files.deleteIfExists(descriptor);
            }
        }
    }

    @Bean
    WebFilter authenticate() {
        return (exchange, chain) -> {
            var request = exchange.getRequest();
            if (request.getPath().value().equals("/health")
                    || ("Bearer " + TOKEN).equals(request.getHeaders().getFirst("Authorization"))) {
                return chain.filter(exchange);
            }
            exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return exchange.getResponse().setComplete();
        };
    }

    @Bean(destroyMethod = "close")
    LocalTriggers triggers(DurableRuntime runtime, PersonalWorkspace workspace) throws IOException {
        return new LocalTriggers(HOME, runtime, workspace);
    }

    @Bean
    RouterFunction<ServerResponse> routes(
            DurableWebFlux web,
            DurableRuntime runtime,
            PersonalWorkspace workspace,
            LocalTriggers triggers) {
        return route().GET("/health", req -> ServerResponse.ok().bodyValue(INSTANCE))
                .POST(
                        "/resources",
                        req ->
                                req.bodyToMono(PersonalWorkspace.Request.class)
                                        .flatMap(body -> resource(() -> workspace.handle(body))))
                .POST(
                        "/triggers",
                        req ->
                                req.bodyToMono(LocalTriggers.Request.class)
                                        .flatMap(body -> resource(() -> triggers.handle(body))))
                .POST(
                        "/stop",
                        req -> {
                            STOP.countDown();
                            return ServerResponse.accepted().build();
                        })
                .build()
                .and(
                        web.publicApi(
                                "/api",
                                "/events",
                                runtime,
                                (request, operation, namespace, session) -> {
                                    if (!"personal".equals(namespace))
                                        throw new SecurityException();
                                }));
    }

    private static Mono<ServerResponse> resource(Callable<Object> operation) {
        return Mono.fromCallable(operation)
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(result -> ServerResponse.ok().bodyValue(result))
                .onErrorResume(
                        IllegalArgumentException.class,
                        e -> resourceError(HttpStatus.BAD_REQUEST, e.getMessage()))
                .onErrorResume(
                        SecurityException.class,
                        e -> resourceError(HttpStatus.FORBIDDEN, "Path outside workspace"))
                .onErrorResume(
                        Exception.class,
                        e ->
                                resourceError(
                                        HttpStatus.INTERNAL_SERVER_ERROR,
                                        "Local resource unavailable. Check the workspace and server"
                                                + " configuration."));
    }

    private static Mono<ServerResponse> resourceError(HttpStatus status, String message) {
        return ServerResponse.status(status)
                .bodyValue(Map.of("message", message == null ? "Invalid request" : message));
    }

    @Bean(destroyMethod = "close")
    SessionBackend backend() throws IOException {
        return LocalBackend.open(HOME.resolve("state"));
    }

    @Bean
    PersonalWorkspace personalWorkspace() throws IOException {
        return new PersonalWorkspace(HOME, WORKSPACE, LocalProfile.current().build(MODEL));
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    DurableRuntime runtime(SessionBackend backend, PersonalWorkspace workspace) {
        var adapter = AgentScopeAdapter.forHarness(workspace.definition("personal-v1:" + MODEL));
        return DurableRuntime.builder()
                .backend(backend)
                .harness(adapter)
                .pollInterval(Duration.ofMillis(100))
                .build();
    }

    public static final class WorkspaceTools {
        @Tool(name = "workspace_name", description = "Return the name of this workspace")
        public String name() {
            return WORKSPACE.getFileName() == null
                    ? WORKSPACE.toString()
                    : WORKSPACE.getFileName().toString();
        }
    }
}
