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
package io.agentscope.extensions.model.openaiofficial;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseOutputItem;
import com.openai.models.responses.ResponseReasoningItem;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.HookEvent;
import io.agentscope.core.hook.PostReasoningEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Runs production ReActAgent and legacy hook / middleware chains before mapping saved content. */
class ResponsesReplayMiddlewareTest {
    private static Response fixture(boolean tools) {
        var items = new ArrayList<ResponseOutputItem>();
        items.add(
                ResponseOutputItem.ofReasoning(
                        ResponseReasoningItem.builder()
                                .id("rs_review")
                                .summary(
                                        List.of(
                                                ResponseReasoningItem.Summary.builder()
                                                        .text("private original summary")
                                                        .build()))
                                .encryptedContent("opaque-review")
                                .build()));
        if (tools) {
            items.add(TestSdkFixtures.functionCallItem("first", "lookup", "{\"x\":1}"));
            items.add(TestSdkFixtures.functionCallItem("second", "lookup", "{\"x\":2}"));
        }
        items.add(TestSdkFixtures.messageItem("original answer"));
        return TestSdkFixtures.completedResponse(items);
    }

    private static Msg run(Response response, UnaryOperator<Msg> edit, MiddlewareBase middleware) {
        AtomicReference<Msg> edited = new AtomicReference<>();
        ChatModelBase model =
                new ChatModelBase() {
                    public String getModelName() {
                        return "local-review";
                    }

                    protected Flux<ChatResponse> doStream(
                            List<Msg> msgs, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.just(
                                ResponsesResponseParser.parse(
                                        response, "local-review", Instant.now()));
                    }
                };
        Hook hook =
                new Hook() {
                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                        if (event instanceof PostReasoningEvent post) {
                            Msg result = edit.apply(post.getReasoningMessage());
                            post.setReasoningMessage(result);
                            edited.set(result);
                            post.stopAgent();
                        }
                        return Mono.just(event);
                    }
                };
        var builder =
                ReActAgent.builder()
                        .name("reviewer")
                        .model(model)
                        .hook(hook)
                        .stateStore(new io.agentscope.core.state.InMemoryAgentStateStore());
        if (middleware != null) builder.middleware(middleware);
        try (var agent = builder.build()) {
            agent.streamEvents(List.of()).collectList().block(java.time.Duration.ofSeconds(10));
        }
        assertNotNull(edited.get(), "production post-reasoning hook was called");
        assertTrue(
                ResponsesReplay.hasSnapshot(edited.get()), "provider snapshot reached real agent");
        return edited.get();
    }

    private static List<ResponseInputItem> replay(Msg msg) {
        List<ResponseInputItem> items = new ArrayList<>();
        ResponsesRequestMapper.mapMessage(msg, items);
        return items;
    }

    @Test
    void postReasoningSummaryRedactionMustInvalidateRawSnapshot() {
        Msg result =
                run(
                        fixture(false),
                        msg ->
                                msg.withContent(
                                        msg.getContent().stream()
                                                .map(
                                                        block ->
                                                                block
                                                                                instanceof
                                                                                ThinkingBlock
                                                                                        thinking
                                                                        ? ThinkingBlock.builder()
                                                                                .thinking(
                                                                                        "[redacted]")
                                                                                .metadata(
                                                                                        thinking
                                                                                                .getMetadata())
                                                                                .build()
                                                                        : block)
                                                .toList()),
                        null);
        assertEquals("[redacted]", result.getFirstContentBlock(ThinkingBlock.class).getThinking());
        assertFalse(
                replay(result).stream().anyMatch(ResponseInputItem::isReasoning),
                "a changed summary must not restore the original private summary / encrypted item");
    }

    @Test
    void postReasoningToolReorderingMustNotReplayOriginalOrder() {
        Msg result =
                run(
                        fixture(true),
                        msg -> {
                            List<ContentBlock> content = new ArrayList<>(msg.getContent());
                            int first = -1, second = -1;
                            for (int i = 0; i < content.size(); i++) {
                                if (content.get(i) instanceof ToolUseBlock) {
                                    if (first < 0) first = i;
                                    else second = i;
                                }
                            }
                            Collections.swap(content, first, second);
                            return msg.withContent(content);
                        },
                        null);
        assertEquals(
                List.of("second", "first"),
                result.getContentBlocks(ToolUseBlock.class).stream()
                        .map(ToolUseBlock::getId)
                        .toList());
        assertEquals(
                List.of("second", "first"),
                replay(result).stream()
                        .filter(ResponseInputItem::isFunctionCall)
                        .map(item -> item.asFunctionCall().callId())
                        .toList(),
                "explicit middleware order must survive history mapping");
    }

    private static MiddlewareBase textTransform(boolean delete) {
        return new MiddlewareBase() {
            public Set<ExtensionPoint> activePoints() {
                return Set.of(ExtensionPoint.ON_MODEL_CALL);
            }

            public Flux<AgentEvent> onModelCall(
                    Agent agent,
                    RuntimeContext ctx,
                    ModelCallInput input,
                    Function<ModelCallInput, Flux<AgentEvent>> next) {
                return next.apply(input)
                        .handle(
                                (event, sink) -> {
                                    if (event instanceof TextBlockDeltaEvent text) {
                                        if (!delete)
                                            sink.next(
                                                    new TextBlockDeltaEvent(
                                                            text.getReplyId(),
                                                            text.getBlockId(),
                                                            "redacted answer"));
                                    } else sink.next(event);
                                });
            }
        };
    }

    @Test
    void onModelCallTextReplacementInvalidatesSnapshot() {
        Msg result = run(fixture(false), UnaryOperator.identity(), textTransform(false));
        assertEquals("redacted answer", result.getTextContent());
        assertFalse(replay(result).stream().anyMatch(ResponseInputItem::isReasoning));
        assertTrue(replay(result).toString().contains("redacted answer"));
    }

    @Test
    void onModelCallTextDeletionInvalidatesSnapshot() {
        Msg result = run(fixture(true), UnaryOperator.identity(), textTransform(true));
        assertTrue(result.getContentBlocks(TextBlock.class).isEmpty());
        var items = replay(result);
        assertFalse(items.stream().anyMatch(ResponseInputItem::isReasoning));
        assertFalse(items.toString().contains("original answer"));
    }

    @Test
    void deletingWholeThinkingBlockInvalidatesSnapshot() {
        Msg result =
                run(
                        fixture(false),
                        msg ->
                                msg.withContent(
                                        msg.getContent().stream()
                                                .filter(block -> !(block instanceof ThinkingBlock))
                                                .toList()),
                        null);
        assertFalse(replay(result).stream().anyMatch(ResponseInputItem::isReasoning));
    }

    @Test
    void postReasoningArgumentRewriteUsesCurrentArguments() {
        Msg result =
                run(
                        fixture(true),
                        msg ->
                                msg.withContent(
                                        msg.getContent().stream()
                                                .map(
                                                        block ->
                                                                block instanceof ToolUseBlock tool
                                                                        ? (ContentBlock)
                                                                                ToolUseBlock
                                                                                        .builder()
                                                                                        .id(
                                                                                                tool
                                                                                                        .getId())
                                                                                        .name(
                                                                                                tool
                                                                                                        .getName())
                                                                                        .content(
                                                                                                "{\"x\":9}")
                                                                                        .input(
                                                                                                Map
                                                                                                        .of(
                                                                                                                "x",
                                                                                                                9))
                                                                                        .metadata(
                                                                                                tool
                                                                                                        .getMetadata())
                                                                                        .build()
                                                                        : block)
                                                .toList()),
                        null);
        var items = replay(result);
        assertFalse(items.stream().anyMatch(ResponseInputItem::isReasoning));
        assertEquals(
                List.of("{\"x\":9}", "{\"x\":9}"),
                items.stream()
                        .filter(ResponseInputItem::isFunctionCall)
                        .map(item -> item.asFunctionCall().arguments())
                        .toList());
    }

    @Test
    void postReasoningRawThinkingMetadataRedactionInvalidatesSnapshot() {
        var response =
                TestSdkFixtures.reasoningResponse(
                        "summary", "opaque-review", "private reasoning content");
        Msg result =
                run(
                        response,
                        msg ->
                                msg.withContent(
                                        msg.getContent().stream()
                                                .map(
                                                        block -> {
                                                            if (!(block
                                                                    instanceof
                                                                    ThinkingBlock thinking))
                                                                return block;
                                                            var metadata =
                                                                    new java.util.HashMap<>(
                                                                            thinking.getMetadata());
                                                            metadata.remove(
                                                                    OpenAIOfficialConstants
                                                                            .MD_REASONING_TEXT);
                                                            return (ContentBlock)
                                                                    ThinkingBlock.builder()
                                                                            .thinking(
                                                                                    thinking
                                                                                            .getThinking())
                                                                            .metadata(metadata)
                                                                            .build();
                                                        })
                                                .toList()),
                        null);
        assertFalse(
                replay(result).stream().anyMatch(ResponseInputItem::isReasoning),
                "redacting raw reasoning metadata must not revive the provider's original content");
    }
}
