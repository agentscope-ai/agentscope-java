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
package io.agentscope.durable.agentscope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.TransactionalModelExecutionStore;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.Wakeups;
import io.agentscope.durable.store.ObjectModelOutputStore;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Flux;

class DurableModelOptionsTest {
    @TempDir Path directory;

    @ParameterizedTest(name = "harness={0}, queued={1}, config={2}")
    @CsvSource({
        "false,true,none", "false,true,timeout", "false,true,defaults",
        "false,false,none", "false,false,timeout", "false,false,defaults",
        "true,true,none", "true,true,timeout", "true,true,defaults",
        "true,false,none", "true,false,timeout", "true,false,defaults"
    })
    void ordinaryTextRequestAcceptsCommonModelExecutionConfiguration(
            boolean harness, boolean queued, String config) {
        var key = new SessionKey("test", "conversation");
        var thread = new ThreadKey(key, "main");
        var model = new RecordingModel();
        var options =
                switch (config) {
                    case "timeout" ->
                            ExecutionConfig.builder().timeout(Duration.ofSeconds(30)).build();
                    case "defaults" -> ExecutionConfig.MODEL_DEFAULTS;
                    default -> null;
                };
        try (var records = JdbcRecordStore.sqlite(directory.resolve("db.sqlite"))) {
            var objects = new RecordObjectStore(records);
            var ledger =
                    new TransactionalModelExecutionStore(
                            records, new ObjectModelOutputStore(objects), Wakeups.none());
            var adapter =
                    harness
                            ? AgentScopeAdapter.forHarness(
                                    binding ->
                                            HarnessAgent.builder()
                                                    .name("configured-agent")
                                                    .model(model)
                                                    .modelExecutionConfig(options)
                                                    .generateOptions(
                                                            GenerateOptions.builder()
                                                                    .temperature(0.3)
                                                                    .maxTokens(128)
                                                                    .build())
                                                    .workspace(directory.resolve("workspace"))
                                                    .abstractFilesystem(
                                                            new RemoteFilesystem(
                                                                    binding.workspace(),
                                                                    List.of("workspace"))),
                                    Map.of())
                            : AgentScopeAdapter.forReAct(
                                    binding ->
                                            ReActAgent.builder()
                                                    .name("configured-agent")
                                                    .model(model)
                                                    .modelExecutionConfig(options)
                                                    .generateOptions(
                                                            GenerateOptions.builder()
                                                                    .temperature(0.3)
                                                                    .maxTokens(128)
                                                                    .build()),
                                    Map.of());
            if (queued) adapter = adapter.withModelExecutions(ledger, "models");
            try (var backend = new TransactionalSessionBackend(records, objects);
                    var runtime =
                            DurableRuntime.builder()
                                    .backend(backend)
                                    .harness("agent", "v1", adapter)
                                    .releaseDelay(Duration.ZERO)
                                    .onError((session, error) -> {})
                                    .build();
                    var worker =
                            new ModelWorker(ledger, "models", ModelExecutor.using(name -> model))) {
                var turn = runtime.createSession(key, "agent").submit("question", "Say hello.");
                for (int i = 0; i < 4 && !turn.status().status().terminal(); i++) {
                    runtime.tick(thread);
                    if (queued) worker.tick();
                }
                assertEquals(
                        TurnStatus.SUCCEEDED,
                        turn.status().status(),
                        () ->
                                "A normal configured request must finish; failure="
                                        + runtime.lastFailure(thread));
                assertEquals(1, model.inputs.size());
                assertNull(runtime.lastFailure(thread));
                var received = model.options.get(0);
                assertEquals(0.3, received.getTemperature());
                assertEquals(128, received.getMaxTokens());
                if (queued) {
                    assertNull(received.getExecutionConfig(), "Worker owns its execution policy");
                } else if (options != null) {
                    assertEquals(options.getTimeout(), received.getExecutionConfig().getTimeout());
                    assertSame(options.getRetryOn(), received.getExecutionConfig().getRetryOn());
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,timeout", "false,defaults", "true,timeout", "true,defaults"})
    void standaloneAgentsAcceptTheSameTimeoutConfiguration(boolean harness, String config) {
        var model = new RecordingModel();
        var options =
                "defaults".equals(config)
                        ? ExecutionConfig.MODEL_DEFAULTS
                        : ExecutionConfig.builder().timeout(Duration.ofSeconds(30)).build();
        var context = RuntimeContext.builder().userId("test").sessionId("native").build();
        if (harness) {
            try (var agent =
                    HarnessAgent.builder()
                            .name("native-agent")
                            .model(model)
                            .modelExecutionConfig(options)
                            .workspace(directory)
                            .abstractFilesystem(new LocalFilesystem(directory))
                            .build()) {
                assertEquals(
                        "done",
                        agent.call("Say hello.", context)
                                .block(Duration.ofSeconds(10))
                                .getTextContent());
            }
        } else {
            try (var agent =
                    ReActAgent.builder()
                            .name("native-agent")
                            .model(model)
                            .modelExecutionConfig(options)
                            .build()) {
                assertEquals(
                        "done",
                        agent.call("Say hello.", context)
                                .block(Duration.ofSeconds(10))
                                .getTextContent());
            }
        }
        assertEquals(1, model.inputs.size());
    }

    @Test
    void backgroundRuntimeCompletesAConfiguredRequestWithoutRecovery() throws Exception {
        var key = new SessionKey("test", "background");
        var thread = new ThreadKey(key, "main");
        var model = new RecordingModel();
        try (var records = JdbcRecordStore.sqlite(directory.resolve("background.sqlite"))) {
            var objects = new RecordObjectStore(records);
            var adapter =
                    AgentScopeAdapter.forReAct(
                            binding ->
                                    ReActAgent.builder()
                                            .name("background-agent")
                                            .model(model)
                                            .modelExecutionConfig(
                                                    ExecutionConfig.builder()
                                                            .timeout(Duration.ofSeconds(30))
                                                            .build()),
                            Map.of());
            try (var backend = new TransactionalSessionBackend(records, objects);
                    var runtime =
                            DurableRuntime.builder()
                                    .backend(backend)
                                    .harness("agent", "v1", adapter)
                                    .onError((session, error) -> {})
                                    .build()) {
                var turn = runtime.createSession(key, "agent").submit("question", "Say hello.");
                runtime.start();
                var result =
                        turn.await(Duration.ofSeconds(25))
                                .toCompletableFuture()
                                .get(30, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(
                        TurnStatus.SUCCEEDED,
                        result.status(),
                        "A valid timeout configuration must reach the model");
                assertEquals(1, model.inputs.size());
                assertNull(result.recovery());
                assertNull(runtime.lastFailure(thread));
            }
        }
    }

    private static final class RecordingModel implements Model {
        final List<List<Msg>> inputs = new ArrayList<>();
        final List<GenerateOptions> options = new ArrayList<>();

        @Override
        public String getModelName() {
            return "fixture";
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions generation) {
            inputs.add(List.copyOf(messages));
            options.add(generation);
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("done").build()))
                            .finishReason("stop")
                            .build());
        }
    }
}
