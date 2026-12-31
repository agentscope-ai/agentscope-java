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

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Persistent embedding cache. Each file contains a vector length followed by binary doubles.
 * Reads refresh the modification time used for least-recently-used eviction. Writes publish
 * complete files by atomic move. Instances sharing a directory in one JVM coordinate eviction.
 */
public final class FileEmbeddingCache implements EmbeddingCache {

    private static final Pattern KEY = Pattern.compile("[0-9a-f]{64}");
    private static final String SUFFIX = ".emb";
    // Share locks across instances without retaining every directory ever opened.
    private static final Object[] LOCKS =
            IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();

    private final Path directory;
    private final Object lock;
    private final int maxFileCount;
    private final long maxBytes;

    /**
     * Creates a cache without capacity limits.
     *
     * @param directory directory used for embedding files
     */
    public FileEmbeddingCache(Path directory) {
        this(directory, null, null);
    }

    /**
     * Creates a cache with independent limits enforced on writes. A zero file count evicts
     * all entries on the next store. A zero size rejects writes but leaves entries within
     * the file count limit readable.
     *
     * @param directory directory used for embedding files
     * @param maxFileCount maximum number of files, or null for no limit
     * @param maxSizeMB maximum total size in MiB (1,048,576 bytes), or null for no limit
     * @throws IllegalArgumentException if either limit is negative
     */
    public FileEmbeddingCache(Path directory, Integer maxFileCount, Integer maxSizeMB) {
        this.directory = directory.toAbsolutePath().normalize();
        this.lock = LOCKS[Math.floorMod(this.directory.hashCode(), LOCKS.length)];
        this.maxFileCount = maxFileCount == null ? Integer.MAX_VALUE : maxFileCount;
        this.maxBytes = maxSizeMB == null ? Long.MAX_VALUE : maxSizeMB * 1024L * 1024;
        if (this.maxFileCount < 0 || maxBytes < 0) {
            throw new IllegalArgumentException("Cache limits must be non-negative");
        }
    }

    @Override
    public Mono<Void> store(String key, double[] embedding) {
        Path target = file(key);
        if (embedding.length == 0) {
            return Mono.empty();
        }
        if (maxFileCount == 0 || sizeOf(embedding.length) > maxBytes) {
            if (maxFileCount == Integer.MAX_VALUE) {
                return Mono.empty();
            }
            return locked(
                    () -> {
                        evict(null);
                        return null;
                    });
        }
        double[] snapshot = embedding.clone();
        return locked(
                () -> {
                    Files.createDirectories(directory);
                    Path temp = Files.createTempFile(directory, "embedding-", ".tmp");
                    try {
                        try (var out =
                                new DataOutputStream(
                                        new BufferedOutputStream(Files.newOutputStream(temp)))) {
                            out.writeInt(snapshot.length);
                            for (double value : snapshot) {
                                out.writeDouble(value);
                            }
                        }
                        // Use the same clock as a hit, even on filesystems with coarse write times.
                        Files.setLastModifiedTime(temp, FileTime.from(Instant.now()));
                        Files.move(
                                temp,
                                target,
                                StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING);
                    } finally {
                        Files.deleteIfExists(temp);
                    }
                    if (maxFileCount != Integer.MAX_VALUE || maxBytes != Long.MAX_VALUE) {
                        evict(target);
                    }
                    return null;
                });
    }

    @Override
    public Mono<double[]> retrieve(String key) {
        Path path = file(key);
        return locked(
                () -> {
                    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        return null;
                    }
                    double[] vector;
                    try (var in =
                            new DataInputStream(
                                    new BufferedInputStream(Files.newInputStream(path)))) {
                        int length = in.readInt();
                        if (length <= 0 || sizeOf(length) != Files.size(path)) {
                            throw new IOException("Invalid embedding cache entry length");
                        }
                        vector = new double[length];
                        for (int i = 0; i < length; i++) {
                            vector[i] = in.readDouble();
                        }
                    }
                    Files.setLastModifiedTime(path, FileTime.from(Instant.now()));
                    return vector;
                });
    }

    @Override
    public Mono<Void> remove(String key) {
        Path path = file(key);
        return locked(
                () -> {
                    if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        Files.deleteIfExists(path);
                    }
                    return null;
                });
    }

    @Override
    public Mono<Void> clear() {
        return locked(
                () -> {
                    for (Entry entry : entries()) {
                        Files.deleteIfExists(entry.path());
                    }
                    return null;
                });
    }

    private Path file(String key) {
        if (!KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("Expected a lowercase SHA-256 cache key");
        }
        return directory.resolve(key + SUFFIX);
    }

    private static long sizeOf(int length) {
        return Integer.BYTES + (long) length * Double.BYTES;
    }

    private <T> Mono<T> locked(Callable<T> operation) {
        return Mono.fromCallable(
                        () -> {
                            synchronized (lock) {
                                return operation.call();
                            }
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    private record Entry(Path path, FileTime modified, long bytes) {}

    private List<Entry> entries() throws IOException {
        List<Entry> entries = new ArrayList<>();
        if (Files.isDirectory(directory)) {
            try (var files = Files.newDirectoryStream(directory, "*" + SUFFIX)) {
                for (Path path : files) {
                    String name = path.getFileName().toString();
                    if (!KEY.matcher(name.substring(0, name.length() - SUFFIX.length()))
                            .matches()) {
                        continue;
                    }
                    BasicFileAttributes attrs;
                    try {
                        attrs =
                                Files.readAttributes(
                                        path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    } catch (NoSuchFileException e) {
                        // Another process may have evicted the file since it was listed.
                        continue;
                    }
                    if (attrs.isRegularFile()) {
                        entries.add(new Entry(path, attrs.lastModifiedTime(), attrs.size()));
                    }
                }
            } catch (DirectoryIteratorException e) {
                throw e.getCause();
            }
        }
        return entries;
    }

    private void evict(Path written) throws IOException {
        List<Entry> entries = entries();
        // A rejected write can still require count eviction, but must not evict by size.
        long bytes = written == null ? 0 : entries.stream().mapToLong(Entry::bytes).sum();
        int count = entries.size();
        if (count <= maxFileCount && bytes <= maxBytes) {
            return;
        }
        entries.sort(
                Comparator.comparing(Entry::modified)
                        .thenComparing(entry -> entry.path().equals(written))
                        .thenComparing(Entry::path));
        for (Entry entry : entries) {
            if (count <= maxFileCount && bytes <= maxBytes) {
                break;
            }
            Files.deleteIfExists(entry.path());
            bytes -= entry.bytes();
            count--;
        }
    }
}
