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
package io.agentscope.core.embedding;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.alibaba.dashscope.utils.Constants;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.core.ClientOptions;
import io.agentscope.core.embedding.dashscope.DashScopeMultiModalEmbedding;
import io.agentscope.core.embedding.dashscope.DashScopeTextEmbedding;
import io.agentscope.core.embedding.ollama.OllamaTextEmbedding;
import io.agentscope.core.embedding.openai.OpenAITextEmbedding;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.extensions.model.ollama.OllamaHttpClient;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

@Tag("unit")
class CachingEmbeddingModelTest {

    private static final TextBlock TEXT = text(" Café ");
    private static final EmbeddingUsage USAGE = new EmbeddingUsage(5, 5, 0.4);

    @TempDir Path directory;
    private final FakeModel provider = new FakeModel("test", 2);

    @Test
    void defersProviderUntilMissAndNeverReplaysUsage() {
        FileEmbeddingCache cache = new FileEmbeddingCache(directory);
        var cached = new CachingEmbeddingModel(provider, cache, Map.of());
        assertEquals("test", cached.getModelName());
        assertEquals(2, cached.getDimensions());
        Mono<EmbeddingResponse> request = cached.embed(TEXT);
        assertEquals(0, provider.calls.get());

        EmbeddingResponse miss = request.block();
        assertSame(USAGE, miss.getUsage());
        assertFalse(miss.isCacheHit());
        miss.getEmbedding()[0] = 77;

        EmbeddingResponse hit = request.block();
        assertArrayEquals(new double[] {1, 2}, hit.getEmbedding());
        assertTrue(hit.isCacheHit());
        assertTrue(hit.getUsage().isCacheHit());
        assertEquals(0, hit.getUsage().getInputTokens());
        assertEquals(0, hit.getUsage().getTotalTokens());
        assertEquals(0, hit.getUsage().getTime());
        assertEquals(1, provider.calls.get());
        assertEquals(1, provider.subscriptions.get());

        cache.remove(cached.cacheKey(TEXT).orElseThrow()).block();
        assertFalse(request.block().isCacheHit());
        assertEquals(2, provider.calls.get());
    }

    @Test
    void returnsMismatchedProviderResponseWithoutCachingIt() {
        FileEmbeddingCache cache = new FileEmbeddingCache(directory);
        var cached = new CachingEmbeddingModel(provider, cache, Map.of());
        EmbeddingResponse mismatch = new EmbeddingResponse(new double[] {9}, USAGE);
        provider.result = Mono.just(mismatch);
        assertSame(mismatch, cached.embed(TEXT).block());
        assertNull(cache.retrieve(cached.cacheKey(TEXT).orElseThrow()).block());

        EmbeddingResponse recovered = new EmbeddingResponse(new double[] {1, 2}, USAGE);
        provider.result = Mono.just(recovered);
        assertSame(recovered, cached.embed(TEXT).block());
        assertTrue(cached.embed(TEXT).block().isCacheHit());
        assertEquals(2, provider.calls.get());
    }

    @Test
    void replacesCachedVectorWithWrongDimensionsOnMiss() {
        FileEmbeddingCache cache = new FileEmbeddingCache(directory);
        var cached = new CachingEmbeddingModel(provider, cache, Map.of());
        cache.store(cached.cacheKey(TEXT).orElseThrow(), new double[] {9}).block();

        assertSame(USAGE, cached.embed(TEXT).block().getUsage());
        EmbeddingResponse hit = cached.embed(TEXT).block();
        assertTrue(hit.isCacheHit());
        assertArrayEquals(new double[] {1, 2}, hit.getEmbedding());
        assertEquals(1, provider.calls.get());
    }

    @Test
    void cachesVectorsWhenDimensionsAreUnspecified() {
        var unspecified = new FakeModel("test", -1);
        var cached = model(unspecified, Map.of());
        assertFalse(cached.embed(TEXT).block().isCacheHit());
        assertTrue(cached.embed(TEXT).block().isCacheHit());
        assertEquals(1, unspecified.calls.get());
    }

    @Test
    void distinguishesMissingAndRealZeroUsageFromCacheHitsAndReadsLegacyJson() throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        String legacy = "{\"inputTokens\":0,\"totalTokens\":0,\"time\":0.0}";
        EmbeddingUsage zero = mapper.readValue(legacy, EmbeddingUsage.class);
        assertFalse(zero.isCacheHit());
        assertEquals(mapper.readTree(legacy), mapper.valueToTree(zero));
        assertFalse(EmbeddingUsage.builder().build().isCacheHit());
        var cached = model(provider, Map.of());
        provider.result = Mono.just(new EmbeddingResponse(new double[] {1, 2}, null));
        EmbeddingResponse miss = cached.embed(TEXT).block();
        assertNull(miss.getUsage());
        assertFalse(miss.isCacheHit());
        EmbeddingUsage hit = cached.embed(TEXT).block().getUsage();
        assertTrue(
                mapper.readValue(mapper.writeValueAsBytes(hit), EmbeddingUsage.class).isCacheHit());
    }

    @Test
    void hashesCanonicalJsonAndSnapshotsNestedParameters() throws Exception {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("z", 42);
        options.put("a", "query");
        var cached = model(provider, Map.of("options", options, "endpoint", "local"));
        options.clear();
        String json =
                "{\"block\":{\"text\":\" Café \",\"type\":\"text\"},"
                    + "\"dimensions\":2,\"model\":\"test\","
                    + "\"parameters\":{\"endpoint\":\"local\",\"options\":{\"a\":\"query\",\"z\":42}},"
                    + "\"provider\":\""
                        + FakeModel.class.getName()
                        + "\"}";
        String digest =
                HexFormat.of()
                        .formatHex(
                                MessageDigest.getInstance("SHA-256")
                                        .digest(json.getBytes(StandardCharsets.UTF_8)));
        assertEquals(digest, cached.cacheKey(TEXT).orElseThrow());
        assertFalse(cached.embed(TEXT).block().isCacheHit());

        options.put("a", "query");
        options.put("z", 42);
        var reopened = model(provider, Map.of("endpoint", "local", "options", options));
        assertTrue(reopened.embed(TEXT).block().isCacheHit());
        assertEquals(1, provider.calls.get());
    }

    @Test
    void separatesExactContentModelsDimensionsDeploymentsAndSettings() {
        Map<String, String> parameters = Map.of("endpoint", "one", "task", "query");
        var cached = model(provider, parameters);
        cached.embed(TEXT).block();
        assertFalse(cached.embed(text("Café")).block().isCacheHit());
        assertFalse(model(new FakeModel("other", 2), parameters).embed(TEXT).block().isCacheHit());
        assertFalse(model(new FakeModel("test", -1), parameters).embed(TEXT).block().isCacheHit());
        assertFalse(
                model(provider, Map.of("endpoint", "two", "task", "query"))
                        .embed(TEXT)
                        .block()
                        .isCacheHit());
        assertFalse(
                model(provider, Map.of("endpoint", "one", "task", "document"))
                        .embed(TEXT)
                        .block()
                        .isCacheHit());
        assertTrue(cached.embed(TEXT).block().isCacheHit());
    }

    @Test
    void isolatesOllamaServersSharingAModelNameAndCacheDirectory() throws IOException {
        try (var a = new MockWebServer();
                var b = new MockWebServer()) {
            a.enqueue(new MockResponse().setBody("{\"embeddings\":[[1,0]]}"));
            b.enqueue(new MockResponse().setBody("{\"embeddings\":[[0,1]]}"));
            var first = new OllamaTextEmbedding(a.url("/").toString(), "same", -1, null);
            var second = new OllamaTextEmbedding(b.url("/").toString(), "same", -1, null);
            Duration timeout = Duration.ofSeconds(10);

            var left = model(first, Map.of()).embed(TEXT).block(timeout);
            var right = model(second, Map.of()).embed(TEXT).block(timeout);
            assertFalse(left.isCacheHit());
            assertFalse(right.isCacheHit());
            assertArrayEquals(new double[] {1, 0}, left.getEmbedding());
            assertArrayEquals(new double[] {0, 1}, right.getEmbedding());
            assertTrue(model(second, Map.of()).embed(TEXT).block(timeout).isCacheHit());
            assertEquals(1, a.getRequestCount());
            assertEquals(1, b.getRequestCount());
        }
    }

    @Test
    void builtInEndpointsAreIndependentOfCallerParameters() {
        assertEndpoints(
                url -> new OllamaTextEmbedding(url, "same", -1, null),
                OllamaHttpClient.DEFAULT_BASE_URL);
        assertEndpoints(
                url -> new OpenAITextEmbedding("test", "same", 2, null, url),
                ClientOptions.PRODUCTION_URL);
        assertEndpoints(
                url -> new DashScopeTextEmbedding("test", "same", 2, null, url),
                Constants.baseHttpApiUrl);
        assertEndpoints(
                url -> new DashScopeMultiModalEmbedding("test", "same", 2, null, url),
                Constants.baseHttpApiUrl);
    }

    private void assertEndpoints(Function<String, EmbeddingModel> factory, String defaultUrl) {
        Map<String, String> parameters = Map.of("endpoint", "shared");
        var a = model(factory.apply("https://example.test/a"), parameters);
        var b = model(factory.apply("https://example.test/b"), parameters);
        assertNotEquals(a.cacheKey(TEXT), b.cacheKey(TEXT));
        assertEquals(
                model(factory.apply(null), parameters).cacheKey(TEXT),
                model(factory.apply(defaultUrl), parameters).cacheKey(TEXT));
    }

    @Test
    void normalizesOpenAiEndpointWithoutKeyingOnCredentials() {
        try (var a = new OpenAITextEmbedding("one", "same", 2, null, "https://example.test/v1");
                var b =
                        new OpenAITextEmbedding(
                                "two", "same", 2, null, "https://example.test/v1/")) {
            assertEquals(model(a, Map.of()).cacheKey(TEXT), model(b, Map.of()).cacheKey(TEXT));
        }
    }

    @Test
    void keysInlineMediaByTypeMimeAndContentAndBypassesMutableReferences() {
        var cached = model(provider, Map.of());
        Base64Source inline = new Base64Source("image/png", "QQ==");
        ImageBlock image = new ImageBlock(inline);
        assertFalse(cached.embed(image).block().isCacheHit());
        assertTrue(cached.embed(new ImageBlock(inline)).block().isCacheHit());
        assertNotEquals(
                cached.cacheKey(image),
                cached.cacheKey(new ImageBlock(new Base64Source("image/jpeg", "QQ=="))));
        assertNotEquals(
                cached.cacheKey(image),
                cached.cacheKey(new ImageBlock(new Base64Source("image/png", "Qg=="))));
        assertNotEquals(
                cached.cacheKey(image),
                cached.cacheKey(ImageBlock.builder().source(inline).maxPixels(1024).build()));
        DataBlock data = DataBlock.builder().source(inline).name("one").build();
        assertFalse(cached.embed(data).block().isCacheHit());
        assertTrue(
                cached.embed(DataBlock.builder().source(inline).name("two").build())
                        .block()
                        .isCacheHit());

        ImageBlock url = new ImageBlock(new URLSource("https://example.com/image"));
        assertTrue(cached.cacheKey(url).isEmpty());
        cached.embed(url).block();
        cached.embed(url).block();
        assertEquals(4, provider.calls.get());
    }

    @Test
    void cachesInlineAudioAndVideoAcrossReopenedCaches() {
        Base64Source audio = new Base64Source("audio/wav", "QQ==");
        Base64Source video = new Base64Source("video/mp4", "Qg==");
        var cached = model(provider, Map.of());
        assertFalse(cached.embed(new AudioBlock(audio)).block().isCacheHit());
        assertFalse(cached.embed(new VideoBlock(video)).block().isCacheHit());

        var reopened = model(provider, Map.of());
        assertTrue(reopened.embed(new AudioBlock(audio)).block().isCacheHit());
        assertTrue(reopened.embed(new VideoBlock(video)).block().isCacheHit());
        assertEquals(2, provider.calls.get());
        assertNotEquals(
                cached.cacheKey(new AudioBlock(audio)),
                cached.cacheKey(DataBlock.builder().source(audio).build()));
        assertNotEquals(
                cached.cacheKey(new VideoBlock(video)),
                cached.cacheKey(DataBlock.builder().source(video).build()));
        assertNotEquals(
                cached.cacheKey(new AudioBlock(audio)),
                cached.cacheKey(new AudioBlock(new Base64Source("audio/mpeg", "QQ=="))));
        assertNotEquals(
                cached.cacheKey(new AudioBlock(audio)),
                cached.cacheKey(new AudioBlock(new Base64Source("audio/wav", "Qg=="))));
        assertNotEquals(
                cached.cacheKey(new VideoBlock(video)),
                cached.cacheKey(new VideoBlock(new Base64Source("video/webm", "Qg=="))));
        assertNotEquals(
                cached.cacheKey(new VideoBlock(video)),
                cached.cacheKey(new VideoBlock(new Base64Source("video/mp4", "QQ=="))));
    }

    @Test
    void separatesVideoSamplingSettings() {
        var cached = model(provider, Map.of());
        var source = new Base64Source("video/mp4", "QQ==");
        var key = cached.cacheKey(new VideoBlock(source)).orElseThrow();
        for (VideoBlock variant :
                List.of(
                        VideoBlock.builder().source(source).fps(1.0f).build(),
                        VideoBlock.builder().source(source).maxFrames(16).build(),
                        VideoBlock.builder().source(source).minPixels(1024).build(),
                        VideoBlock.builder().source(source).maxPixels(4096).build(),
                        VideoBlock.builder().source(source).totalPixels(8192).build())) {
            assertNotEquals(key, cached.cacheKey(variant).orElseThrow());
        }
    }

    @Test
    void bypassesAudioAndVideoUrls() {
        var cached = model(provider, Map.of());
        for (ContentBlock block :
                List.of(
                        new AudioBlock(new URLSource("https://example.test/audio.wav")),
                        new VideoBlock(new URLSource("https://example.test/video.mp4")))) {
            assertTrue(cached.cacheKey(block).isEmpty());
            cached.embed(block).block();
            cached.embed(block).block();
        }
        assertEquals(4, provider.calls.get());
    }

    @Test
    void directoryIterationFailureAfterPublicationPreservesTheProviderResponse() {
        Path path = directory.resolve("cache");
        var cache = new FileEmbeddingCache(path, 1, null);
        var cached = new CachingEmbeddingModel(provider, cache, Map.of());
        var response = new EmbeddingResponse(new double[] {1, 2}, USAGE);
        provider.result = Mono.just(response);
        IOException failure = new IOException("scan failed");
        AtomicInteger scans = new AtomicInteger();
        var immediate = Schedulers.immediate();
        try (var schedulers = mockStatic(Schedulers.class, CALLS_REAL_METHODS);
                var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            schedulers.when(Schedulers::boundedElastic).thenReturn(immediate);
            // A failing filter makes the JDK wrap the I/O error during iteration.
            files.when(() -> Files.newDirectoryStream(path, "*.emb"))
                    .thenAnswer(
                            ignored ->
                                    path.getFileSystem()
                                            .provider()
                                            .newDirectoryStream(
                                                    path,
                                                    entry -> {
                                                        scans.incrementAndGet();
                                                        throw failure;
                                                    }));
            assertSame(response, cached.embed(TEXT).block());
            assertEquals(1, scans.get());
            StepVerifier.create(cache.clear())
                    .expectErrorMatches(error -> error == failure)
                    .verify();
        }
        assertTrue(cached.embed(TEXT).block().isCacheHit());
        assertEquals(1, provider.calls.get());
        assertEquals(1, provider.subscriptions.get());
    }

    @Test
    void cacheIoFailuresNeverRepeatProviderCallsOrMaskTheirErrors() {
        EmbeddingCache cache = mock(EmbeddingCache.class);
        var cached = new CachingEmbeddingModel(provider, cache, Map.of());
        String key = cached.cacheKey(TEXT).orElseThrow();
        when(cache.retrieve(key)).thenReturn(Mono.error(new IOException("read failed")));
        EmbeddingResponse response = new EmbeddingResponse(new double[] {1, 2}, USAGE);
        provider.result = Mono.just(response);
        when(cache.store(key, response.getEmbedding()))
                .thenReturn(Mono.error(new IOException("write failed")));
        assertSame(response, cached.embed(TEXT).block());
        assertEquals(1, provider.calls.get());

        IOException failure = new IOException("provider failed");
        provider.result = Mono.error(failure);
        StepVerifier.create(cached.embed(TEXT))
                .expectErrorMatches(error -> error == failure)
                .verify();
        assertEquals(2, provider.calls.get());
        verify(cache).store(key, response.getEmbedding());
    }

    @Test
    void propagatesCancellationAndDoesNotCacheEmptyResults() {
        EmbeddingCache cache = mock(EmbeddingCache.class);
        var cached = new CachingEmbeddingModel(provider, cache, Map.of());
        String key = cached.cacheKey(TEXT).orElseThrow();
        when(cache.retrieve(key)).thenReturn(Mono.empty());
        AtomicBoolean cancelled = new AtomicBoolean();
        provider.result = Mono.<EmbeddingResponse>never().doOnCancel(() -> cancelled.set(true));
        StepVerifier.create(cached.embed(TEXT)).thenCancel().verify();
        assertTrue(cancelled.get());

        provider.result = Mono.empty();
        StepVerifier.create(cached.embed(TEXT)).verifyComplete();
        double[] empty = new double[0];
        provider.result = Mono.just(new EmbeddingResponse(empty, null));
        assertSame(empty, cached.embed(TEXT).block().getEmbedding());
        verify(cache, never()).store(key, empty);
    }

    private CachingEmbeddingModel model(EmbeddingModel model, Map<String, ?> parameters) {
        return new CachingEmbeddingModel(model, new FileEmbeddingCache(directory), parameters);
    }

    private static TextBlock text(String value) {
        return TextBlock.builder().text(value).build();
    }

    private static class FakeModel implements EmbeddingModel {
        private final String name;
        private final int dimensions;
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicInteger subscriptions = new AtomicInteger();
        private Mono<EmbeddingResponse> result =
                Mono.fromSupplier(() -> new EmbeddingResponse(new double[] {1, 2}, USAGE));

        FakeModel(String name, int dimensions) {
            this.name = name;
            this.dimensions = dimensions;
        }

        @Override
        public Mono<EmbeddingResponse> embed(ContentBlock block) {
            calls.incrementAndGet();
            return result.doOnSubscribe(subscription -> subscriptions.incrementAndGet());
        }

        @Override
        public String getModelName() {
            return name;
        }

        @Override
        public int getDimensions() {
            return dimensions;
        }
    }
}
