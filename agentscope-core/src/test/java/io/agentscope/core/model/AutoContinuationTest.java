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
package io.agentscope.core.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.accumulator.ReasoningContext;
import io.agentscope.core.formatter.ResponseFormat;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class AutoContinuationTest {
    private static final List<Msg> INPUT = List.of(new UserMessage("List two cities."));
    private static final GenerateOptions ON = GenerateOptions.builder().maxContinuations(1).build();

    private static class Fake extends ChatModelBase {
        final List<List<Msg>> requests = new ArrayList<>();
        final Function<Integer, Flux<ChatResponse>> replies;

        Fake(Function<Integer, Flux<ChatResponse>> replies) {
            this.replies = replies;
        }

        @Override
        public String getModelName() {
            return "fake";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            requests.add(List.copyOf(messages));
            return replies.apply(requests.size());
        }

        Flux<ChatResponse> run(GenerateOptions options) {
            return stream(INPUT, List.of(), options);
        }
    }

    private static ChatResponse part(String id, String text, String reason, int tokens) {
        return new ChatResponse(
                id,
                text.isEmpty() ? List.of() : List.of(TextBlock.builder().text(text).build()),
                tokens == 0 ? null : new ChatUsage(tokens, tokens, 1, 2, 3, 4, 0.5),
                Map.of(),
                reason);
    }

    private static String text(List<ChatResponse> frames) {
        StringBuilder result = new StringBuilder();
        frames.forEach(
                frame ->
                        frame.getContent()
                                .forEach(block -> result.append(((TextBlock) block).getText())));
        return result.toString();
    }

    @Test
    void schemaPromptMustNotResumeAsFreeText() {
        record Answer(String city) {}
        var model =
                new Fake(
                        n ->
                                n == 1
                                        ? Flux.just(part("id", "{\"city\":\"Ber", "length", 2))
                                        : Flux.just(part("other", "lin\"}", "stop", 2)));
        var options =
                GenerateOptions.builder().maxContinuations(1).stream(false)
                        .toolChoice(new ToolChoice.None())
                        .build();

        StepVerifier.create(model.generateStructuredOutput(INPUT, Answer.class, options))
                .expectError(StructuredOutputError.class)
                .verify();
        assertEquals(1, model.requests.size());
        assertEquals(1, options.getMaxContinuations());
    }

    @Test
    void zeroBudgetPreservesEvenAStructuredFrame() {
        ChatResponse truncated = part("id", "{", "length", 1);
        Fake model = new Fake(n -> Flux.just(truncated));
        GenerateOptions off =
                GenerateOptions.builder()
                        .maxContinuations(0)
                        .responseFormat(ResponseFormat.jsonObject())
                        .build();
        assertSame(truncated, model.run(off).single().block());
        assertEquals(1, model.requests.size());
    }

    @Test
    void callerChangesCannotReplaceToolsBetweenRequests() {
        ToolSchema tool = ToolSchema.builder().name("search").description("search").build();
        List<ToolSchema> caller = new ArrayList<>(List.of(tool));
        Fake model =
                new Fake(
                        n -> {
                            caller.clear();
                            return Flux.just(part("a", "A", "length", 1));
                        }) {
                    @Override
                    protected Flux<ChatResponse> nativePrefix(
                            List<Msg> history,
                            String partialText,
                            List<ToolSchema> tools,
                            GenerateOptions options) {
                        assertEquals(List.of(tool), tools);
                        assertThrows(UnsupportedOperationException.class, tools::clear);
                        return Flux.just(part("b", "B", "stop", 1));
                    }
                };
        assertEquals("AB", text(model.stream(INPUT, caller, ON).collectList().block()));
    }

    @Test
    void nativePrefixRoutesOnlyFollowUpsAndUsesTheWholeAnswer() {
        List<String> routes = new ArrayList<>();
        Fake model =
                new Fake(
                        n -> {
                            routes.add("/chat");
                            return Flux.just(part("first", "A", "length", 1));
                        }) {
                    @Override
                    protected Flux<ChatResponse> nativePrefix(
                            List<Msg> history,
                            String partialText,
                            List<ToolSchema> tools,
                            GenerateOptions options) {
                        assertEquals(INPUT, history);
                        assertTrue(tools.isEmpty());
                        assertEquals(2, options.getMaxContinuations());
                        routes.add("/beta?prefix=" + partialText);
                        return Flux.just(
                                part("more", partialText.equals("A") ? "B" : "C", "length", 1));
                    }
                };
        GenerateOptions twice = GenerateOptions.builder().maxContinuations(2).build();
        for (int i = 0; i < 2; i++) {
            assertEquals("ABC", text(model.run(twice).collectList().block()));
        }
        assertEquals(
                List.of(
                        "/chat",
                        "/beta?prefix=A",
                        "/beta?prefix=AB",
                        "/chat",
                        "/beta?prefix=A",
                        "/beta?prefix=AB"),
                routes);
    }

    @Test
    void unsupportedNativePrefixFallsBackToGenericTurn() {
        Fake model =
                new Fake(
                        n ->
                                Flux.just(
                                        n == 1
                                                ? part("1", "A", "length", 1)
                                                : part("2", "B", "stop", 1))) {
                    @Override
                    protected Flux<ChatResponse> nativePrefix(
                            List<Msg> history,
                            String partialText,
                            List<ToolSchema> tools,
                            GenerateOptions options) {
                        return super.nativePrefix(history, partialText, tools, options);
                    }
                };
        assertEquals("AB", text(model.run(ON).collectList().block()));
        assertEquals("A", model.requests.get(1).get(1).getTextContent());
        assertEquals(MsgRole.USER, model.requests.get(1).get(2).getRole());
    }

    @Test
    void structuredErrorUsesTheRequiredDeveloperBase() {
        assertEquals(
                io.agentscope.core.exception.DeveloperOrientedException.class,
                StructuredOutputError.class.getSuperclass());
    }

    @Test
    void disabledIsTransparentAndAnExplicitZeroOverridesDefaults() {
        ChatResponse original = part("id", "Paris", "length", 1);
        Fake m = new Fake(n -> Flux.just(original));
        assertSame(original, m.run(null).single().block());
        assertSame(original, m.run(GenerateOptions.builder().build()).single().block());
        GenerateOptions off = GenerateOptions.builder().maxContinuations(0).build();
        assertSame(original, m.run(GenerateOptions.mergeOptions(off, ON)).single().block());
        assertEquals(
                1,
                GenerateOptions.mergeOptions(GenerateOptions.builder().build(), ON)
                        .getMaxContinuations());
        assertThrows(
                IllegalArgumentException.class,
                () -> GenerateOptions.builder().maxContinuations(-1).build());
    }

    @Test
    void aggregatesFinalUsageSnapshotsAndPreservesIdentity() {
        Fake m =
                new Fake(
                        n ->
                                n == 1
                                        ? Flux.just(
                                                part("a", "Pa", null, 1),
                                                part("b", "ris", "length", 3),
                                                part("c", "", "", 4))
                                        : Flux.just(part("d", " and Rome", "stop", 6)));
        List<ChatResponse> out = m.run(ON).collectList().block();
        assertEquals("Paris and Rome", text(out));
        assertEquals(2, m.requests.size());
        assertEquals(1, INPUT.size());
        List<Msg> second = m.requests.get(1);
        assertEquals(3, second.size());
        assertEquals(MsgRole.ASSISTANT, second.get(1).getRole());
        assertEquals("Paris", second.get(1).getTextContent());
        assertEquals(MsgRole.USER, second.get(2).getRole());
        assertTrue(out.stream().allMatch(r -> "a".equals(r.getId())));
        assertTrue(
                out.subList(0, out.size() - 1).stream()
                        .allMatch(r -> r.getUsage() == null && r.getFinishReason() == null));
        ChatResponse last = out.get(out.size() - 1);
        assertEquals("stop", last.getFinishReason());
        assertEquals(new ChatUsage(10, 10, 2, 4, 6, 8, 1.0), last.getUsage());
    }

    @Test
    void budgetPerSubscriptionAndNonStreaming() {
        Fake m = new Fake(n -> Flux.just(part("r", "x", "MAX_TOKENS", 1)));
        Flux<ChatResponse> stream =
                m.run(GenerateOptions.builder().maxContinuations(2).stream(false).build());
        for (int i = 0; i < 2; i++) {
            ChatResponse result = stream.single().block();
            assertEquals("xxx", text(List.of(result)));
            assertEquals(1, result.getContent().size());
            assertEquals("MAX_TOKENS", result.getFinishReason());
            assertEquals(3, result.getUsage().getInputTokens());
        }
        assertEquals(6, m.requests.size());
        assertEquals(1, m.requests.get(3).size());
    }

    @Test
    void contextWindowUsesTheSharedLengthMapping() {
        Fake model = new Fake(n -> Flux.just(part("id", "x", "model_context_window_exceeded", 1)));
        assertEquals(
                FinishedReason.LENGTH,
                FinishReasons.normalize("model_context_window_exceeded", Map.of()));
        model.run(ON).blockLast();
        assertEquals(2, model.requests.size());
    }

    @Test
    void whitespaceIsNonEmptyAndPreserved() {
        Fake model =
                new Fake(
                        n ->
                                Flux.just(
                                        n == 1
                                                ? part("a", "  ", "length", 1)
                                                : part("b", "x", "stop", 1)));
        assertEquals("  x", text(model.run(ON).collectList().block()));
        assertEquals("  ", model.requests.get(1).get(1).getTextContent());
    }

    @Test
    void noContinuationForOtherStopsToolsOrEmptyContent() {
        for (String reason : List.of("stop", "content_filter", "unknown")) {
            Fake m = new Fake(n -> Flux.just(part("a", "x", reason, 1)));
            m.run(ON).blockLast();
            assertEquals(1, m.requests.size());
        }
        Fake blank = new Fake(n -> Flux.just(part("a", "", "length", 1)));
        blank.run(ON).blockLast();
        assertEquals(1, blank.requests.size());
        Fake tool =
                new Fake(
                        n ->
                                Flux.just(
                                        part("a", "x", null, 1),
                                        new ChatResponse(
                                                "a",
                                                List.of(new ToolUseBlock("t", "foo", Map.of())),
                                                null,
                                                Map.of(),
                                                null),
                                        part("a", "", "length", 2)));
        tool.run(ON).blockLast();
        assertEquals(1, tool.requests.size());
    }

    @Test
    void cancellationStopsBeforeNextAttempt() {
        Fake m = new Fake(n -> Flux.just(part("a", "x", "length", 1)));
        StepVerifier.create(m.run(ON))
                .expectNextMatches(frame -> text(List.of(frame)).equals("x"))
                .thenCancel()
                .verify();
        assertEquals(1, m.requests.size());
    }

    @Test
    void errorsAreNotSilentlyTreatedAsSuccess() {
        Fake first = new Fake(n -> Flux.error(new ModelException("down")));
        StepVerifier.create(first.run(ON)).expectErrorMessage("down").verify();
        Fake second =
                new Fake(
                        n ->
                                n == 1
                                        ? Flux.just(part("a", "a", "length", 2))
                                        : Flux.concat(
                                                Flux.just(part("b", "b", null, 1)),
                                                Flux.error(new ModelException("down"))));
        List<ChatResponse> out = second.run(ON).collectList().block();
        assertEquals("ab", text(out));
        ChatResponse tail = out.get(out.size() - 1);
        assertEquals("length", tail.getFinishReason());
        assertEquals(true, tail.getMetadata().get("continuation_failed"));
        assertEquals(3, tail.getUsage().getOutputTokens());
    }

    @Test
    void structuredTruncationFailsAndExplicitInputIsNotRewritten() {
        Fake m = new Fake(n -> Flux.just(part("a", "{", "length", 1)));
        StepVerifier.create(
                        m.run(
                                GenerateOptions.builder()
                                        .maxContinuations(1)
                                        .responseFormat(ResponseFormat.jsonObject())
                                        .build()))
                .thenConsumeWhile(r -> true)
                .expectError(StructuredOutputError.class)
                .verify();
        assertEquals(1, m.requests.size());
        m.run(
                        GenerateOptions.builder()
                                .maxContinuations(1)
                                .additionalBodyParam("input", "raw")
                                .build())
                .blockLast();
        assertEquals(2, m.requests.size());
    }

    @Test
    void structuredOutputIsNotReleasedBeforeTheTruncationCheck() {
        Fake model = new Fake(n -> Flux.just(part("a", "{", "length", 1)));
        StepVerifier.create(
                        model.run(
                                GenerateOptions.builder()
                                        .maxContinuations(1)
                                        .responseFormat(ResponseFormat.jsonObject())
                                        .additionalBodyParam("messages", List.of())
                                        .build()))
                .expectError(StructuredOutputError.class)
                .verify();
        assertEquals(1, model.requests.size());
    }

    @Test
    void wireTextFormatAndUsageFramesReachTheAgentAsOneAnswer() {
        Fake m =
                new Fake(
                        n ->
                                n == 1
                                        ? Flux.just(
                                                new ChatResponse(
                                                        null,
                                                        part("a", "Paris", null, 0).getContent(),
                                                        null,
                                                        Map.of(
                                                                "openai.response.incomplete_reason",
                                                                "max_output_tokens"),
                                                        "incomplete"),
                                                part("b", "", null, 2))
                                        : Flux.just(part("c", " and Rome", "stop", 3)));
        ReasoningContext context = new ReasoningContext("test");
        List<ChatResponse> frames =
                m.run(
                                GenerateOptions.builder()
                                        .maxContinuations(1)
                                        .additionalBodyParam(
                                                "response_format", Map.of("type", "text"))
                                        .build())
                        .doOnNext(context::processChunk)
                        .collectList()
                        .block();
        assertTrue(
                frames.stream()
                        .allMatch(
                                frame ->
                                        frame.getId() != null
                                                && frame.getId().equals(frames.get(0).getId())));
        Msg result = context.buildFinalMessage();
        assertEquals("Paris and Rome", result.getTextContent());
        assertEquals(5, context.getChatUsage().getOutputTokens());
        assertFalse(result.getMetadata().containsKey(MessageMetadataKeys.OUTPUT_LIMIT_REACHED));
        assertFalse(result.getMetadata().containsKey("openai.response.incomplete_reason"));
    }

    @Test
    void emptyOrFailedFollowUpPreservesProviderTruncation() {
        String key = "openai.response.incomplete_reason";
        ChatResponse first =
                new ChatResponse(
                        "a",
                        part("a", "x", null, 0).getContent(),
                        null,
                        Map.of(key, "max_output_tokens"),
                        "incomplete");
        for (Flux<ChatResponse> next :
                List.of(
                        Flux.<ChatResponse>empty(),
                        Flux.<ChatResponse>error(new ModelException("down")),
                        Flux.just(part("b", "", "stop", 1)))) {
            Fake model = new Fake(n -> n == 1 ? Flux.just(first) : next);
            ChatResponse last = model.run(ON).blockLast();
            assertEquals("incomplete", last.getFinishReason());
            assertEquals("max_output_tokens", last.getMetadata().get(key));
            assertEquals(true, last.getMetadata().get("continuation_failed"));
            assertEquals(2, model.requests.size());
        }
    }

    @Test
    void continueMixedTextWithoutReplayingThinkingOrFilteredOutput() {
        Fake mixed =
                new Fake(
                        n ->
                                Flux.just(
                                        new ChatResponse(
                                                "a",
                                                List.of(
                                                        ThinkingBlock.builder()
                                                                .thinking("plan")
                                                                .build(),
                                                        TextBlock.builder().text("x").build()),
                                                null,
                                                null,
                                                "length")));
        mixed.run(ON).blockLast();
        assertEquals(2, mixed.requests.size());
        assertEquals("x", mixed.requests.get(1).get(1).getTextContent());
        assertEquals(1, mixed.requests.get(1).get(1).getContent().size());
        Fake filtered =
                new Fake(
                        n ->
                                Flux.just(
                                        new ChatResponse(
                                                "a",
                                                part("a", "x", null, 0).getContent(),
                                                null,
                                                Map.of(
                                                        "openai.response.incomplete_reason",
                                                        "content_filter"),
                                                "incomplete")));
        filtered.run(ON).blockLast();
        assertEquals(1, filtered.requests.size());
    }

    @Test
    void doNotTurnProgrammingErrorsIntoSuccessfulCompletions() {
        Fake m =
                new Fake(
                        n ->
                                n == 1
                                        ? Flux.just(part("a", "x", "length", 1))
                                        : Flux.error(
                                                new IllegalArgumentException("bad configuration")));
        StepVerifier.create(m.run(ON))
                .expectNextCount(1)
                .expectErrorMessage("bad configuration")
                .verify();
    }

    @Test
    void optionsRoundTripWithoutChangingTheDefaultWireShape() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        assertFalse(mapper.valueToTree(GenerateOptions.builder().build()).has("maxContinuations"));
        assertEquals(
                1,
                mapper.readValue(mapper.writeValueAsBytes(ON), GenerateOptions.class)
                        .getMaxContinuations());
    }

    @Test
    void responsesSchemaTruncationSurvivesBlankUsageTrailer() {
        Fake m = new Fake(n -> Flux.just(part("a", "{", "length", 1), part("a", "", " ", 2)));
        GenerateOptions schema =
                GenerateOptions.builder()
                        .maxContinuations(1)
                        .additionalBodyParam(
                                "text", Map.of("format", Map.of("type", "json_schema")))
                        .build();
        StepVerifier.create(m.run(schema)).expectError(StructuredOutputError.class).verify();
        assertEquals(1, m.requests.size());
    }

    @Test
    void continuationAliasFromPr5017() {
        Fake m =
                new Fake(
                        n ->
                                n == 1
                                        ? Flux.just(part("a", "Paris", "CONTINUATION", 1))
                                        : Flux.just(part("b", " and Rome", "stop", 2)));
        assertEquals(FinishedReason.LENGTH, FinishReasons.normalize("CONTINUATION", Map.of()));
        assertEquals("Paris and Rome", text(m.run(ON).collectList().block()));
        assertEquals(2, m.requests.size());
    }
}
