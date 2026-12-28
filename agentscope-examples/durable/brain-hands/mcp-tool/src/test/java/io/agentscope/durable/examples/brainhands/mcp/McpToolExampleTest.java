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
package io.agentscope.durable.examples.brainhands.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.ExecutionMessages;
import io.agentscope.durable.ExecutionMessages.Kind;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import reactor.test.StepVerifier;

class McpToolExampleTest {
    @Test
    void validatesConfigurationAndItsExecutorContract() {
        var properties = new McpToolProperties();
        properties.setTimeout(Duration.ofSeconds(10));
        properties.validate();
        properties.validate();
        assertThat(McpContract.SERVICE_STATUS.target().required("tool").asText())
                .isEqualTo("get_service_status");
        properties.setEndpoint(" ");
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("RocketMQ");
        properties.setEndpoint("localhost:8081");
        properties.setTimeout(Duration.ZERO);
        assertThatThrownBy(properties::validate).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void springConfigurationBindsEndpoint() {
        var source =
                new MapConfigurationPropertySource(
                        Map.of("durable.mcp-tool.endpoint", "broker:8081"));
        var properties =
                new Binder(source)
                        .bind("durable.mcp-tool", Bindable.of(McpToolProperties.class))
                        .orElseThrow(() -> new AssertionError("Example properties did not bind"));
        assertThat(properties.getEndpoint()).isEqualTo("broker:8081");
    }

    @Test
    void applicationContextsImportOnlyTheirOwnRunnerWithoutStartingMq() {
        // ApplicationContextRunner does not invoke ApplicationRunner.run().
        new ApplicationContextRunner()
                .withUserConfiguration(McpBrainApplication.class)
                .run(
                        context -> {
                            assertThat(context)
                                    .hasSingleBean(McpBrainExample.class)
                                    .hasSingleBean(McpToolProperties.class)
                                    .doesNotHaveBean(McpHandsExample.class)
                                    .doesNotHaveBean(McpHandsApplication.class);
                            assertThat(context.getBean(McpBrainExample.class).dataDirectory())
                                    .isEqualTo(Path.of("durable-mcp-tool-data", "brain"));
                        });
        new ApplicationContextRunner()
                .withUserConfiguration(McpHandsApplication.class)
                .run(
                        context -> {
                            assertThat(context)
                                    .hasSingleBean(McpHandsExample.class)
                                    .hasSingleBean(McpToolProperties.class)
                                    .doesNotHaveBean(McpBrainExample.class)
                                    .doesNotHaveBean(McpBrainApplication.class);
                            assertThat(context.getBean(McpHandsExample.class).dataDirectory())
                                    .isEqualTo(Path.of("durable-mcp-tool-data", "hands"));
                        });
    }

    @Test
    void handsAuthorizesItsNamespaceAndBindingForEveryCommandKind() {
        var hands = new McpHandsExample(new McpToolProperties());
        for (var kind : Kind.values()) {
            hands.authorize(ExecutionMessages.command(kind, request("demo", "service_status")));
            assertThatThrownBy(
                            () ->
                                    hands.authorize(
                                            ExecutionMessages.command(
                                                    kind, request("other", "service_status"))))
                    .isInstanceOf(SecurityException.class);
            assertThatThrownBy(
                            () ->
                                    hands.authorize(
                                            ExecutionMessages.command(
                                                    kind, request("demo", "other"))))
                    .isInstanceOf(DurableException.class);
        }
    }

    @Test
    void handsRejectsAnUnboundCallEvenWhenTheNameMatches() {
        var hands = new McpHandsExample(new McpToolProperties());
        var valid = request("demo", "service_status");
        var unsigned =
                new ExecutionRequest(
                        valid.executionId(),
                        valid.thread(),
                        valid.turnId(),
                        new ToolCall(
                                "call",
                                "hands",
                                "service_status",
                                DurableJson.value(Map.of("service", "billing"))));
        assertThatThrownBy(() -> hands.authorize(ExecutionMessages.command(Kind.EXECUTE, unsigned)))
                .isInstanceOf(DurableException.class);
    }

    @Test
    void previousTurnOrDifferentToolSuccessCannotReplaceCurrentCall() {
        var model = McpBrainExample.offlineModel("current");
        for (var messages :
                List.of(
                        List.<Msg>of(),
                        result("old", "service_status", ToolResultState.SUCCESS),
                        result("current", "other", ToolResultState.SUCCESS))) {
            var response = model.stream(messages, List.of(), null).blockFirst();
            assertThat(response).isNotNull();
            assertThat(response.getContent()).hasSize(1);
            var call = (ToolUseBlock) response.getContent().get(0);
            assertThat(call.getId()).isEqualTo("status-current");
            assertThat(call.getName()).isEqualTo("service_status");
            assertThat(call.getInput()).isEqualTo(Map.of("service", "billing"));
        }
        var response =
                model.stream(
                                result("current", "service_status", ToolResultState.SUCCESS),
                                List.of(),
                                null)
                        .blockFirst();
        assertThat(response).isNotNull();
        assertThat(((TextBlock) response.getContent().get(0)).getText())
                .isEqualTo("billing: operational");
    }

    @ParameterizedTest
    @EnumSource(
            value = ToolResultState.class,
            names = {"ERROR", "INTERRUPTED", "DENIED", "RUNNING"})
    void oldSuccessCannotHideCurrentTurnFailure(ToolResultState state) {
        var messages =
                List.of(
                        result("old", "service_status", ToolResultState.SUCCESS).get(0),
                        result("current", "service_status", state).get(0));
        StepVerifier.create(
                        McpBrainExample.offlineModel("current").stream(messages, List.of(), null))
                .expectErrorMatches(
                        error ->
                                error instanceof IllegalStateException
                                        && error.getMessage().contains("did not return success"))
                .verify();
    }

    @Test
    void terminalObservationsWakeBrainOnlyForSettledTurns() {
        assertThat(McpBrainExample.terminalEvent("turn.succeeded")).isTrue();
        assertThat(McpBrainExample.terminalEvent("turn.failed")).isTrue();
        assertThat(McpBrainExample.terminalEvent("turn.cancelled")).isTrue();
        assertThat(McpBrainExample.terminalEvent("tool.result")).isFalse();
    }

    private static ExecutionRequest request(String namespace, String tool) {
        return new ExecutionRequest(
                "execution",
                new ThreadKey(new SessionKey(namespace, "session"), "main"),
                "turn",
                new ToolCall(
                        "call",
                        "hands",
                        tool,
                        DurableJson.value(Map.of("service", "billing")),
                        McpContract.SERVICE_STATUS.digest()));
    }

    private static List<Msg> result(String turnId, String tool, ToolResultState state) {
        var result =
                new ToolResultBlock(
                        "status-" + turnId,
                        tool,
                        List.of(TextBlock.builder().text("billing: operational").build()),
                        Map.of(),
                        state);
        return List.of(Msg.builder().role(MsgRole.TOOL).content(result).build());
    }
}
