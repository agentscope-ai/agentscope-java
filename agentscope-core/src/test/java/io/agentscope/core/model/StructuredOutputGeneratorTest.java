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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.transport.HttpTransportException;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;
import reactor.test.publisher.TestPublisher;

class StructuredOutputGeneratorTest {
    private static final String NAME = "generate_structured_output";
    private static final List<Msg> INPUT = List.of(new UserMessage("Extract the city"));
    private static final ToolChoice FORCED = new ToolChoice.Specific(NAME);
    private static final ChatResponse VALID = tool(NAME, "{\"city\":\"Paris\"}");

    record City(@JsonProperty(required = true) String city) {}

    record Request(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {}

    private final List<Request> requests = new ArrayList<>();
    private final List<Flux<ChatResponse>> replies = new ArrayList<>();
    private int thinkingChecks;
    private boolean thinking = true;
    private boolean namedChoice = true;
    private final Model model =
            new Model() {
                @Override
                public Flux<ChatResponse> stream(
                        List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                    requests.add(new Request(messages, tools, options));
                    return ModelUtils.applyTimeoutAndRetry(
                            replies.remove(0), options, null, "test", "fake");
                }

                @Override
                public String getModelName() {
                    return "test";
                }

                @Override
                public boolean canDisableThinking(GenerateOptions options) {
                    thinkingChecks++;
                    return thinking && !Boolean.FALSE.equals(options.getEnableThinking());
                }

                @Override
                public boolean supportsToolChoiceSpecific() {
                    return namedChoice;
                }
            };

    @ParameterizedTest
    @ValueSource(strings = {"9007199254740993.25", "0.1234567890123456789", "1e-400"})
    void preservesDecimalPrecision(String literal) {
        record Price(BigDecimal amount) {}
        replies.add(Flux.just(tool(NAME, "{\"amount\":" + literal + "}")));
        var result = model.generateStructuredOutput(INPUT, Price.class).block();
        assertEquals(0, new BigDecimal(literal).compareTo(result.data().amount()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2147483648", "-2147483649", "1.0000000000000001", "1.5", "null"})
    void rejectsInvalidIntegers(String value) {
        record Count(@JsonProperty(required = true) int count) {}
        replies.add(Flux.just(tool(NAME, "{\"count\":" + value + "}")));
        var options = GenerateOptions.builder().toolChoice(FORCED).build();
        StepVerifier.create(model.generateStructuredOutput(INPUT, Count.class, options))
                .expectError(StructuredOutputException.class)
                .verify();
    }

    @Test
    void rejectsTwoIdlessParsedCalls() {
        var first = new ToolUseBlock("", NAME, Map.of("city", "Paris"));
        var second = new ToolUseBlock(null, NAME, Map.of("city", "Rome"));
        replies.add(Flux.just(ChatResponse.builder().content(List.of(first, second)).build()));
        var options = GenerateOptions.builder().toolChoice(FORCED).build();
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class, options))
                .expectError(StructuredOutputException.class)
                .verify();
    }

    @Test
    void rejectsConflictingToolNamesAcrossFragments() {
        replies.add(Flux.just(tool(NAME, "{\"city\":"), tool("__other", "\"Oslo\"}")));
        var options = GenerateOptions.builder().toolChoice(FORCED).build();
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class, options))
                .expectError(StructuredOutputException.class)
                .verify();
    }

    @Test
    void concurrentSubscribersKeepTheirOwnFragmentsAndFallbacks() {
        var calls = new AtomicInteger();
        Model shared =
                new Model() {
                    public String getModelName() {
                        return "fixture";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.deferContextual(
                                view -> {
                                    int n = view.get(Integer.class);
                                    calls.incrementAndGet();
                                    String json = "{\"city\":\"重庆😀-" + n + "\"}";
                                    if (tools.isEmpty()) return Flux.just(text(json));
                                    if (n % 2 == 0) return Flux.just(tool(NAME, "{"));
                                    int cut = n % json.length();
                                    return Flux.just(
                                                    tool(NAME, json.substring(0, cut)),
                                                    tool("__fragment__", json.substring(cut)))
                                            .publishOn(Schedulers.parallel());
                                });
                    }
                };
        var result = shared.generateStructuredOutput(INPUT, City.class);
        int count = 512;
        var completed =
                Flux.range(0, count)
                        .flatMap(
                                n ->
                                        result.contextWrite(ctx -> ctx.put(Integer.class, n))
                                                .subscribeOn(Schedulers.parallel())
                                                .doOnNext(
                                                        r ->
                                                                assertEquals(
                                                                        "重庆😀-" + n,
                                                                        r.data().city())),
                                32)
                        .count()
                        .block(Duration.ofSeconds(20));
        assertEquals((long) count, completed);
        assertEquals(count + count / 2, calls.get());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"city\":\"A\",\"city\":\"B\"}",
                "[]",
                "null",
                "{}",
                "{\"city\":true}",
                "{\"city\":null}",
                "{\"city\":1}",
                "{\"city\":\"A\"}x"
            })
    void refusesAmbiguousAndInvalidPromptResults(String json) {
        var options = GenerateOptions.builder().toolChoice(new ToolChoice.None()).build();
        replies.add(Flux.just(text(json)));
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class, options))
                .expectError(StructuredOutputException.class)
                .verify();
    }

    @Test
    void missingRequiredFieldExhaustsExactlyFourStrategies() {
        for (int i = 0; i < 3; i++) replies.add(Flux.just(tool(NAME, "{}")));
        replies.add(Flux.just(text("{}")));
        var options =
                GenerateOptions.builder()
                        .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                        .build();
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class, options))
                .expectError(StructuredOutputException.class)
                .verify();
        assertEquals(4, requests.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void invalidToolsReturnOnlyTheSuccessfulAttempt(boolean supportsThinking) {
        thinking = supportsThinking;
        replies.add(Flux.just(tool(NAME, "{")));
        replies.add(Flux.just(tool(NAME, "{")));
        var success = supportsThinking ? VALID : text("{\"city\":\"Paris\"}");
        replies.add(Flux.just(success));
        var result = model.generateStructuredOutput(INPUT, City.class).block();
        assertEquals(new City("Paris"), result.data());
        assertSame(success, result.rawResponse());
        assertEquals(
                supportsThinking ? Boolean.FALSE : null,
                requests.get(2).options().getEnableThinking());
        assertEquals(!supportsThinking, requests.get(2).tools().isEmpty());
    }

    @Test
    void overlappingSchemasDoNotShareAttempts() {
        record Count(@JsonProperty(required = true) int count) {}
        var gate = TestPublisher.<ChatResponse>create();
        replies.add(gate.flux());
        replies.add(Flux.just(tool(NAME, "{\"count\":2147483647}")));
        replies.add(Flux.empty());
        replies.add(Flux.just(text("{\"city\":\"Paris\"}")));
        thinking = false;
        var slow = model.generateStructuredOutput(INPUT, City.class).toFuture();
        var fast =
                model.generateStructuredOutput(INPUT, Count.class)
                        .subscribeOn(Schedulers.parallel())
                        .block(Duration.ofSeconds(5));
        assertEquals(Integer.MAX_VALUE, fast.data().count());
        gate.emit(tool(NAME, "{}"));
        assertEquals(new City("Paris"), slow.join().data());
        assertEquals(4, requests.size());
    }

    @Test
    void lazyAndIndependentPerSubscription() {
        replies.add(Flux.just(VALID));
        replies.add(Flux.just(VALID));
        var result = model.generateStructuredOutput(INPUT, City.class);
        assertTrue(requests.isEmpty());
        for (int i = 0; i < 2; i++) {
            StepVerifier.create(result)
                    .assertNext(
                            response -> {
                                assertEquals(new City("Paris"), response.data());
                                assertSame(VALID, response.rawResponse());
                            })
                    .verifyComplete();
            assertEquals(FORCED, requests.get(i).options().getToolChoice());
            assertEquals(0, thinkingChecks);
        }
    }

    @Test
    void fallsBackInOrderAndRestoresOptionsForJsonPrompt() {
        replies.add(Flux.just(tool("unrelated", "{\"city\":\"Paris\"}")));
        replies.add(Flux.just(tool(NAME, "{\"city\":42}")));
        replies.add(Flux.just(tool(NAME, "{\"city\":")));
        replies.add(Flux.just(text("{\"city\":"), text("\"Lyon\"}")));
        var options =
                GenerateOptions.builder()
                        .enableThinking(true)
                        .additionalBodyParam("custom", 7)
                        .build();
        var result = model.generateStructuredOutput(INPUT, City.class, options).block();
        assertEquals(new City("Lyon"), result.data());
        assertEquals(4, requests.size());
        assertEquals(1, thinkingChecks);
        assertEquals(FORCED, requests.get(0).options().getToolChoice());
        assertInstanceOf(ToolChoice.Auto.class, requests.get(1).options().getToolChoice());
        assertEquals(FORCED, requests.get(2).options().getToolChoice());
        for (int i = 0; i < 3; i++) {
            var request = requests.get(i);
            assertEquals(NAME, request.tools().get(0).getName());
            assertEquals(INPUT, request.messages());
            assertEquals(i != 2, request.options().getEnableThinking());
        }
        var last = requests.get(3);
        assertTrue(last.tools().isEmpty());
        assertNull(last.options().getToolChoice());
        assertTrue(last.messages().get(1).getTextContent().contains("city"));
        assertTrue(last.options().getEnableThinking());
        var defaults = GenerateOptions.builder().toolChoice(FORCED).build();
        assertNull(GenerateOptions.mergeOptions(last.options(), defaults).getToolChoice());
        assertSame(FORCED, GenerateOptions.mergeOptions(options, defaults).getToolChoice());
        assertTrue(options.getEnableThinking());
        assertNull(options.getToolChoice());
        requests.forEach(r -> assertEquals(7, r.options().getAdditionalBodyParams().get("custom")));
    }

    @Test
    void skipsUnsupportedThinkingAndRejectsTruncatedToolAndText() {
        thinking = false;
        replies.add(Flux.just(VALID, ChatResponse.builder().finishReason("length").build()));
        replies.add(Flux.just(VALID, ChatResponse.builder().finishReason("MAX_TOKENS").build()));
        replies.add(
                Flux.just(
                        text("{\"city\":\"Paris\"}"),
                        ChatResponse.builder()
                                .finishReason("incomplete")
                                .metadata(
                                        Map.of(
                                                "openai.response.incomplete_reason",
                                                "max_output_tokens"))
                                .build()));
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class))
                .expectErrorMatches(
                        e ->
                                e instanceof StructuredOutputException
                                        && e.getMessage().contains("truncated"))
                .verify();
        assertEquals(3, requests.size());
        assertTrue(requests.get(2).tools().isEmpty());
    }

    @Test
    void combinesToolFragmentsAndKeepsUsageAndMetadata() {
        namedChoice = false;
        var usage = new ChatUsage(8, 4, 0.2);
        replies.add(
                Flux.just(
                        tool(NAME, "{\"city\":"),
                        tool(NAME, "\"Rome\"}"),
                        ChatResponse.builder()
                                .usage(usage)
                                .metadata(Map.of("key", "value"))
                                .finishReason("stop")
                                .build()));
        var result = model.generateStructuredOutput(INPUT, City.class).block();
        assertEquals(new City("Rome"), result.data());
        assertInstanceOf(ToolChoice.Auto.class, requests.get(0).options().getToolChoice());
        assertSame(usage, result.rawResponse().getUsage());
        assertEquals("stop", result.rawResponse().getFinishReason());
        assertEquals("value", result.rawResponse().getMetadata().get("key"));
        assertEquals(2, result.rawResponse().getContent().size());
    }

    @Test
    void explicitChoiceBypassesFallback() {
        replies.add(Flux.empty());
        var options = GenerateOptions.builder().toolChoice(new ToolChoice.Required()).build();
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class, options))
                .expectError(StructuredOutputException.class)
                .verify();
        assertEquals(1, requests.size());
        assertSame(options.getToolChoice(), requests.get(0).options().getToolChoice());
    }

    @Test
    void explicitNoneRequiresOneCompleteJsonObject() {
        replies.add(Flux.just(text("{\"city\":\"Paris\"} {}")));
        var options = GenerateOptions.builder().toolChoice(new ToolChoice.None()).build();
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class, options))
                .expectError(StructuredOutputException.class)
                .verify();
        assertTrue(requests.get(0).tools().isEmpty());
        assertSame(options.getToolChoice(), requests.get(0).options().getToolChoice());
    }

    @Test
    void retriesTransientFailuresWithinOneStrategyWithoutMultiplyingAttempts() {
        AtomicInteger attempts = new AtomicInteger();
        var timeout = new java.util.concurrent.TimeoutException();
        replies.add(
                Flux.defer(
                        () ->
                                attempts.incrementAndGet() == 2
                                        ? Flux.just(VALID)
                                        : Flux.error(timeout)));
        var options =
                GenerateOptions.builder()
                        .executionConfig(
                                ExecutionConfig.builder()
                                        .maxAttempts(2)
                                        .initialBackoff(Duration.ofMillis(1))
                                        .retryOn(ExecutionConfig.RETRYABLE_ERRORS)
                                        .build())
                        .build();
        assertEquals(
                new City("Paris"),
                model.generateStructuredOutput(INPUT, City.class, options).block().data());
        assertEquals(2, attempts.get());
        replies.add(
                Flux.defer(
                        () -> {
                            attempts.incrementAndGet();
                            return Flux.error(timeout);
                        }));
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class, options))
                .expectErrorMatches(e -> e == timeout || e.getCause() == timeout)
                .verify();
        assertEquals(4, attempts.get());
        assertEquals(2, requests.size());
    }

    static final class ProviderError extends ModelException implements ModelHttpException {
        ProviderError(String message) {
            super(message);
        }

        @Override
        public Integer getStatusCode() {
            return 400;
        }
    }

    @Test
    void fallsBackOnlyForRejectedToolChoice() {
        replies.add(Flux.error(new ProviderError("Unsupported tool_choice")));
        replies.add(Flux.just(VALID));
        assertEquals(
                new City("Paris"),
                model.generateStructuredOutput(INPUT, City.class).block().data());
        assertInstanceOf(ToolChoice.Auto.class, requests.get(1).options().getToolChoice());
        var invalid = new ProviderError("Invalid model");
        replies.add(Flux.error(invalid));
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class))
                .expectErrorMatches(e -> e == invalid)
                .verify();
        assertEquals(3, requests.size());
    }

    @Test
    void handlesOneProviderWrapperWithoutOverridingTheOuterStatus() {
        var rejected = new ProviderError("Unsupported tool_choice");
        replies.add(Flux.error(new ModelException("Provider call failed", rejected)));
        replies.add(Flux.just(VALID));
        assertEquals(
                new City("Paris"),
                model.generateStructuredOutput(INPUT, City.class).block().data());
        assertInstanceOf(ToolChoice.Auto.class, requests.get(1).options().getToolChoice());

        var limited = new HttpTransportException("Rate limit", 429, null, rejected);
        replies.add(Flux.error(limited));
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class))
                .expectErrorMatches(error -> error == limited)
                .verify();
        assertEquals(3, requests.size());
    }

    @Test
    void cancellationStopsTheActiveFallback() {
        var first = TestPublisher.<ChatResponse>create();
        var fallback = TestPublisher.<ChatResponse>create();
        replies.add(first.flux());
        replies.add(fallback.flux());
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class))
                .then(first::complete)
                .then(fallback::assertSubscribers)
                .thenCancel()
                .verify();
        fallback.assertCancelled();
        assertInstanceOf(ToolChoice.Auto.class, requests.get(1).options().getToolChoice());
        replies.add(Flux.error(new CancellationException()));
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class))
                .expectError(CancellationException.class)
                .verify();
        assertEquals(3, requests.size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"extract_city", "__extract_city"})
    void explicitNameMatchesBothSchemaAndResponse(String name) {
        var choice = new ToolChoice.Specific(name);
        replies.add(Flux.just(tool(choice.toolName(), "{\"city\":\"Oslo\"}")));
        var options = GenerateOptions.builder().toolChoice(choice).build();
        assertEquals(
                new City("Oslo"),
                model.generateStructuredOutput(INPUT, City.class, options).block().data());
        assertEquals(choice.toolName(), requests.get(0).tools().get(0).getName());
        assertSame(choice, requests.get(0).options().getToolChoice());
    }

    @ParameterizedTest
    @ValueSource(strings = {"__extract_city", "__fragment__"})
    void explicitNameKeepsIdlessContinuation(String name) {
        var options = GenerateOptions.builder().toolChoice(new ToolChoice.Specific(name)).build();
        var continuation =
                ToolUseBlock.builder().id("").name("__fragment__").content("\"Oslo\"}").build();
        replies.add(
                Flux.just(
                        tool(name, "{\"city\":"),
                        ChatResponse.builder().content(List.of(continuation)).build()));
        var response = model.generateStructuredOutput(INPUT, City.class, options).block();
        assertEquals(new City("Oslo"), response.data());
        assertSame(continuation, response.rawResponse().getContent().get(1));
    }

    @Test
    void wrongPlaceholderCannotSatisfyAnExplicitName() {
        replies.add(Flux.just(tool("__fragment__", "{\"city\":\"Oslo\"}")));
        var options =
                GenerateOptions.builder()
                        .toolChoice(new ToolChoice.Specific("__extract_city"))
                        .build();
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class, options))
                .expectError(StructuredOutputException.class)
                .verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "id"})
    void acceptsNameAndIdAfterAnInitialPlaceholder(String firstId) {
        var start =
                ToolUseBlock.builder()
                        .id(firstId)
                        .name("__fragment__")
                        .content("{\"city\":")
                        .build();
        replies.add(
                Flux.just(
                        ChatResponse.builder().content(List.of(start)).build(),
                        tool(NAME, "\"Oslo\"}")));
        var response = model.generateStructuredOutput(INPUT, City.class).block();
        assertEquals(new City("Oslo"), response.data());
        assertSame(start, response.rawResponse().getContent().get(0));
    }

    @Test
    void rejectsDistinctCallsEvenWhenTheCombinedArgumentsWouldBeValid() {
        var options = GenerateOptions.builder().toolChoice(FORCED).build();
        var second = ToolUseBlock.builder().id("other").name(NAME).content("\"Oslo\"}").build();
        replies.add(
                Flux.just(
                        tool(NAME, "{\"city\":"),
                        ChatResponse.builder().content(List.of(second)).build()));
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class, options))
                .expectError(StructuredOutputException.class)
                .verify();
    }

    @Test
    void rejectsMalformedArgumentsEvenWithIntactParsedInput() {
        var options = GenerateOptions.builder().toolChoice(FORCED).build();
        var call = new ToolUseBlock("id", NAME, Map.of("city", "Oslo"), "{\"city\":", null);
        replies.add(Flux.just(ChatResponse.builder().content(List.of(call)).build()));
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class, options))
                .expectError(StructuredOutputException.class)
                .verify();
    }

    @Test
    void validatesOriginalToolJsonBeforeBinding() {
        record OptionalCity(String city) {}
        var options = GenerateOptions.builder().toolChoice(FORCED).build();
        replies.add(Flux.just(tool(NAME, "{\"city\":"), tool(NAME, "null}")));
        StepVerifier.create(model.generateStructuredOutput(INPUT, OptionalCity.class, options))
                .expectError(StructuredOutputException.class)
                .verify();
        replies.add(Flux.just(tool(NAME, "{}")));
        assertEquals(
                new OptionalCity(null),
                model.generateStructuredOutput(INPUT, OptionalCity.class, options).block().data());
    }

    @Test
    void laterStopCannotMaskTruncationEvenWhenJsonIsValid() {
        replies.add(
                Flux.just(
                        VALID,
                        ChatResponse.builder().finishReason("length").build(),
                        ChatResponse.builder().finishReason("stop").build()));
        var options = GenerateOptions.builder().toolChoice(FORCED).build();
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class, options))
                .expectErrorMatches(
                        e ->
                                e instanceof StructuredOutputException
                                        && e.getMessage().contains("truncated"))
                .verify();
    }

    @Test
    void outputLimitMetadataCanArriveWithALaterStop() {
        var incomplete = ChatResponse.builder().finishReason("incomplete").build();
        var stop =
                ChatResponse.builder()
                        .finishReason("stop")
                        .metadata(Map.of("openai.response.incomplete_reason", "max_output_tokens"))
                        .build();
        replies.add(Flux.just(VALID, incomplete, stop));
        var options = GenerateOptions.builder().toolChoice(FORCED).build();
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class, options))
                .expectError(StructuredOutputException.class)
                .verify();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = " \n\t ")
    void keepsFirstAvailableIdAndParsedArguments(String content) {
        var call = new ToolUseBlock("call", NAME, Map.of("city", "Berlin"), content, null);
        replies.add(
                Flux.just(
                        new ChatResponse(null, List.of(), null, Map.of("early", 1), null),
                        ChatResponse.builder().id("provider-id").content(List.of(call)).build()));
        var response = model.generateStructuredOutput(INPUT, City.class).block();
        assertEquals("provider-id", response.rawResponse().getId());
        assertEquals(1, response.rawResponse().getMetadata().get("early"));
        assertEquals(new City("Berlin"), response.data());
    }

    @Test
    void recognizesTransportRejectionButDoesNotSwitchOnRateLimit() {
        replies.add(
                Flux.error(
                        new HttpTransportException("Bad request", 422, "Unsupported TOOL_CHOICE")));
        replies.add(Flux.just(VALID));
        assertEquals(
                new City("Paris"),
                model.generateStructuredOutput(INPUT, City.class).block().data());
        assertInstanceOf(ToolChoice.Auto.class, requests.get(1).options().getToolChoice());
        var limited = new HttpTransportException("Rate limit", 429, "tool_choice");
        replies.add(Flux.error(limited));
        StepVerifier.create(model.generateStructuredOutput(INPUT, City.class))
                .expectErrorMatches(e -> e == limited)
                .verify();
        assertEquals(3, requests.size());
    }

    @Test
    void skipsRedundantForcedRetryWhenThinkingAlreadyDisabled() {
        replies.add(Flux.empty());
        replies.add(Flux.empty());
        replies.add(Flux.just(text("{\"city\":\"Paris\"}")));
        var options = GenerateOptions.builder().enableThinking(false).build();
        assertEquals(
                new City("Paris"),
                model.generateStructuredOutput(INPUT, City.class, options).block().data());
        assertEquals(3, requests.size());
        assertTrue(requests.get(2).tools().isEmpty());
    }

    @Test
    void rejectsEmptyInputBeforeCallingProvider() {
        StepVerifier.create(model.generateStructuredOutput(List.of(), City.class))
                .expectError(IllegalArgumentException.class)
                .verify();
        assertTrue(requests.isEmpty());
    }

    private static ChatResponse tool(String name, String json) {
        return ChatResponse.builder()
                .content(List.of(ToolUseBlock.builder().id("id").name(name).content(json).build()))
                .build();
    }

    private static ChatResponse text(String json) {
        return ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(json).build()))
                .build();
    }
}
