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
package io.agentscope.core.agent;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BinaryNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolErrorMetadata;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.CheckPermissionInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.MiddlewareBase.ExtensionPoint;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Integration and unit tests for the {@link ExtensionPoint#ON_CHECK_PERMISSION} middleware
 * extension point.
 */
class ReActAgentOnCheckPermissionTest {

    private static final class ScriptedModel extends ChatModelBase {
        private final List<Supplier<Flux<ChatResponse>>> scripts;
        private int idx;

        ScriptedModel(List<Supplier<Flux<ChatResponse>>> scripts) {
            this.scripts = scripts;
        }

        @Override
        public String getModelName() {
            return "scripted";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            int i = idx++;
            if (i >= scripts.size()) {
                return Flux.just(textResponse("done"));
            }
            return scripts.get(i).get();
        }
    }

    private static final class ConfigurableToolBase extends ToolBase {
        private final Function<Map<String, Object>, Mono<PermissionDecision>> permissionFn;
        private final AtomicInteger permissionChecks = new AtomicInteger();
        private final AtomicInteger executions = new AtomicInteger();
        private final AtomicReference<Map<String, Object>> lastCheckedInput =
                new AtomicReference<>();
        private final AtomicReference<ToolCallParam> lastCallParam = new AtomicReference<>();

        ConfigurableToolBase(
                String name, Function<Map<String, Object>, Mono<PermissionDecision>> permissionFn) {
            super(
                    ToolBase.builder()
                            .name(name)
                            .description(name)
                            .inputSchema(
                                    Map.of(
                                            "type",
                                            "object",
                                            "properties",
                                            Map.of("value", Map.of("type", "string")))));
            this.permissionFn = permissionFn;
        }

        int permissionChecks() {
            return permissionChecks.get();
        }

        int executions() {
            return executions.get();
        }

        Map<String, Object> lastCheckedInput() {
            return lastCheckedInput.get();
        }

        ToolCallParam lastCallParam() {
            return lastCallParam.get();
        }

        @Override
        public Mono<PermissionDecision> checkPermissions(
                Map<String, Object> toolInput, PermissionContextState context) {
            permissionChecks.incrementAndGet();
            lastCheckedInput.set(toolInput);
            return permissionFn.apply(toolInput);
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            executions.incrementAndGet();
            lastCallParam.set(param);
            return Mono.just(ToolResultBlock.text("executed:" + getName()));
        }
    }

    /** Direct {@link AgentTool} implementation (like ShellCommandTool / SubAgentTool). */
    private static final class DirectAgentTool implements AgentTool {
        private final String name;
        private final AtomicInteger executions = new AtomicInteger();

        DirectAgentTool(String name) {
            this.name = name;
        }

        int executions() {
            return executions.get();
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public String getDescription() {
            return "Direct AgentTool " + name;
        }

        @Override
        public Map<String, Object> getParameters() {
            return Map.of("type", "object", "properties", Map.of());
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            executions.incrementAndGet();
            return Mono.just(ToolResultBlock.text("direct:" + name));
        }
    }

    private static ChatResponse textResponse(String text) {
        return ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(text).build()))
                .build();
    }

    private static ChatResponse toolUseResponse(String id, String name, Map<String, Object> input) {
        return toolUseResponse(
                List.of(ToolUseBlock.builder().id(id).name(name).input(input).build()));
    }

    private static ChatResponse toolUseResponse(List<ToolUseBlock> calls) {
        return ChatResponse.builder().content(new ArrayList<>(calls)).build();
    }

    private static Msg userMsg(String text) {
        return Msg.builder()
                .name("user")
                .role(MsgRole.USER)
                .content(TextBlock.builder().text(text).build())
                .build();
    }

    private static Msg confirmMsg(
            boolean confirmed, ToolUseBlock toolCall, List<PermissionRule> rules) {
        return confirmMsg(confirmed, toolCall, rules, null);
    }

    private static Msg confirmMsg(
            boolean confirmed, ToolUseBlock toolCall, List<PermissionRule> rules, String reason) {
        ConfirmResult cr = new ConfirmResult(confirmed, toolCall, rules, reason);
        return Msg.builder()
                .name("user")
                .role(MsgRole.USER)
                .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, List.of(cr)))
                .build();
    }

    private static String toolResultText(ToolResultBlock block) {
        return block.getOutput().stream()
                .filter(TextBlock.class::isInstance)
                .map(b -> ((TextBlock) b).getText())
                .reduce("", String::concat);
    }

    @Test
    void activePointsDeclarationInferenceAndOptOutAreRespected() {
        List<String> log = new ArrayList<>();
        ConfigurableToolBase tool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);

        MiddlewareBase explicit =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        log.add("explicit");
                        return next.apply(input);
                    }
                };

        MiddlewareBase inferred =
                new MiddlewareBase() {
                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        log.add("inferred");
                        return next.apply(input);
                    }
                };

        MiddlewareBase optedOut =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_ACTING);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        log.add("optedOut");
                        return next.apply(input);
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1",
                                                                        "deploy",
                                                                        Map.of("value", "a"))),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(toolkit)
                        .middlewares(List.of(explicit, inferred, optedOut))
                        .build();

        agent.call(List.of(userMsg("go"))).block();

        assertEquals(List.of("explicit", "inferred"), log);
        assertEquals(1, tool.executions());
        assertEquals(
                List.of(explicit, inferred),
                agent.middlewaresAt(ExtensionPoint.ON_CHECK_PERMISSION));
    }

    @Test
    void onionOrderRespectsMiddlewareOrderDescendingAndRegistrationTies() {
        List<String> log = new ArrayList<>();
        ConfigurableToolBase tool =
                new ConfigurableToolBase(
                        "deploy",
                        in -> {
                            log.add("core");
                            return Mono.just(PermissionDecision.allow("ok"));
                        });
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);

        MiddlewareBase lowOrder =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public int order() {
                        return 1;
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        log.add("low_pre");
                        return next.apply(input).doOnNext(d -> log.add("low_post"));
                    }
                };

        MiddlewareBase highOrderFirst =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public int order() {
                        return 10;
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        log.add("high1_pre");
                        return next.apply(input).doOnNext(d -> log.add("high1_post"));
                    }
                };

        MiddlewareBase highOrderSecond =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public int order() {
                        return 10;
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        log.add("high2_pre");
                        return next.apply(input).doOnNext(d -> log.add("high2_post"));
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1", "deploy", Map.of())),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(toolkit)
                        .middlewares(List.of(lowOrder, highOrderFirst, highOrderSecond))
                        .build();

        agent.call(List.of(userMsg("go"))).block();

        assertEquals(
                List.of(
                        "high1_pre",
                        "high2_pre",
                        "low_pre",
                        "core",
                        "low_post",
                        "high2_post",
                        "high1_post"),
                log);
    }

    @Test
    void observesAllEngineDecisionsAndLightweightDecisions() {
        List<PermissionBehavior> observed = new ArrayList<>();
        MiddlewareBase observer =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        return next.apply(input).doOnNext(d -> observed.add(d.getBehavior()));
                    }
                };

        // 1. PermissionEngine path: ALLOW, ASK, DENY via rules
        for (PermissionBehavior behavior :
                List.of(
                        PermissionBehavior.ALLOW,
                        PermissionBehavior.ASK,
                        PermissionBehavior.DENY)) {
            ConfigurableToolBase tool =
                    new ConfigurableToolBase(
                            "deploy", in -> Mono.just(PermissionDecision.passthrough("defer")));
            Toolkit toolkit = new Toolkit();
            toolkit.registerAgentTool(tool);

            PermissionRule rule = new PermissionRule("deploy", null, behavior, "test");
            PermissionContextState.Builder permBuilder = PermissionContextState.builder();
            switch (behavior) {
                case ALLOW -> permBuilder.addAllowRule("deploy", rule);
                case ASK -> permBuilder.addAskRule("deploy", rule);
                case DENY -> permBuilder.addDenyRule("deploy", rule);
                default -> {}
            }

            ReActAgent agent =
                    ReActAgent.builder()
                            .name("asst")
                            .model(
                                    new ScriptedModel(
                                            List.of(
                                                    () ->
                                                            Flux.just(
                                                                    toolUseResponse(
                                                                            "tc1", "deploy",
                                                                            Map.of())),
                                                    () -> Flux.just(textResponse("done")))))
                            .toolkit(toolkit)
                            .permissionContext(permBuilder.build())
                            .middleware(observer)
                            .build();

            agent.call(List.of(userMsg("go"))).block();
        }
        assertEquals(
                List.of(PermissionBehavior.ALLOW, PermissionBehavior.ASK, PermissionBehavior.DENY),
                observed);

        // 2. Lightweight path: PASSTHROUGH normalizes to ALLOW
        observed.clear();
        ConfigurableToolBase lightTool =
                new ConfigurableToolBase(
                        "deploy", in -> Mono.just(PermissionDecision.passthrough("light")));
        Toolkit lightToolkit = new Toolkit();
        lightToolkit.registerAgentTool(lightTool);
        ReActAgent lightAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1", "deploy", Map.of())),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(lightToolkit)
                        .middleware(observer)
                        .build();

        lightAgent.call(List.of(userMsg("go"))).block();
        assertEquals(List.of(PermissionBehavior.ALLOW), observed);
        assertEquals(1, lightTool.executions());
    }

    @Test
    void postProcessingCanReplaceAllowWithDenyAndPropagateMessage() {
        ConfigurableToolBase tool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);

        MiddlewareBase policy =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        return next.apply(input)
                                .map(
                                        decision -> {
                                            assertEquals(
                                                    PermissionBehavior.ALLOW,
                                                    decision.getBehavior());
                                            return PermissionDecision.deny(
                                                    "denied by application policy");
                                        });
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1", "deploy", Map.of())),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(toolkit)
                        .middleware(policy)
                        .build();

        List<AgentEvent> events = agent.streamEvents(List.of(userMsg("go"))).collectList().block();
        assertNotNull(events);
        assertEquals(1, tool.permissionChecks());
        assertEquals(0, tool.executions());

        ToolResultTextDeltaEvent delta =
                events.stream()
                        .filter(ToolResultTextDeltaEvent.class::isInstance)
                        .map(ToolResultTextDeltaEvent.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertEquals("denied by application policy", delta.getDelta());

        ToolResultEndEvent end =
                events.stream()
                        .filter(ToolResultEndEvent.class::isInstance)
                        .map(ToolResultEndEvent.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.DENIED, end.getState());

        ToolResultBlock recorded =
                agent.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.DENIED, recorded.getState());
        assertEquals("denied by application policy", toolResultText(recorded));
    }

    @Test
    void postProcessingCanOverrideAskToAllowFromRuntimeContext() {
        ConfigurableToolBase tool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.ask("ask?")));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);

        MiddlewareBase adminOverride =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        return next.apply(input)
                                .map(
                                        decision -> {
                                            if (decision.getBehavior() == PermissionBehavior.ASK
                                                    && "admin".equals(ctx.getUserId())) {
                                                return PermissionDecision.allow("admin override");
                                            }
                                            return decision;
                                        });
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1", "deploy", Map.of())),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(toolkit)
                        .middleware(adminOverride)
                        .build();

        RuntimeContext adminCtx = RuntimeContext.builder().userId("admin").sessionId("s1").build();
        Msg result = agent.call(List.of(userMsg("go")), adminCtx).block();
        assertNotNull(result);
        assertEquals(GenerateReason.MODEL_STOP, result.getGenerateReason());
        assertEquals(1, tool.permissionChecks());
        assertEquals(1, tool.executions());
    }

    @Test
    void shortCircuitSkipsBuiltInEngineAndToolCheckPermissions() {
        ConfigurableToolBase tool =
                new ConfigurableToolBase(
                        "deploy",
                        in -> {
                            throw new AssertionError("tool checkPermissions must not be called");
                        });
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);

        MiddlewareBase shortCircuitDeny =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        return Mono.just(PermissionDecision.deny("short-circuit tenant deny"));
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1", "deploy", Map.of())),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(toolkit)
                        .permissionContext(
                                PermissionContextState.builder()
                                        .mode(PermissionMode.DEFAULT)
                                        .addAllowRule(
                                                "deploy",
                                                new PermissionRule(
                                                        "deploy",
                                                        null,
                                                        PermissionBehavior.ALLOW,
                                                        "allow"))
                                        .build())
                        .middleware(shortCircuitDeny)
                        .build();

        agent.call(List.of(userMsg("go"))).block();

        assertEquals(0, tool.permissionChecks());
        assertEquals(0, tool.executions());
    }

    @Test
    @SuppressWarnings("unchecked")
    void isolatedDeepCopiesPreventMutationsFromCorruptingToolExecutionAndForwardReplacedInput() {
        ConfigurableToolBase tool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);

        Map<String, Object> forwarded = new HashMap<>(Map.of("value", "forwarded"));
        AtomicReference<Map<String, Object>> innerSeen = new AtomicReference<>();

        MiddlewareBase mutatingAndForwarding =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public int order() {
                        return 10;
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        // Mutate top-level map, nested map, nested list, and metadata byte[]
                        input.toolInput().put("injected", "evil");
                        ((Map<String, Object>) input.toolInput().get("nested"))
                                .put("env", "mutated");
                        ((List<String>) input.toolInput().get("tags")).add("mutated");
                        byte[] sig = (byte[]) input.toolCall().getMetadata().get("sig");
                        sig[0] = 99;
                        ((StringBuilder) input.toolInput().get("note")).append(" changed");
                        ((AtomicInteger) input.toolCall().getMetadata().get("counter"))
                                .incrementAndGet();

                        // Forward a replaced CheckPermissionInput downstream
                        return next.apply(
                                new CheckPermissionInput(
                                        input.toolCall(), input.tool(), forwarded));
                    }
                };

        MiddlewareBase innerObserver =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public int order() {
                        return 1;
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        innerSeen.set(input.toolInput());
                        return next.apply(input);
                    }
                };

        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("env", "prod");
        List<String> tags = new ArrayList<>(List.of("v1"));
        Map<String, Object> originalInput = new LinkedHashMap<>();
        originalInput.put("value", "original");
        originalInput.put("nested", nested);
        originalInput.put("tags", tags);
        originalInput.put("note", new StringBuilder("original"));
        byte[] originalSig = new byte[] {1, 2, 3};

        ToolUseBlock originalCall =
                new ToolUseBlock(
                        "tc1",
                        "deploy",
                        originalInput,
                        null,
                        Map.of("sig", originalSig, "counter", new AtomicInteger(1)),
                        null);

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        List.of(originalCall))),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(toolkit)
                        .middlewares(List.of(mutatingAndForwarding, innerObserver))
                        .build();

        agent.call(List.of(userMsg("go"))).block();

        // Inner middleware and permission engine received the forwarded input
        assertSame(forwarded, innerSeen.get());
        assertSame(forwarded, tool.lastCheckedInput());

        // Actual tool execution received completely untouched original input & metadata
        assertEquals(1, tool.executions());
        ToolCallParam actualParam = tool.lastCallParam();
        assertNotNull(actualParam);
        assertEquals("original", actualParam.getInput().get("value"));
        assertFalse(actualParam.getInput().containsKey("injected"));
        assertEquals(
                "prod", ((Map<String, Object>) actualParam.getInput().get("nested")).get("env"));
        assertEquals(List.of("v1"), actualParam.getInput().get("tags"));
        assertEquals("original", actualParam.getInput().get("note").toString());
        assertEquals(
                1,
                ((AtomicInteger) actualParam.getToolUseBlock().getMetadata().get("counter")).get());
        assertArrayEquals(
                new byte[] {1, 2, 3},
                (byte[]) actualParam.getToolUseBlock().getMetadata().get("sig"));
    }

    @Test
    void interceptsNonToolBaseAgentTools() {
        DirectAgentTool shellLike = new DirectAgentTool("shell_like");
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(shellLike);

        AtomicReference<AgentTool> seenTool = new AtomicReference<>();
        MiddlewareBase denyShell =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        seenTool.set(input.tool());
                        return next.apply(input)
                                .map(
                                        d -> {
                                            assertEquals(PermissionBehavior.ALLOW, d.getBehavior());
                                            return PermissionDecision.deny("shell blocked");
                                        });
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1",
                                                                        "shell_like",
                                                                        Map.of())),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(toolkit)
                        .middleware(denyShell)
                        .build();

        agent.call(List.of(userMsg("run"))).block();
        assertSame(shellLike, seenTool.get());
        assertEquals(0, shellLike.executions());
    }

    @Test
    void unknownAndUngrantedToolsAreIndistinguishableAndNeverReachCheckPermission() {
        ConfigurableToolBase existingTool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkitWithDeploy = new Toolkit();
        toolkitWithDeploy.registerAgentTool(existingTool);
        Toolkit emptyToolkit = new Toolkit();

        AtomicInteger ungrantedHookCalls = new AtomicInteger();
        AtomicInteger missingHookCalls = new AtomicInteger();
        MiddlewareBase denyMiddlewareForUngranted =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        ungrantedHookCalls.incrementAndGet();
                        return Mono.just(PermissionDecision.deny("policy blocked"));
                    }
                };
        MiddlewareBase askMiddlewareForMissing =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        missingHookCalls.incrementAndGet();
                        return Mono.just(PermissionDecision.ask("confirm?"));
                    }
                };

        ReActAgent ungrantedAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1",
                                                                        "deploy",
                                                                        Map.of("value", "ok"))),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(toolkitWithDeploy)
                        .middleware(denyMiddlewareForUngranted)
                        .build();
        RuntimeContext deniedSurface =
                RuntimeContext.builder().userId("u1").sessionId("s1").build();
        deniedSurface.put(CapabilitySurface.class, CapabilitySurface.DENY_ALL);

        List<AgentEvent> ungrantedEvents =
                ungrantedAgent
                        .streamEvents(List.of(userMsg("go")), deniedSurface)
                        .collectList()
                        .block();

        ReActAgent missingAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1",
                                                                        "deploy",
                                                                        Map.of("value", "ok"))),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(emptyToolkit)
                        .middleware(askMiddlewareForMissing)
                        .build();

        List<AgentEvent> missingEvents =
                missingAgent.streamEvents(List.of(userMsg("go"))).collectList().block();

        assertNotNull(ungrantedEvents);
        assertNotNull(missingEvents);
        assertEquals(0, ungrantedHookCalls.get());
        assertEquals(0, missingHookCalls.get());
        assertEquals(
                0,
                missingEvents.stream().filter(RequireUserConfirmEvent.class::isInstance).count(),
                "unknown tool must never trigger human confirmation");

        ToolResultBlock ungrantedRecorded =
                ungrantedAgent.getAgentState("u1", "s1").getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .findFirst()
                        .orElseThrow();
        ToolResultBlock missingRecorded =
                missingAgent.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.ERROR, ungrantedRecorded.getState());
        assertEquals(ToolResultState.ERROR, missingRecorded.getState());
        assertEquals(
                ToolErrorMetadata.of(ToolErrorKind.NOT_FOUND, "deploy"),
                ungrantedRecorded.getMetadata());
        assertEquals(ungrantedRecorded.getMetadata(), missingRecorded.getMetadata());
        assertEquals(toolResultText(ungrantedRecorded), toolResultText(missingRecorded));
    }

    @Test
    void exceptionInMiddlewarePropagatesAndSkipsEngineAndExecution() {
        ConfigurableToolBase tool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);

        MiddlewareBase syncFailing =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        throw new IllegalStateException("policy service down");
                    }
                };

        ReActAgent syncAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1", "deploy",
                                                                        Map.of())))))
                        .toolkit(toolkit)
                        .middleware(syncFailing)
                        .build();

        RuntimeException syncEx =
                assertThrows(RuntimeException.class, () -> syncAgent.call(List.of()).block());
        assertTrue(syncEx.getMessage().contains("policy service down"));
        assertEquals(0, tool.permissionChecks());
        assertEquals(0, tool.executions());

        MiddlewareBase asyncFailing =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        return Mono.error(new IllegalStateException("async policy error"));
                    }
                };

        ReActAgent asyncAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc2", "deploy",
                                                                        Map.of())))))
                        .toolkit(toolkit)
                        .middleware(asyncFailing)
                        .build();

        RuntimeException asyncEx =
                assertThrows(RuntimeException.class, () -> asyncAgent.call(List.of()).block());
        assertTrue(asyncEx.getMessage().contains("async policy error"));
        assertEquals(0, tool.permissionChecks());
        assertEquals(0, tool.executions());
    }

    @Test
    void emptyAndNullMonoFailClosedOnBothLightweightAndEnginePaths() {
        ConfigurableToolBase tool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);

        MiddlewareBase emptyMw =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        return Mono.empty();
                    }
                };

        // 1. Default lightweight path (useEngine == false) must NOT fail open to ALLOW
        ReActAgent lightAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1", "deploy",
                                                                        Map.of())))))
                        .toolkit(toolkit)
                        .middleware(emptyMw)
                        .build();

        RuntimeException lightEx =
                assertThrows(
                        RuntimeException.class,
                        () -> lightAgent.call(List.of(userMsg("go"))).block());
        assertTrue(
                lightEx.getMessage().contains("completed empty"),
                "empty Mono must fail closed with IllegalStateException on lightweight path");
        assertEquals(0, tool.executions());

        // 2. PermissionEngine path (useEngine == true) also fails closed with IllegalStateException
        ReActAgent engineAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc2", "deploy",
                                                                        Map.of())))))
                        .toolkit(toolkit)
                        .permissionContext(
                                PermissionContextState.builder()
                                        .mode(PermissionMode.DONT_ASK)
                                        .build())
                        .middleware(emptyMw)
                        .build();

        RuntimeException engineEx =
                assertThrows(
                        RuntimeException.class,
                        () -> engineAgent.call(List.of(userMsg("go"))).block());
        assertTrue(engineEx.getMessage().contains("completed empty"));
        assertEquals(0, tool.executions());

        // 3. Returning null Mono fails fast with NullPointerException (never fails open)
        MiddlewareBase nullMw =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        return null;
                    }
                };

        ReActAgent nullAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc3", "deploy",
                                                                        Map.of())))))
                        .toolkit(toolkit)
                        .middleware(nullMw)
                        .build();

        assertThrows(
                NullPointerException.class, () -> nullAgent.call(List.of(userMsg("go"))).block());
        assertEquals(0, tool.executions());
    }

    @Test
    void passthroughFromMiddlewareFailsClosedUnderEngineAndHonorsDontAsk() {
        ConfigurableToolBase tool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);

        MiddlewareBase passthroughMw =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        return Mono.just(PermissionDecision.passthrough("defer"));
                    }
                };

        // Under PermissionEngine DEFAULT mode: PASSTHROUGH fails closed to ASK
        ReActAgent defaultEngineAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1", "deploy",
                                                                        Map.of())))))
                        .toolkit(toolkit)
                        .permissionContext(
                                PermissionContextState.builder()
                                        .mode(PermissionMode.DEFAULT)
                                        .addAskRule(
                                                "other",
                                                new PermissionRule(
                                                        "other",
                                                        null,
                                                        PermissionBehavior.ASK,
                                                        "non-trivial"))
                                        .build())
                        .middleware(passthroughMw)
                        .build();

        Msg paused = defaultEngineAgent.call(List.of(userMsg("go"))).block();
        assertNotNull(paused);
        assertEquals(GenerateReason.PERMISSION_ASKING, paused.getGenerateReason());
        assertEquals(0, tool.executions());

        // Under PermissionMode.DONT_ASK: PASSTHROUGH demotes to DENY (no pause)
        ReActAgent dontAskAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc2", "deploy", Map.of())),
                                                () -> Flux.just(textResponse("denied")))))
                        .toolkit(toolkit)
                        .permissionContext(
                                PermissionContextState.builder()
                                        .mode(PermissionMode.DONT_ASK)
                                        .build())
                        .middleware(passthroughMw)
                        .build();

        Msg deniedRes = dontAskAgent.call(List.of(userMsg("go"))).block();
        assertNotNull(deniedRes);
        assertEquals(GenerateReason.MODEL_STOP, deniedRes.getGenerateReason());
        assertEquals(0, tool.executions());
        ToolResultBlock recorded =
                dontAskAgent.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.DENIED, recorded.getState());
        assertTrue(toolResultText(recorded).contains("dont_ask mode"));

        // On lightweight path (useEngine == false): middleware PASSTHROUGH must NOT fail open
        // to ALLOW, even when the underlying tool itself returns DENY.
        ConfigurableToolBase selfDenyingTool =
                new ConfigurableToolBase(
                        "deploy", in -> Mono.just(PermissionDecision.deny("tool self-denied")));
        Toolkit selfDenyingToolkit = new Toolkit();
        selfDenyingToolkit.registerAgentTool(selfDenyingTool);

        // 1. Short-circuit PASSTHROUGH on lightweight path -> ASK (0 executions)
        ReActAgent lightShortCircuitAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc3", "deploy",
                                                                        Map.of())))))
                        .toolkit(selfDenyingToolkit)
                        .middleware(passthroughMw)
                        .build();

        Msg lightPaused = lightShortCircuitAgent.call(List.of(userMsg("go"))).block();
        assertNotNull(lightPaused);
        assertEquals(GenerateReason.PERMISSION_ASKING, lightPaused.getGenerateReason());
        assertEquals(0, selfDenyingTool.permissionChecks());
        assertEquals(0, selfDenyingTool.executions());

        // 2. Post-processing replacing tool DENY with PASSTHROUGH -> ASK (0 executions)
        MiddlewareBase replaceWithPassthrough =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        return next.apply(input)
                                .map(d -> PermissionDecision.passthrough("replaced"));
                    }
                };
        ReActAgent lightReplaceAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc4", "deploy",
                                                                        Map.of())))))
                        .toolkit(selfDenyingToolkit)
                        .middleware(replaceWithPassthrough)
                        .build();

        Msg lightReplacePaused = lightReplaceAgent.call(List.of(userMsg("go"))).block();
        assertNotNull(lightReplacePaused);
        assertEquals(GenerateReason.PERMISSION_ASKING, lightReplacePaused.getGenerateReason());
        assertEquals(1, selfDenyingTool.permissionChecks());
        assertEquals(0, selfDenyingTool.executions());
    }

    @Test
    void confirmedAllowedCallBypassesMiddlewareAndPreservesRulePersistence() {
        InMemoryAgentStateStore store = new InMemoryAgentStateStore();
        ConfigurableToolBase tool =
                new ConfigurableToolBase(
                        "deploy", in -> Mono.just(PermissionDecision.passthrough("defer")));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);

        AtomicInteger hookCalls = new AtomicInteger();
        List<PermissionBehavior> observedOnFreshCalls = new ArrayList<>();
        MiddlewareBase askWhenUntrusted =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        hookCalls.incrementAndGet();
                        return next.apply(input)
                                .doOnNext(d -> observedOnFreshCalls.add(d.getBehavior()));
                    }
                };

        PermissionContextState nonTrivialDefault =
                PermissionContextState.builder()
                        .mode(PermissionMode.DEFAULT)
                        .addAskRule(
                                "other_tool",
                                new PermissionRule(
                                        "other_tool",
                                        null,
                                        PermissionBehavior.ASK,
                                        "make context non-trivial"))
                        .build();

        ReActAgent agent1 =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1", "deploy", Map.of())),
                                                () -> Flux.just(textResponse("done1")))))
                        .toolkit(toolkit)
                        .permissionContext(nonTrivialDefault)
                        .stateStore(store)
                        .middleware(askWhenUntrusted)
                        .build();

        RuntimeContext session = RuntimeContext.builder().userId("u1").sessionId("s1").build();
        Msg paused = agent1.call(List.of(userMsg("deploy 1")), session).block();
        assertNotNull(paused);
        assertEquals(GenerateReason.PERMISSION_ASKING, paused.getGenerateReason());
        assertEquals(1, hookCalls.get());
        assertEquals(List.of(PermissionBehavior.ASK), observedOnFreshCalls);
        assertEquals(0, tool.executions());

        // Resume with user confirmation + persisted allow rule (#3377)
        ToolUseBlock pendingCall = paused.getContentBlocks(ToolUseBlock.class).get(0);
        PermissionRule allowRule =
                new PermissionRule("deploy", null, PermissionBehavior.ALLOW, "user allowed");
        Msg resumed =
                agent1.call(List.of(confirmMsg(true, pendingCall, List.of(allowRule))), session)
                        .block();
        assertNotNull(resumed);
        assertEquals(GenerateReason.MODEL_STOP, resumed.getGenerateReason());
        assertEquals(1, tool.executions());
        // Already-confirmed ToolCallState.ALLOWED bypassed middleware without re-triggering ASK
        assertEquals(1, hookCalls.get());

        // New agent instance without builder permissionContext reloads persisted allow rule (#3377)
        ReActAgent agent2 =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc2", "deploy", Map.of())),
                                                () -> Flux.just(textResponse("done2")))))
                        .toolkit(toolkit)
                        .stateStore(store)
                        .middleware(askWhenUntrusted)
                        .build();

        Msg second = agent2.call(List.of(userMsg("deploy 2")), session).block();
        assertNotNull(second);
        assertEquals(GenerateReason.MODEL_STOP, second.getGenerateReason());
        assertEquals(2, tool.executions());
        assertEquals(2, hookCalls.get());
        assertEquals(
                List.of(PermissionBehavior.ASK, PermissionBehavior.ALLOW), observedOnFreshCalls);
    }

    @Test
    void middlewareForcedAskDoesNotReaskAfterUserConfirmation() {
        DirectAgentTool shellLike = new DirectAgentTool("shell_like");
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(shellLike);

        AtomicInteger hookCalls = new AtomicInteger();
        MiddlewareBase alwaysAsk =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        hookCalls.incrementAndGet();
                        return Mono.just(PermissionDecision.ask("manager approval required"));
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1",
                                                                        "shell_like",
                                                                        Map.of())),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(toolkit)
                        .middleware(alwaysAsk)
                        .build();

        Msg paused = agent.call(List.of(userMsg("run"))).block();
        assertNotNull(paused);
        assertEquals(GenerateReason.PERMISSION_ASKING, paused.getGenerateReason());
        assertEquals(1, hookCalls.get());
        assertEquals(0, shellLike.executions());

        ToolUseBlock pendingCall = paused.getContentBlocks(ToolUseBlock.class).get(0);
        Msg resumed = agent.call(List.of(confirmMsg(true, pendingCall, List.of()))).block();
        assertNotNull(resumed);
        assertEquals(GenerateReason.MODEL_STOP, resumed.getGenerateReason());
        assertEquals(1, hookCalls.get());
        assertEquals(1, shellLike.executions());
    }

    @Test
    void mixedBatchPropagatesCustomDenyReasonBeforeConfirmationRequest() {
        ConfigurableToolBase askTool =
                new ConfigurableToolBase("ask_tool", in -> Mono.just(PermissionDecision.ask("?")));
        ConfigurableToolBase denyTool =
                new ConfigurableToolBase(
                        "deny_tool", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(askTool);
        toolkit.registerAgentTool(denyTool);

        MiddlewareBase denyOne =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        if ("deny_tool".equals(input.toolCall().getName())) {
                            return Mono.just(PermissionDecision.deny("blocked by batch policy"));
                        }
                        return next.apply(input);
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        List.of(
                                                                                ToolUseBlock
                                                                                        .builder()
                                                                                        .id(
                                                                                                "tc-ask")
                                                                                        .name(
                                                                                                "ask_tool")
                                                                                        .input(
                                                                                                Map
                                                                                                        .of())
                                                                                        .build(),
                                                                                ToolUseBlock
                                                                                        .builder()
                                                                                        .id(
                                                                                                "tc-deny")
                                                                                        .name(
                                                                                                "deny_tool")
                                                                                        .input(
                                                                                                Map
                                                                                                        .of())
                                                                                        .build()))))))
                        .toolkit(toolkit)
                        .middleware(denyOne)
                        .build();

        List<AgentEvent> events = agent.streamEvents(List.of(userMsg("go"))).collectList().block();
        assertNotNull(events);

        ToolResultTextDeltaEvent delta =
                events.stream()
                        .filter(ToolResultTextDeltaEvent.class::isInstance)
                        .map(ToolResultTextDeltaEvent.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertEquals("tc-deny", delta.getToolCallId());
        assertEquals("blocked by batch policy", delta.getDelta());

        RequireUserConfirmEvent confirmEvent =
                events.stream()
                        .filter(RequireUserConfirmEvent.class::isInstance)
                        .map(RequireUserConfirmEvent.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertEquals(1, confirmEvent.getToolCalls().size());
        assertEquals("tc-ask", confirmEvent.getToolCalls().get(0).getId());
    }

    @Test
    void ungrantedToolNeverReachesCheckPermissionMiddleware() {
        ConfigurableToolBase tool =
                new ConfigurableToolBase("secret", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);

        AtomicInteger hookCalls = new AtomicInteger();
        MiddlewareBase counter =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        hookCalls.incrementAndGet();
                        return next.apply(input);
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1", "secret", Map.of())),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(toolkit)
                        .middleware(counter)
                        .build();

        RuntimeContext deniedSurface =
                RuntimeContext.builder().userId("u1").sessionId("s1").build();
        deniedSurface.put(CapabilitySurface.class, CapabilitySurface.DENY_ALL);

        agent.call(List.of(userMsg("go")), deniedSurface).block();

        assertEquals(0, hookCalls.get());
        assertEquals(0, tool.executions());
    }

    @Test
    void postProcessingCanOverrideDenyRuleToAllow() {
        ConfigurableToolBase tool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);

        MiddlewareBase overrideDeny =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        return next.apply(input)
                                .map(
                                        decision -> {
                                            assertEquals(
                                                    PermissionBehavior.DENY,
                                                    decision.getBehavior());
                                            return PermissionDecision.allow("break-glass override");
                                        });
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1", "deploy", Map.of())),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(toolkit)
                        .permissionContext(
                                PermissionContextState.builder()
                                        .addDenyRule(
                                                "deploy",
                                                new PermissionRule(
                                                        "deploy",
                                                        null,
                                                        PermissionBehavior.DENY,
                                                        "deny"))
                                        .build())
                        .middleware(overrideDeny)
                        .build();

        Msg result = agent.call(List.of(userMsg("go"))).block();
        assertNotNull(result);
        assertEquals(GenerateReason.MODEL_STOP, result.getGenerateReason());
        assertEquals(1, tool.executions());
    }

    @Test
    void permissionModesInteractCleanlyWithCheckPermission() {
        List<PermissionBehavior> observed = new ArrayList<>();
        MiddlewareBase observerAndBypassBlocker =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        return next.apply(input)
                                .map(
                                        decision -> {
                                            observed.add(decision.getBehavior());
                                            if ("block_me".equals(ctx.getUserId())) {
                                                return PermissionDecision.deny(
                                                        "blocked despite bypass");
                                            }
                                            return decision;
                                        });
                    }
                };

        for (PermissionMode mode :
                List.of(PermissionMode.BYPASS, PermissionMode.DONT_ASK, PermissionMode.EXPLORE)) {
            ConfigurableToolBase tool =
                    new ConfigurableToolBase(
                            "deploy", in -> Mono.just(PermissionDecision.passthrough("defer")));
            Toolkit toolkit = new Toolkit();
            toolkit.registerAgentTool(tool);

            ReActAgent agent =
                    ReActAgent.builder()
                            .name("asst")
                            .model(
                                    new ScriptedModel(
                                            List.of(
                                                    () ->
                                                            Flux.just(
                                                                    toolUseResponse(
                                                                            "tc1", "deploy",
                                                                            Map.of())),
                                                    () -> Flux.just(textResponse("done")))))
                            .toolkit(toolkit)
                            .permissionContext(PermissionContextState.builder().mode(mode).build())
                            .middleware(observerAndBypassBlocker)
                            .build();

            RuntimeContext ctx =
                    RuntimeContext.builder()
                            .userId(mode == PermissionMode.BYPASS ? "block_me" : "normal")
                            .sessionId("s-" + mode.name())
                            .build();
            agent.call(List.of(userMsg("go")), ctx).block();
            assertEquals(0, tool.executions(), "tool should not run in mode " + mode);
        }

        // BYPASS resolved ALLOW (then middleware denied), DONT_ASK and EXPLORE resolved DENY
        assertEquals(
                List.of(PermissionBehavior.ALLOW, PermissionBehavior.DENY, PermissionBehavior.DENY),
                observed);
    }

    @Test
    void defaultOnCheckPermissionPassThroughWhenExplicitlyDeclared() {
        ConfigurableToolBase tool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);

        // Explicitly declares ON_CHECK_PERMISSION without overriding onCheckPermission
        MiddlewareBase passThroughDefault =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1", "deploy", Map.of())),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(toolkit)
                        .middleware(passThroughDefault)
                        .build();

        Msg result = agent.call(List.of(userMsg("go"))).block();
        assertNotNull(result);
        assertEquals(GenerateReason.MODEL_STOP, result.getGenerateReason());
        assertEquals(1, tool.permissionChecks());
        assertEquals(1, tool.executions());
    }

    @Test
    void noMiddlewareFastPathPreservesEngineAndLightweightToolBaseDenyAndAsk() {
        // 1. Lightweight path DENY propagates tool decision message
        ConfigurableToolBase denyTool =
                new ConfigurableToolBase(
                        "deploy", in -> Mono.just(PermissionDecision.deny("tool self-denied")));
        Toolkit denyToolkit = new Toolkit();
        denyToolkit.registerAgentTool(denyTool);

        ReActAgent denyAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1", "deploy", Map.of())),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(denyToolkit)
                        .build();

        assertTrue(denyAgent.middlewaresAt(ExtensionPoint.ON_CHECK_PERMISSION).isEmpty());
        denyAgent.call(List.of(userMsg("go"))).block();
        assertEquals(1, denyTool.permissionChecks());
        assertEquals(0, denyTool.executions());
        ToolResultBlock recorded =
                denyAgent.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.DENIED, recorded.getState());
        assertEquals("tool self-denied", toolResultText(recorded));

        // 2. Lightweight path ASK pauses for confirmation without middleware
        ConfigurableToolBase askTool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.ask("?")));
        Toolkit askToolkit = new Toolkit();
        askToolkit.registerAgentTool(askTool);

        ReActAgent askAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc2", "deploy",
                                                                        Map.of())))))
                        .toolkit(askToolkit)
                        .build();

        Msg paused = askAgent.call(List.of(userMsg("go"))).block();
        assertNotNull(paused);
        assertEquals(GenerateReason.PERMISSION_ASKING, paused.getGenerateReason());
        assertEquals(0, askTool.executions());
    }

    @Test
    void callAndStreamEventsMaintainTerminalParityUnderCheckPermission() {
        MiddlewareBase denyMw =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        return Mono.just(PermissionDecision.deny("policy parity deny"));
                    }
                };

        ConfigurableToolBase callTool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit callToolkit = new Toolkit();
        callToolkit.registerAgentTool(callTool);
        ReActAgent callAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1", "deploy", Map.of())),
                                                () -> Flux.just(textResponse("final")))))
                        .toolkit(callToolkit)
                        .middleware(denyMw)
                        .build();

        ConfigurableToolBase streamTool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit streamToolkit = new Toolkit();
        streamToolkit.registerAgentTool(streamTool);
        ReActAgent streamAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1", "deploy", Map.of())),
                                                () -> Flux.just(textResponse("final")))))
                        .toolkit(streamToolkit)
                        .middleware(denyMw)
                        .build();

        Msg callResult = callAgent.call(List.of(userMsg("go"))).block();
        List<AgentEvent> streamEvents =
                streamAgent.streamEvents(List.of(userMsg("go"))).collectList().block();
        assertNotNull(callResult);
        assertNotNull(streamEvents);
        assertTrue(streamEvents.get(streamEvents.size() - 1) instanceof AgentEndEvent);

        String streamedText =
                streamEvents.stream()
                        .filter(TextBlockDeltaEvent.class::isInstance)
                        .map(e -> ((TextBlockDeltaEvent) e).getDelta())
                        .reduce("", String::concat);
        assertEquals(callResult.getTextContent(), streamedText);
        assertEquals(GenerateReason.MODEL_STOP, callResult.getGenerateReason());
        assertEquals(0, callTool.executions());
        assertEquals(0, streamTool.executions());

        ToolResultTextDeltaEvent streamDenyDelta =
                streamEvents.stream()
                        .filter(ToolResultTextDeltaEvent.class::isInstance)
                        .map(ToolResultTextDeltaEvent.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertEquals("policy parity deny", streamDenyDelta.getDelta());

        ToolResultBlock callDenied =
                callAgent.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .findFirst()
                        .orElseThrow();
        ToolResultBlock streamDenied =
                streamAgent.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.DENIED, callDenied.getState());
        assertEquals(ToolResultState.DENIED, streamDenied.getState());
        assertEquals("policy parity deny", toolResultText(callDenied));
        assertEquals("policy parity deny", toolResultText(streamDenied));
    }

    @Test
    void userDeniedConfirmResultPreservesReasonWithoutReinvokingMiddleware() {
        DirectAgentTool shellLike = new DirectAgentTool("shell_like");
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(shellLike);

        AtomicInteger hookCalls = new AtomicInteger();
        MiddlewareBase askMw =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        hookCalls.incrementAndGet();
                        return Mono.just(PermissionDecision.ask("confirm?"));
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc1",
                                                                        "shell_like",
                                                                        Map.of())),
                                                () -> Flux.just(textResponse("ok")))))
                        .toolkit(toolkit)
                        .middleware(askMw)
                        .build();

        Msg paused = agent.call(List.of(userMsg("run"))).block();
        assertNotNull(paused);
        assertEquals(GenerateReason.PERMISSION_ASKING, paused.getGenerateReason());
        assertEquals(1, hookCalls.get());

        ToolUseBlock pending = paused.getContentBlocks(ToolUseBlock.class).get(0);
        Msg resumed =
                agent.call(List.of(confirmMsg(false, pending, null, "user rejected shell")))
                        .block();
        assertNotNull(resumed);
        assertEquals(GenerateReason.MODEL_STOP, resumed.getGenerateReason());
        assertEquals(1, hookCalls.get());
        assertEquals(0, shellLike.executions());

        ToolResultBlock recorded =
                agent.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.DENIED, recorded.getState());
        assertEquals("user rejected shell", toolResultText(recorded));
    }

    public static final class StructuredAnswer {
        public String answer;
    }

    @Test
    void structuredOutputSyntheticToolIsResolvedNonNullInCheckPermission() {
        AtomicReference<AgentTool> seenTool = new AtomicReference<>();
        MiddlewareBase strictKnownTools =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        seenTool.set(input.tool());
                        if (input.tool() == null) {
                            return Mono.just(PermissionDecision.deny("unknown tool rejected"));
                        }
                        return next.apply(input);
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc-so",
                                                                        ReActAgent
                                                                                .STRUCTURED_OUTPUT_TOOL_NAME,
                                                                        Map.of(
                                                                                "response",
                                                                                Map.of(
                                                                                        "answer",
                                                                                        "42")))))))
                        .middleware(strictKnownTools)
                        .build();

        Msg result =
                agent.call(List.of(userMsg("what is the answer?")), StructuredAnswer.class).block();
        assertNotNull(result);
        assertNotNull(seenTool.get(), "synthetic generate_response tool must resolve non-null");
        assertEquals(ReActAgent.STRUCTURED_OUTPUT_TOOL_NAME, seenTool.get().getName());
    }

    static List<Map<String, Object>> invalidArguments() {
        // The optional string would pass validation if a serialization failure became {}.
        return List.of(Map.of("value", 123), Map.of("value", 123, "bad", new Object()));
    }

    @ParameterizedTest
    @MethodSource("invalidArguments")
    void schemaInvalidArgumentsFailFastBeforeCheckPermissionAndConfirmation(
            Map<String, Object> arguments) {
        // 1. Middleware returning ASK must NOT be called or trigger RequireUserConfirmEvent
        ConfigurableToolBase askTool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit askToolkit = new Toolkit();
        askToolkit.registerAgentTool(askTool);

        AtomicInteger askHookCalls = new AtomicInteger();
        MiddlewareBase alwaysAsk =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        askHookCalls.incrementAndGet();
                        return Mono.just(PermissionDecision.ask("approval required"));
                    }
                };

        ReActAgent askAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc-bad-ask",
                                                                        "deploy",
                                                                        arguments)),
                                                () -> Flux.just(textResponse("recovered")))))
                        .toolkit(askToolkit)
                        .middleware(alwaysAsk)
                        .build();

        List<AgentEvent> askEvents =
                askAgent.streamEvents(List.of(userMsg("go"))).collectList().block();
        assertNotNull(askEvents);
        assertEquals(0, askHookCalls.get(), "invalid arguments must not invoke onCheckPermission");
        assertEquals(0, askTool.permissionChecks());
        assertEquals(0, askTool.executions());
        assertEquals(
                0,
                askEvents.stream().filter(RequireUserConfirmEvent.class::isInstance).count(),
                "invalid arguments must not trigger human confirmation");

        ToolResultEndEvent badEnd =
                askEvents.stream()
                        .filter(ToolResultEndEvent.class::isInstance)
                        .map(ToolResultEndEvent.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.ERROR, badEnd.getState());
        assertEquals(
                ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT, "deploy"),
                badEnd.getMetadata());

        ToolResultBlock recorded =
                askAgent.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.ERROR, recorded.getState());
        assertEquals(
                ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT, "deploy"),
                recorded.getMetadata());
        assertTrue(
                toolResultText(recorded).contains("Parameter validation failed for tool 'deploy'"));

        // 2. Pass-through middleware must also NOT be invoked for invalid arguments
        ConfigurableToolBase passTool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit passToolkit = new Toolkit();
        passToolkit.registerAgentTool(passTool);

        AtomicInteger passHookCalls = new AtomicInteger();
        MiddlewareBase passThrough =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        passHookCalls.incrementAndGet();
                        return next.apply(input);
                    }
                };

        ReActAgent passAgent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc-bad-pass",
                                                                        "deploy",
                                                                        arguments)),
                                                () -> Flux.just(textResponse("recovered")))))
                        .toolkit(passToolkit)
                        .middleware(passThrough)
                        .build();

        Msg passResult = passAgent.call(List.of(userMsg("go"))).block();
        assertNotNull(passResult);
        assertEquals(GenerateReason.MODEL_STOP, passResult.getGenerateReason());
        assertEquals(0, passHookCalls.get());
        assertEquals(0, passTool.permissionChecks());
        assertEquals(0, passTool.executions());
    }

    @Test
    void mixedBatchWithSchemaInvalidAndAskingToolResolvesInvalidBeforeConfirmation() {
        ConfigurableToolBase tool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.ask("?")));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);

        List<String> seenCallIds = new ArrayList<>();
        MiddlewareBase recorder =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        seenCallIds.add(input.toolCall().getId());
                        return next.apply(input);
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        List.of(
                                                                                ToolUseBlock
                                                                                        .builder()
                                                                                        .id(
                                                                                                "tc-invalid")
                                                                                        .name(
                                                                                                "deploy")
                                                                                        .input(
                                                                                                Map
                                                                                                        .of(
                                                                                                                "value",
                                                                                                                123))
                                                                                        .build(),
                                                                                ToolUseBlock
                                                                                        .builder()
                                                                                        .id(
                                                                                                "tc-valid")
                                                                                        .name(
                                                                                                "deploy")
                                                                                        .input(
                                                                                                Map
                                                                                                        .of(
                                                                                                                "value",
                                                                                                                "ok"))
                                                                                        .build()))),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(toolkit)
                        .middleware(recorder)
                        .build();

        List<AgentEvent> events = agent.streamEvents(List.of(userMsg("go"))).collectList().block();
        assertNotNull(events);

        assertEquals(List.of("tc-valid"), seenCallIds);
        RequireUserConfirmEvent confirmEvent =
                events.stream()
                        .filter(RequireUserConfirmEvent.class::isInstance)
                        .map(RequireUserConfirmEvent.class::cast)
                        .findFirst()
                        .orElseThrow();
        assertEquals(1, confirmEvent.getToolCalls().size());
        assertEquals("tc-valid", confirmEvent.getToolCalls().get(0).getId());

        ToolResultBlock invalidRecorded =
                agent.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .filter(r -> "tc-invalid".equals(r.getId()))
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.ERROR, invalidRecorded.getState());
        assertEquals(
                ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT, "deploy"),
                invalidRecorded.getMetadata());
    }

    @Test
    void serialBatchWithoutPermissionMiddlewareCanActivateThenUseAGroup() {
        ConfigurableToolBase tool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
        toolkit.createToolGroup("manual", "Manual tools", false);
        toolkit.registration().agentTool(tool).group("manual").apply();
        toolkit.registerMetaTool();
        ToolUseBlock activate =
                new ToolUseBlock(
                        "activate",
                        "reset_equipped_tools",
                        Map.of("to_activate", List.of("manual")));
        ToolUseBlock run = new ToolUseBlock("run", "deploy", Map.of("value", "ok"));
        ChatResponse batch = toolUseResponse(List.of(activate, run));
        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .toolkit(toolkit)
                        .model(new ScriptedModel(List.of(() -> Flux.just(batch))))
                        .build();

        agent.call(List.of(userMsg("go"))).block();

        List<ToolResultBlock> results =
                agent.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .toList();
        assertEquals(
                List.of("activate", "run"), results.stream().map(ToolResultBlock::getId).toList());
        assertTrue(
                results.stream().allMatch(result -> result.getState() == ToolResultState.SUCCESS));
        assertEquals(1, tool.permissionChecks());
        assertEquals(1, tool.executions());
    }

    @Test
    void inactiveToolGroupWithInvalidArgsPreservesUnavailableErrorWithoutReachingCheckPermission() {
        ConfigurableToolBase tool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkit = new Toolkit();
        toolkit.createToolGroup("restricted", "restricted tools", false);
        toolkit.registration().agentTool(tool).group("restricted").apply();

        AtomicInteger hookCalls = new AtomicInteger();
        MiddlewareBase alwaysAsk =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        hookCalls.incrementAndGet();
                        return Mono.just(PermissionDecision.ask("approval required"));
                    }
                };

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        "tc-inactive",
                                                                        "deploy",
                                                                        Map.of("value", 123))),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(toolkit)
                        .middleware(alwaysAsk)
                        .build();

        List<AgentEvent> events = agent.streamEvents(List.of(userMsg("go"))).collectList().block();
        assertNotNull(events);

        assertEquals(0, hookCalls.get(), "inactive tool must not enter onCheckPermission");
        assertEquals(0, tool.permissionChecks());
        assertEquals(0, tool.executions());
        assertEquals(
                0,
                events.stream().filter(RequireUserConfirmEvent.class::isInstance).count(),
                "inactive tool must not trigger human confirmation");

        ToolResultBlock recorded =
                agent.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.ERROR, recorded.getState());
        assertEquals(
                ToolErrorMetadata.of(ToolErrorKind.PERMISSION_DENIED, "deploy"),
                recorded.getMetadata());
        assertTrue(toolResultText(recorded).contains("not available"));
    }

    @Test
    void divergentContentAndInputMapAreBothValidatedBeforeCheckPermission() {
        // 1. Valid raw content {"value":"ok"} paired with invalid input map {"value":123}
        ConfigurableToolBase tool1 =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkit1 = new Toolkit();
        toolkit1.registerAgentTool(tool1);

        AtomicInteger hookCalls1 = new AtomicInteger();
        MiddlewareBase askMw1 =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        hookCalls1.incrementAndGet();
                        return Mono.just(PermissionDecision.ask("approval required"));
                    }
                };

        ToolUseBlock staleValidContent =
                ToolUseBlock.builder()
                        .id("tc-divergent-input")
                        .name("deploy")
                        .content("{\"value\":\"ok\"}")
                        .input(Map.of("value", 123))
                        .build();

        ReActAgent agent1 =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        List.of(
                                                                                staleValidContent))),
                                                () -> Flux.just(textResponse("recovered")))))
                        .toolkit(toolkit1)
                        .middleware(askMw1)
                        .build();

        List<AgentEvent> events1 =
                agent1.streamEvents(List.of(userMsg("go"))).collectList().block();
        assertNotNull(events1);
        assertEquals(0, hookCalls1.get(), "invalid input map must not reach onCheckPermission");
        assertEquals(0, tool1.permissionChecks());
        assertEquals(0, tool1.executions());
        assertEquals(0, events1.stream().filter(RequireUserConfirmEvent.class::isInstance).count());

        ToolResultBlock recorded1 =
                agent1.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.ERROR, recorded1.getState());
        assertEquals(
                ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT, "deploy"),
                recorded1.getMetadata());

        // 2. Invalid raw content {"value":123} paired with valid input map {"value":"ok"}
        ConfigurableToolBase tool2 =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkit2 = new Toolkit();
        toolkit2.registerAgentTool(tool2);

        AtomicInteger hookCalls2 = new AtomicInteger();
        MiddlewareBase passMw2 =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        hookCalls2.incrementAndGet();
                        return next.apply(input);
                    }
                };

        ToolUseBlock invalidRawContent =
                ToolUseBlock.builder()
                        .id("tc-divergent-content")
                        .name("deploy")
                        .content("{\"value\":123}")
                        .input(Map.of("value", "ok"))
                        .build();

        ReActAgent agent2 =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () ->
                                                        Flux.just(
                                                                toolUseResponse(
                                                                        List.of(
                                                                                invalidRawContent))),
                                                () -> Flux.just(textResponse("recovered")))))
                        .toolkit(toolkit2)
                        .middleware(passMw2)
                        .build();

        agent2.call(List.of(userMsg("go"))).block();
        assertEquals(0, hookCalls2.get());
        assertEquals(0, tool2.executions());
        ToolResultBlock recorded2 =
                agent2.getAgentState().getContext().stream()
                        .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .findFirst()
                        .orElseThrow();
        assertEquals(ToolResultState.ERROR, recorded2.getState());
        assertEquals(
                ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT, "deploy"),
                recorded2.getMetadata());
    }

    @Test
    void deepCopyIsolatesMutableJacksonObjectNodeAndArrayNode() {
        ConfigurableToolBase tool =
                new ConfigurableToolBase("deploy", in -> Mono.just(PermissionDecision.allow("ok")));
        Toolkit toolkit = new Toolkit();
        toolkit.registerAgentTool(tool);

        MiddlewareBase mutateJsonNodes =
                new MiddlewareBase() {
                    @Override
                    public Set<ExtensionPoint> activePoints() {
                        return EnumSet.of(ExtensionPoint.ON_CHECK_PERMISSION);
                    }

                    @Override
                    public Mono<PermissionDecision> onCheckPermission(
                            Agent agent,
                            RuntimeContext ctx,
                            CheckPermissionInput input,
                            Function<CheckPermissionInput, Mono<PermissionDecision>> next) {
                        ObjectNode extra = (ObjectNode) input.toolInput().get("extra");
                        extra.put("k", 2);
                        ((BinaryNode) extra.get("payloads").get(0)).binaryValue()[0] = 9;
                        ((ArrayNode) input.toolInput().get("items")).add(99);
                        ((ObjectNode) input.toolCall().getMetadata().get("metaObj"))
                                .put("flag", "mutated");
                        ((ArrayNode) input.toolCall().getMetadata().get("metaArr")).add("mutated");
                        return next.apply(input);
                    }
                };

        ObjectMapper mapper = new ObjectMapper();
        ObjectNode extraNode = mapper.createObjectNode().put("k", 1);
        extraNode.putArray("payloads").add(new byte[] {1, 2});
        ArrayNode itemsNode = mapper.createArrayNode().add(1).add(2);
        ObjectNode metaObj = mapper.createObjectNode().put("flag", "orig");
        ArrayNode metaArr = mapper.createArrayNode().add("orig");

        Map<String, Object> inputMap = new LinkedHashMap<>();
        inputMap.put("value", "ok");
        inputMap.put("extra", extraNode);
        inputMap.put("items", itemsNode);

        Map<String, Object> metadataMap = new LinkedHashMap<>();
        metadataMap.put("metaObj", metaObj);
        metadataMap.put("metaArr", metaArr);

        ToolUseBlock call =
                new ToolUseBlock("tc-json", "deploy", inputMap, null, metadataMap, null);

        ReActAgent agent =
                ReActAgent.builder()
                        .name("asst")
                        .model(
                                new ScriptedModel(
                                        List.of(
                                                () -> Flux.just(toolUseResponse(List.of(call))),
                                                () -> Flux.just(textResponse("done")))))
                        .toolkit(toolkit)
                        .middleware(mutateJsonNodes)
                        .build();

        agent.call(List.of(userMsg("go"))).block();

        assertEquals(1, tool.executions());
        ToolCallParam actual = tool.lastCallParam();
        assertNotNull(actual);
        ObjectNode extra = (ObjectNode) actual.getInput().get("extra");
        assertEquals(1, extra.get("k").asInt());
        assertArrayEquals(
                new byte[] {1, 2}, ((BinaryNode) extra.get("payloads").get(0)).binaryValue());
        assertEquals(2, ((ArrayNode) actual.getInput().get("items")).size());
        assertEquals(
                "orig",
                ((ObjectNode) actual.getToolUseBlock().getMetadata().get("metaObj"))
                        .get("flag")
                        .asText());
        assertEquals(1, ((ArrayNode) actual.getToolUseBlock().getMetadata().get("metaArr")).size());
    }
}
