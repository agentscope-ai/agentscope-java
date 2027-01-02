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
package io.agentscope.core.state;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Read-cache backing for file-touching tools (Read / Write / Edit).
 *
 * <p>Maintains an ordered LRU list of {@link ReadCacheEntry} bounded by both entry count and
 * total bytes. Cache reads are validated against the file's current mtime; stale entries are
 * evicted on access. All filesystem interaction runs on {@link Schedulers#boundedElastic()} so
 * Reactor's non-blocking schedulers are never blocked.
 *
 * <p>Configuration, activated groups, spawn metadata, and discovered tool names participate in
 * JSON serialization. The in-memory LRU cache itself is runtime state and is reconstructed empty
 * on deserialization.
 */
@JsonPropertyOrder({
    "max_cache_files",
    "max_cache_bytes",
    "activated_groups",
    "spawn_registry",
    "discovered_tools"
})
public final class ToolContextState {

    private final int maxCacheFiles;
    private final double maxCacheBytes;
    private final List<ReadCacheEntry> readFileCache = new ArrayList<>();
    private final List<String> activatedGroups;
    private final LinkedHashSet<String> discoveredTools = new LinkedHashSet<>();
    private final Map<String, SpawnEntry> spawnRegistry;

    private ToolContextState(Builder builder) {
        if (builder.maxCacheFiles <= 1) {
            throw new IllegalArgumentException("maxCacheFiles must be > 1");
        }
        if (builder.maxCacheBytes <= 10000) {
            throw new IllegalArgumentException("maxCacheBytes must be > 10000");
        }
        this.maxCacheFiles = builder.maxCacheFiles;
        this.maxCacheBytes = builder.maxCacheBytes;
        this.activatedGroups = new ArrayList<>(builder.activatedGroups);
        this.spawnRegistry = new ConcurrentHashMap<>(builder.spawnRegistry);
    }

    ToolContextState(ToolContextState source) {
        maxCacheFiles = source.maxCacheFiles;
        maxCacheBytes = source.maxCacheBytes;
        activatedGroups = new ArrayList<>(source.getActivatedGroups());
        discoveredTools.addAll(source.getDiscoveredTools());
        spawnRegistry = new ConcurrentHashMap<>(source.getSpawnRegistry());
        readFileCache.addAll(source.getReadFileCache());
    }

    @JsonCreator
    static ToolContextState fromJson(
            @JsonProperty("max_cache_files") Integer maxCacheFiles,
            @JsonProperty("max_cache_bytes") Double maxCacheBytes,
            @JsonProperty("activated_groups") List<String> activatedGroups,
            @JsonProperty("spawn_registry") Map<String, SpawnEntry> spawnRegistry) {
        Builder b = builder();
        if (maxCacheFiles != null) {
            b.maxCacheFiles(maxCacheFiles);
        }
        if (maxCacheBytes != null) {
            b.maxCacheBytes(maxCacheBytes);
        }
        if (activatedGroups != null) {
            activatedGroups.forEach(b::addActivatedGroup);
        }
        if (spawnRegistry != null) {
            b.spawnRegistry.putAll(spawnRegistry);
        }
        return b.build();
    }

    @JsonProperty("max_cache_files")
    public int getMaxCacheFiles() {
        return maxCacheFiles;
    }

    @JsonProperty("max_cache_bytes")
    public double getMaxCacheBytes() {
        return maxCacheBytes;
    }

    /** Snapshot of the cache list at call time. Modifications do not affect the live cache. */
    @JsonIgnore
    public List<ReadCacheEntry> getReadFileCache() {
        synchronized (readFileCache) {
            return List.copyOf(readFileCache);
        }
    }

    @JsonProperty("activated_groups")
    public synchronized List<String> getActivatedGroups() {
        return List.copyOf(activatedGroups);
    }

    /**
     * Replace the activated tool groups with the given list.
     *
     * @param groups the new activated groups; {@code null} clears the list
     */
    public synchronized void setActivatedGroups(List<String> groups) {
        this.activatedGroups.clear();
        if (groups != null) {
            for (String group : groups) {
                if (group != null && !activatedGroups.contains(group)) {
                    this.activatedGroups.add(group);
                }
            }
        }
    }

    /**
     * Adds the given tool groups to the activated set, preserving order and ignoring nulls and
     * duplicates. This is an atomic read-modify-write: concurrent callers (e.g. parallel tool
     * calls within one session) cannot lose one another's additions.
     *
     * @param groups the groups to activate; {@code null} is a no-op
     */
    public synchronized void addActivatedGroups(List<String> groups) {
        if (groups == null) {
            return;
        }
        for (String group : groups) {
            if (group != null && !activatedGroups.contains(group)) {
                activatedGroups.add(group);
            }
        }
    }

    /**
     * Removes the given tool groups from the activated set. Atomic read-modify-write; order of the
     * remaining groups is preserved.
     *
     * @param groups the groups to deactivate; {@code null} is a no-op
     */
    public synchronized void removeActivatedGroups(List<String> groups) {
        if (groups == null) {
            return;
        }
        activatedGroups.removeAll(groups);
    }

    /**
     * Atomically drops the groups in {@code toRemove} and then adds {@code toAdd}, preserving
     * order and ignoring nulls/duplicates. This is a single read-modify-write so an additive tool
     * (e.g. skill activation) running concurrently cannot be lost by a "replace"-style tool (e.g.
     * {@code reset_equipped_tools}) that interleaves between its read and write.
     *
     * @param toRemove the groups to drop (e.g. META-scoped group names); {@code null} is a removal
     *     no-op
     * @param toAdd the groups to add; {@code null} is an addition no-op
     */
    public synchronized void replaceActivatedGroups(
            Collection<String> toRemove, Collection<String> toAdd) {
        if (toRemove != null) {
            activatedGroups.removeIf(toRemove::contains);
        }
        if (toAdd != null) {
            for (String group : toAdd) {
                if (group != null && !activatedGroups.contains(group)) {
                    activatedGroups.add(group);
                }
            }
        }
    }

    /** Tools discovered in this session; names are revalidated against each request's catalog. */
    @JsonProperty("discovered_tools")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public synchronized List<String> getDiscoveredTools() {
        return List.copyOf(discoveredTools);
    }

    @JsonProperty("discovered_tools")
    public synchronized void setDiscoveredTools(List<String> tools) {
        discoveredTools.clear();
        addDiscoveredTools(tools);
    }

    /** Atomically accumulate discoveries from concurrent searches. */
    public synchronized void addDiscoveredTools(List<String> tools) {
        if (tools != null) {
            for (String tool : tools) {
                if (tool != null) discoveredTools.add(tool);
            }
        }
    }

    /** Clear tools discovered in this session. */
    public synchronized void clearDiscoveredTools() {
        discoveredTools.clear();
    }

    @JsonProperty("spawn_registry")
    public Map<String, SpawnEntry> getSpawnRegistry() {
        synchronized (spawnRegistry) {
            return Map.copyOf(spawnRegistry);
        }
    }

    /**
     * Register a spawned subagent entry so it survives session restore and cross-replica routing.
     *
     * @param key the agent key (e.g. {@code agent:general-purpose:uuid})
     * @param entry the serializable spawn metadata
     */
    public void putSpawnEntry(String key, SpawnEntry entry) {
        if (key != null && entry != null) {
            synchronized (spawnRegistry) {
                this.spawnRegistry.put(key, entry);
            }
        }
    }

    /**
     * Remove a spawn entry by key.
     */
    public void removeSpawnEntry(String key) {
        if (key != null) {
            synchronized (spawnRegistry) {
                this.spawnRegistry.remove(key);
            }
        }
    }

    /**
     * Serializable metadata for a spawned subagent, persisted alongside the parent agent's state
     * so that {@code agent_send} can lazily rebuild the live {@code Agent} instance after session
     * restore or on a different replica.
     */
    public record SpawnEntry(
            @JsonProperty("key") String key,
            @JsonProperty("agent_id") String agentId,
            @JsonProperty("session_id") String sessionId,
            @JsonProperty("label") String label,
            @JsonProperty("depth") int depth,
            @JsonProperty("reusable") boolean reusable) {

        /** Pre-2.x entries had no reusable flag and retained the agent for follow-up sends. */
        public SpawnEntry(String key, String agentId, String sessionId, String label, int depth) {
            this(key, agentId, sessionId, label, depth, true);
        }

        @JsonCreator
        public SpawnEntry(
                @JsonProperty("key") String key,
                @JsonProperty("agent_id") String agentId,
                @JsonProperty("session_id") String sessionId,
                @JsonProperty("label") String label,
                @JsonProperty("depth") int depth,
                @JsonProperty("reusable") Boolean reusable) {
            this(key, agentId, sessionId, label, depth, reusable == null || reusable);
        }
    }

    /**
     * Look up the cached entry for {@code filePath}. Evicts and returns empty if the file's mtime
     * has changed or the file no longer exists.
     */
    public Mono<Optional<ReadCacheEntry>> getCache(String filePath) {
        return Mono.fromCallable(
                        () -> {
                            synchronized (readFileCache) {
                                Iterator<ReadCacheEntry> iterator = readFileCache.iterator();
                                while (iterator.hasNext()) {
                                    ReadCacheEntry entry = iterator.next();
                                    if (!entry.filePath().equals(filePath)) {
                                        continue;
                                    }
                                    Double current = currentMtime(filePath);
                                    if (current != null && current == entry.updatedAt()) {
                                        return Optional.of(entry);
                                    }
                                    iterator.remove();
                                    return Optional.<ReadCacheEntry>empty();
                                }
                                return Optional.<ReadCacheEntry>empty();
                            }
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Insert {@code lines} for {@code filePath} into the cache, evicting older entries to satisfy
     * both {@code maxCacheFiles} and {@code maxCacheBytes}. If the file's mtime is unavailable the
     * insert is silently skipped.
     */
    public Mono<Void> cacheFile(String filePath, List<String> lines) {
        return Mono.<Void>fromCallable(
                        () -> {
                            Double updatedAt = currentMtime(filePath);
                            if (updatedAt == null) {
                                return null;
                            }
                            double newEntryBytes = approximateKilobytes(lines);
                            synchronized (readFileCache) {
                                readFileCache.removeIf(entry -> entry.filePath().equals(filePath));
                                while (readFileCache.size() >= maxCacheFiles) {
                                    readFileCache.remove(0);
                                }
                                double currentBytes =
                                        readFileCache.stream()
                                                .mapToDouble(ReadCacheEntry::bytes)
                                                .sum();
                                while (!readFileCache.isEmpty()
                                        && currentBytes + newEntryBytes > maxCacheBytes) {
                                    currentBytes -= readFileCache.remove(0).bytes();
                                }
                                readFileCache.add(
                                        new ReadCacheEntry(
                                                lines, updatedAt, newEntryBytes, filePath));
                            }
                            return null;
                        })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    private static Double currentMtime(String filePath) {
        try {
            return Files.getLastModifiedTime(Path.of(filePath)).toMillis() / 1000.0;
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            return null;
        }
    }

    private static double approximateKilobytes(List<String> lines) {
        long bytes = 0L;
        for (String line : lines) {
            bytes += line.getBytes(StandardCharsets.UTF_8).length;
        }
        return bytes / 1024.0;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private int maxCacheFiles = 100;
        private double maxCacheBytes = 25_000;
        private final List<String> activatedGroups = new ArrayList<>();
        private final Map<String, SpawnEntry> spawnRegistry = new LinkedHashMap<>();

        private Builder() {}

        public Builder maxCacheFiles(int maxCacheFiles) {
            this.maxCacheFiles = maxCacheFiles;
            return this;
        }

        public Builder maxCacheBytes(double maxCacheBytes) {
            this.maxCacheBytes = maxCacheBytes;
            return this;
        }

        public Builder addActivatedGroup(String groupName) {
            if (groupName != null) {
                this.activatedGroups.add(groupName);
            }
            return this;
        }

        public ToolContextState build() {
            return new ToolContextState(this);
        }
    }
}
