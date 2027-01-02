/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.examples.documentation2.streaming;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.AgentRun;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * StreamingWebExample - Spring Boot + SSE streaming agent responses.
 *
 * <p>A shared builder holds application configuration. Each subscription builds its own agent
 * and closes it when the stream completes, fails, or is cancelled. The shared state store keeps
 * conversation history between requests. Applications must sequence requests for the same session.
 *
 * <p>Usage:
 * <pre>
 *   export DASHSCOPE_API_KEY=your_key
 *   mvn spring-boot:run -pl agentscope-examples/documentation \
 *       -Dspring-boot.run.mainClass=io.agentscope.examples.documentation2.streaming.StreamingWebExample
 *
 *   curl -N "http://localhost:8080/chat?message=Hello"
 *   curl -N "http://localhost:8080/chat?message=What+is+AI?&amp;sessionId=my-session"
 *
 *   # To stop one stream, send the same private token from the same shell while it runs.
 *   token=$(uuidgen)
 *   curl -N -H "X-Cancel-Token: $token" "http://localhost:8080/chat?message=Tell+a+story" &amp;
 *   # Once streaming starts:
 *   curl -i -X DELETE -H "X-Cancel-Token: $token" http://localhost:8080/chat
 * </pre>
 */
@SpringBootApplication
public class StreamingWebExample {

    /**
     * Starts the Spring Boot application.
     *
     * @param args command-line arguments
     */
    public static void main(String[] args) {
        SpringApplication.run(StreamingWebExample.class, args);
    }

    /** REST controller providing the streaming chat and health endpoints. */
    @RestController
    public static class ChatController implements InitializingBean {

        private final ConcurrentHashMap<UUID, AgentRun<AgentEvent>> activeRuns =
                new ConcurrentHashMap<>();
        private ReActAgent.Builder agentBuilder;

        @Override
        public void afterPropertiesSet() {
            String apiKey = System.getenv("DASHSCOPE_API_KEY");
            if (apiKey == null || apiKey.isEmpty()) {
                throw new IllegalStateException(
                        "DASHSCOPE_API_KEY environment variable is required");
            }

            Path sessionPath =
                    Paths.get(
                            System.getProperty("user.home"),
                            ".agentscope",
                            "examples",
                            "web-sessions");

            agentBuilder =
                    ReActAgent.builder()
                            .name("WebAgent")
                            .model(
                                    DashScopeChatModel.builder()
                                            .apiKey(apiKey)
                                            .modelName("qwen-plus")
                                            .stream(true)
                                            .build())
                            .stateStore(new JsonFileAgentStateStore(sessionPath));

            System.out.println("\n=== StreamingWeb Example Started ===");
            System.out.println("Server running at: http://localhost:8080");
            System.out.println("\nTry:");
            System.out.println("  curl -N \"http://localhost:8080/chat?message=Hello\"");
            System.out.println(
                    "  curl -N"
                        + " \"http://localhost:8080/chat?message=What+is+AI&sessionId=my-session\"");
            System.out.println("\nPress Ctrl+C to stop.\n");
        }

        /**
         * Chat endpoint that streams agent responses via SSE.
         *
         * @param message   user message
         * @param sessionId session identifier (defaults to {@code "default"})
         * @param token optional private random UUID, fresh for each cancellable request
         * @return flux of incremental text chunks
         */
        @GetMapping(path = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        public Flux<String> chat(
                @RequestParam("message") String message,
                @RequestParam(name = "sessionId", defaultValue = "default") String sessionId,
                @RequestHeader(name = "X-Cancel-Token", required = false) UUID token) {

            // This demo uses anonymous sessions. In production, derive userId from authentication
            // and verify that the caller can access sessionId before starting the stream.
            RuntimeContext ctx = RuntimeContext.builder().sessionId(sessionId).build();

            return Flux.using(
                            agentBuilder::build,
                            agent ->
                                    stream(
                                            agent.prepareRun(
                                                    List.of(new UserMessage(message)), ctx),
                                            token),
                            ReActAgent::close)
                    .subscribeOn(Schedulers.boundedElastic())
                    .ofType(TextBlockDeltaEvent.class)
                    .map(TextBlockDeltaEvent::getDelta);
        }

        // Called by Flux.using once per subscription. A second request must not replace a live run.
        private Flux<AgentEvent> stream(AgentRun<AgentEvent> run, UUID token) {
            if (token == null) {
                return run.stream();
            }
            if (activeRuns.putIfAbsent(token, run) != null) {
                return Flux.error(new ResponseStatusException(HttpStatus.CONFLICT));
            }
            return run.stream()
                    .onErrorComplete(
                            error ->
                                    error instanceof CancellationException
                                            && run.status() == AgentRun.Status.CANCELLED)
                    .doFinally(signal -> activeRuns.remove(token, run));
        }

        /**
         * Stops one SSE stream without waiting for a cooperative interruption checkpoint.
         * In production, bind each token to its authenticated owner and check access here.
         *
         * @param token the private token supplied to the chat request
         * @return completion after cancellation, or HTTP 404 if the run is no longer active
         */
        @DeleteMapping("/chat")
        @ResponseStatus(HttpStatus.NO_CONTENT)
        public Mono<Void> stop(@RequestHeader("X-Cancel-Token") UUID token) {
            return Mono.<Void>fromRunnable(
                            () -> {
                                AgentRun<AgentEvent> run = activeRuns.get(token);
                                if (run == null || !run.cancel()) {
                                    throw new ResponseStatusException(HttpStatus.NOT_FOUND);
                                }
                            })
                    .subscribeOn(Schedulers.boundedElastic());
        }

        /**
         * Health check endpoint.
         *
         * @return {@code "OK"}
         */
        @GetMapping("/health")
        public String health() {
            return "OK";
        }
    }
}
