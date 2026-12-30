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
package io.agentscope.harness.agent.skill.curator;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Filesystem-backed {@link SkillUsageBackend} storing all records in a single JSON sidecar. */
final class FilesystemSkillUsageBackend implements SkillUsageBackend {

    private static final Logger log = LoggerFactory.getLogger(FilesystemSkillUsageBackend.class);

    private static final ObjectMapper JSON =
            new ObjectMapper()
                    .registerModule(new JavaTimeModule())
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .enable(SerializationFeature.INDENT_OUTPUT)
                    .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private final AbstractFilesystem filesystem;
    private final String relativePath;
    private final boolean remoteWorkspace;
    private final RuntimeContext context;
    private final ReentrantLock lock = new ReentrantLock();

    FilesystemSkillUsageBackend(AbstractFilesystem filesystem, String relativePath) {
        this(filesystem, relativePath, false);
    }

    FilesystemSkillUsageBackend(
            AbstractFilesystem filesystem, String relativePath, boolean remoteWorkspace) {
        this(filesystem, relativePath, remoteWorkspace, RuntimeContext.empty());
    }

    private FilesystemSkillUsageBackend(
            AbstractFilesystem filesystem,
            String relativePath,
            boolean remoteWorkspace,
            RuntimeContext context) {
        this.remoteWorkspace = remoteWorkspace;
        this.context = context != null ? context : RuntimeContext.empty();
        this.filesystem = java.util.Objects.requireNonNull(filesystem, "filesystem");
        this.relativePath =
                relativePath != null && !relativePath.isBlank()
                        ? relativePath
                        : SkillUsageStore.DEFAULT_RELATIVE_PATH;
    }

    boolean remoteWorkspace() {
        return remoteWorkspace;
    }

    FilesystemSkillUsageBackend forContext(RuntimeContext context) {
        return new FilesystemSkillUsageBackend(filesystem, relativePath, true, context);
    }

    @Override
    public Map<String, SkillUsageRecord> loadAll() {
        try {
            ReadResult rr = filesystem.read(context, relativePath, 0, 0);
            if (!rr.isSuccess() || rr.fileData() == null || rr.fileData().content() == null) {
                return new LinkedHashMap<>();
            }
            String body = rr.fileData().content();
            if (body.isBlank()) {
                return new LinkedHashMap<>();
            }
            return parse(body);
        } catch (Exception e) {
            log.debug("FilesystemSkillUsageBackend.loadAll() failed: {}", e.getMessage());
            return new LinkedHashMap<>();
        }
    }

    private static Map<String, SkillUsageRecord> parse(String body) throws IOException {
        Map<String, SkillUsageRecord> parsed =
                JSON.readValue(
                        body, new TypeReference<LinkedHashMap<String, SkillUsageRecord>>() {});
        return parsed != null ? parsed : new LinkedHashMap<>();
    }

    private void saveAll(Map<String, SkillUsageRecord> data) {
        try {
            String json = JSON.writeValueAsString(data != null ? data : Map.of());
            filesystem.uploadFiles(
                    context,
                    List.of(
                            new AbstractMap.SimpleImmutableEntry<>(
                                    relativePath, json.getBytes(StandardCharsets.UTF_8))));
        } catch (Exception e) {
            log.warn("FilesystemSkillUsageBackend.saveAll() failed: {}", e.getMessage(), e);
        }
    }

    @Override
    public Optional<SkillUsageRecord> get(String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(loadAll().get(name));
    }

    @Override
    public void mutate(String name, UnaryOperator<SkillUsageRecord> mutator) {
        if (name == null || name.isBlank()) {
            return;
        }
        lock.lock();
        try {
            if (!remoteWorkspace) {
                var all = loadAll();
                if (update(all, name, mutator)) {
                    saveAll(all);
                }
                return;
            }
            for (int attempt = 0; attempt < 5; attempt++) {
                // Use the mounted route for atomic create/edit, as for workspace task records.
                ReadResult read = filesystem.read(context, relativePath, 0, 0);
                if (!read.isSuccess() && !read.isNotFound()) {
                    throw new IllegalStateException(read.error());
                }
                String previous = read.isNotFound() ? null : read.fileData().content();
                Map<String, SkillUsageRecord> all =
                        previous == null ? new LinkedHashMap<>() : parse(previous);
                if (!update(all, name, mutator)) {
                    return;
                }
                String json = JSON.writeValueAsString(all);
                boolean written =
                        previous == null
                                ? filesystem.write(context, relativePath, json).isSuccess()
                                : previous.equals(json)
                                        || filesystem
                                                .edit(context, relativePath, previous, json, false)
                                                .isSuccess();
                if (written) return;
            }
            log.warn("Usage update conflicted repeatedly for {}", name);
        } catch (Exception e) {
            log.warn("FilesystemSkillUsageBackend.mutate({}) failed: {}", name, e.getMessage());
        } finally {
            lock.unlock();
        }
    }

    private static boolean update(
            Map<String, SkillUsageRecord> all,
            String name,
            UnaryOperator<SkillUsageRecord> mutator) {
        SkillUsageRecord current = all.get(name);
        if (current == null) current = SkillUsageRecord.defaults();
        SkillUsageRecord updated = mutator.apply(current);
        if (updated == current || (updated == null && !all.containsKey(name))) return false;
        if (updated == null) all.remove(name);
        else all.put(name, updated);
        return true;
    }

    @Override
    public void replaceAll(Map<String, SkillUsageRecord> data) {
        lock.lock();
        try {
            saveAll(data);
        } finally {
            lock.unlock();
        }
    }
}
