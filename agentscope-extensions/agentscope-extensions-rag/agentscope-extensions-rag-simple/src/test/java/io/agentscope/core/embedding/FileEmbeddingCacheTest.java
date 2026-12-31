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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

@Tag("unit")
class FileEmbeddingCacheTest {

    private static final String A = "a".repeat(64);
    private static final String B = "b".repeat(64);
    private static final String C = "c".repeat(64);
    private static final double[] VECTOR = {1.25, -0.5, Math.PI};

    @TempDir Path directory;

    @Test
    void persistsIndependentVectorsAndOnlyRemovesOwnedFiles() throws IOException {
        FileEmbeddingCache first = new FileEmbeddingCache(directory);
        StepVerifier.create(first.retrieve(A)).verifyComplete();
        double[] input = VECTOR.clone();
        var store = first.store(A, input);
        input[0] = 7;
        store.block();
        FileEmbeddingCache reopened = new FileEmbeddingCache(directory);
        double[] hit = reopened.retrieve(A).block();
        assertArrayEquals(VECTOR, hit);
        hit[0] = 9;
        assertArrayEquals(VECTOR, first.retrieve(A).block());

        reopened.remove(A).block();
        reopened.remove(A).block();
        assertNull(first.retrieve(A).block());
        first.store(B, VECTOR).block();
        Path unrelated = Files.writeString(directory.resolve("other.emb"), "keep");
        Path subdirectory = Files.createDirectory(file(C));
        reopened.clear().block();
        assertNull(first.retrieve(B).block());
        assertEquals("keep", Files.readString(unrelated));
        assertTrue(Files.isDirectory(subdirectory));
        assertThrows(IllegalArgumentException.class, () -> first.remove("../other"));
    }

    @Test
    void readsRefreshRecencyForFileCountEviction() throws IOException {
        FileEmbeddingCache cache = new FileEmbeddingCache(directory, 2, null);
        cache.store(A, VECTOR).block();
        cache.store(B, VECTOR).block();
        Files.setLastModifiedTime(file(A), FileTime.fromMillis(1000));
        Files.setLastModifiedTime(file(B), FileTime.fromMillis(2000));
        assertArrayEquals(VECTOR, cache.retrieve(A).block());
        cache.store(C, VECTOR).block();

        assertNull(cache.retrieve(B).block());
        assertArrayEquals(VECTOR, cache.retrieve(A).block());
        assertArrayEquals(VECTOR, cache.retrieve(C).block());
    }

    @Test
    void retainsTheNewEntryAfterAnImmediateReadThenWrite() {
        FileEmbeddingCache cache = new FileEmbeddingCache(directory, 1, null);
        cache.store(A, VECTOR).block();
        assertArrayEquals(VECTOR, cache.retrieve(A).block());
        cache.store(B, VECTOR).block();
        assertArrayEquals(VECTOR, cache.retrieve(B).block());
        assertNull(cache.retrieve(A).block());
    }

    @Test
    void countsActualBytesAndSkipsOversizedWritesWithoutEviction() throws IOException {
        FileEmbeddingCache cache = new FileEmbeddingCache(directory, null, 1);
        // Two four-byte headers and 131071 doubles fill exactly one MiB.
        cache.store(A, new double[65536]).block();
        cache.store(B, new double[65535]).block();
        assertEquals(1L << 20, Files.size(file(A)) + Files.size(file(B)));
        cache.store(A, new double[131072]).block();
        assertEquals(65536, cache.retrieve(A).block().length);
        assertEquals(65535, cache.retrieve(B).block().length);

        Files.setLastModifiedTime(file(A), FileTime.fromMillis(1000));
        cache.store(C, VECTOR).block();
        assertNull(cache.retrieve(A).block());
        assertEquals(65535, cache.retrieve(B).block().length);
        assertArrayEquals(VECTOR, cache.retrieve(C).block());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void oversizedWriteStillEnforcesTheFileCountAfterReopening(int maxSizeMB) throws IOException {
        FileEmbeddingCache original = new FileEmbeddingCache(directory);
        double[] oversized = new double[131072];
        original.store(A, VECTOR).block();
        original.store(B, oversized).block();
        Files.setLastModifiedTime(file(A), FileTime.fromMillis(1000));

        FileEmbeddingCache reduced = new FileEmbeddingCache(directory, 1, maxSizeMB);
        reduced.store(C, oversized).block();

        // Reject C and evict A by count. The rejected write must not evict B by size.
        assertEquals(List.of(file(B)), files());
        assertArrayEquals(oversized, reduced.retrieve(B).block());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 131072})
    void zeroFileCountEvictsExistingVectorsOnStore(int length) throws IOException {
        FileEmbeddingCache original = new FileEmbeddingCache(directory);
        original.store(A, VECTOR).block();
        original.store(B, VECTOR).block();
        Path unrelated = Files.writeString(directory.resolve("other.emb"), "keep");

        FileEmbeddingCache reduced = new FileEmbeddingCache(directory, 0, 1);
        assertArrayEquals(VECTOR, reduced.retrieve(A).block());
        reduced.store(B, new double[length]).block();
        assertEquals(List.of(unrelated), files());
    }

    @Test
    void zeroSizeRejectsReplacementButKeepsExistingVectorReadable() {
        new FileEmbeddingCache(directory).store(A, VECTOR).block();
        FileEmbeddingCache reduced = new FileEmbeddingCache(directory, null, 0);
        reduced.store(A, new double[] {9}).block();
        assertArrayEquals(VECTOR, reduced.retrieve(A).block());
    }

    @Test
    void enforcesBothLimitsAndRejectsNegativeBudgets() throws IOException {
        assertThrows(
                IllegalArgumentException.class, () -> new FileEmbeddingCache(directory, -1, null));
        assertThrows(
                IllegalArgumentException.class, () -> new FileEmbeddingCache(directory, null, -1));
        new FileEmbeddingCache(directory, 0, null).store(A, VECTOR).block();
        new FileEmbeddingCache(directory, null, 0).store(B, VECTOR).block();
        assertTrue(files().isEmpty());

        FileEmbeddingCache cache = new FileEmbeddingCache(directory, 2, 1);
        cache.store(A, VECTOR).block();
        cache.store(B, new double[70000]).block();
        Files.setLastModifiedTime(file(A), FileTime.fromMillis(1000));
        Files.setLastModifiedTime(file(B), FileTime.fromMillis(2000));
        cache.store(C, new double[70000]).block();
        assertEquals(List.of(file(C)), files());
    }

    @Test
    void rejectsTruncatedFilesAndCleansUpUnpublishedWrites() throws IOException {
        FileEmbeddingCache cache = new FileEmbeddingCache(directory);
        Files.write(file(A), new byte[] {0, 0, 0, 2});
        StepVerifier.create(cache.retrieve(A)).expectError(IOException.class).verify();
        cache.store(A, VECTOR).block();
        assertArrayEquals(VECTOR, cache.retrieve(A).block());

        Files.createDirectory(file(B));
        Files.createFile(file(B).resolve("keep"));
        StepVerifier.create(cache.store(B, VECTOR)).expectError(IOException.class).verify();
        assertEquals(2, files().size());
        assertTrue(Files.exists(file(B).resolve("keep")));
    }

    @Test
    void evictionContinuesWhenAnotherProcessDeletesAListedFile() throws IOException {
        FileEmbeddingCache original = new FileEmbeddingCache(directory);
        original.store(A, VECTOR).block();
        original.store(B, VECTOR).block();
        Files.setLastModifiedTime(file(B), FileTime.fromMillis(1000));
        FileEmbeddingCache reduced = new FileEmbeddingCache(directory, 1, null);
        Path listed = file(A);

        // Run the scan on this thread so the deletion occurs exactly before the attribute read.
        var immediate = Schedulers.immediate();
        try (var schedulers = mockStatic(Schedulers.class, CALLS_REAL_METHODS);
                var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            schedulers.when(Schedulers::boundedElastic).thenReturn(immediate);
            files.when(
                            () ->
                                    Files.readAttributes(
                                            listed,
                                            BasicFileAttributes.class,
                                            LinkOption.NOFOLLOW_LINKS))
                    .thenAnswer(
                            invocation -> {
                                Files.delete(listed);
                                return invocation.callRealMethod();
                            });
            reduced.store(C, VECTOR).block();
            files.verify(() -> Files.delete(listed));
        }
        assertEquals(List.of(file(C)), files());
    }

    @Test
    void concurrentInstancesPublishOnlyWholeVectorsAndRespectCapacity() throws IOException {
        FileEmbeddingCache first = new FileEmbeddingCache(directory, 2, null);
        FileEmbeddingCache second = new FileEmbeddingCache(directory, 2, null);
        first.store(A, new double[2048]).block();
        Flux.range(1, 64)
                .flatMap(
                        i -> {
                            double[] vector = new double[2048];
                            Arrays.fill(vector, i);
                            FileEmbeddingCache writer = i % 2 == 0 ? first : second;
                            return writer.store(A, vector).then(second.retrieve(A));
                        },
                        8)
                .doOnNext(
                        vector -> {
                            assertEquals(2048, vector.length);
                            assertTrue(vector[0] >= 1 && vector[0] <= 64);
                            assertTrue(Arrays.stream(vector).allMatch(value -> value == vector[0]));
                        })
                .count()
                .as(StepVerifier::create)
                .expectNext(64L)
                .expectComplete()
                .verify(Duration.ofSeconds(15));
        assertEquals(List.of(file(A)), files());

        Flux.range(1, 32)
                .flatMap(i -> (i % 2 == 0 ? first : second).store("%064x".formatted(i), VECTOR), 8)
                .blockLast(Duration.ofSeconds(15));
        assertEquals(2, files().size());
    }

    private Path file(String key) {
        return directory.resolve(key + ".emb");
    }

    private List<Path> files() throws IOException {
        try (var files = Files.list(directory)) {
            return files.toList();
        }
    }
}
