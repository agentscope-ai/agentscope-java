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
package io.agentscope.harness.agent.bus;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.ListingResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * {@link AsyncToolRegistry} backed by {@link AbstractFilesystem}.
 *
 * <p>Each async tool record is persisted as a JSON file under
 * {@code {registryRoot}/{sessionId}/{recordId}.json}. This ensures records survive
 * process crashes — {@link io.agentscope.harness.agent.middleware.InboxMiddleware} can detect
 * stale RUNNING records on session recovery and notify the LLM.
 *
 * <p>Registry instances in a single JVM coordinate updates to the same record, including when
 * different filesystem views point at the same workspace. Use a single writer process per workspace.
 */
public class WorkspaceAsyncToolRegistry implements AsyncToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceAsyncToolRegistry.class);
    private static final RuntimeContext RC = RuntimeContext.empty();

    // Different views of a workspace can spell the directory differently. Stripe by filename
    // so that a legacy id lookup and a session-scoped lookup acquire the same lock.
    private static final Object[] RECORD_LOCKS =
            IntStream.range(0, 64).mapToObj(ignored -> new Object()).toArray();

    private final Object sessionKey = new Object();
    private final Object timeoutClaimKey = new Object();
    private final AbstractFilesystem fs;
    private final String registryRoot;

    private enum ClaimState {
        NOT_DELEGATED,
        NOT_WON,
        WON
    }

    private record TimeoutClaim(AsyncToolRecord candidate, AtomicReference<ClaimState> state) {}

    /**
     * @param filesystem   any {@link AbstractFilesystem} implementation
     * @param registryRoot absolute path within the filesystem (e.g. {@code "/bus/async-tools"})
     */
    public WorkspaceAsyncToolRegistry(AbstractFilesystem filesystem, String registryRoot) {
        this.fs = filesystem;
        this.registryRoot =
                registryRoot.endsWith("/")
                        ? registryRoot.substring(0, registryRoot.length() - 1)
                        : registryRoot;
    }

    @Override
    public Mono<Void> register(AsyncToolRecord record) {
        return Mono.fromRunnable(
                () -> {
                    String path = recordPath(record.sessionId(), record.id());
                    synchronized (recordLock(path)) {
                        ensureDir(sessionDir(record.sessionId()));
                        var write = fs.write(RC, path, recordJson(record, record.status()));
                        if (!write.isSuccess() && !write.isAlreadyExists()) {
                            throw new IllegalStateException(
                                    "Failed to register " + path + ": " + write.error());
                        }
                    }
                });
    }

    @Override
    public Mono<Void> complete(String id, String result) {
        return updateStatus(id, AsyncToolRecord.COMPLETED);
    }

    @Override
    public Mono<Void> complete(String sessionId, String id, String result) {
        return inSession(sessionId, complete(id, result));
    }

    @Override
    public Mono<Void> fail(String id, String error) {
        return updateStatus(id, AsyncToolRecord.FAILED);
    }

    @Override
    public Mono<Void> fail(String sessionId, String id, String error) {
        return inSession(sessionId, fail(id, error));
    }

    @Override
    public Mono<Void> markTimeout(String id) {
        return Mono.deferContextual(
                ctx -> {
                    TimeoutClaim claim = ctx.getOrDefault(timeoutClaimKey, null);
                    if (claim == null || !id.equals(claim.candidate().id())) {
                        return updateStatus(id, AsyncToolRecord.TIMEOUT);
                    }
                    var candidate = claim.candidate();
                    return Mono.fromRunnable(
                            () -> {
                                claim.state()
                                        .compareAndSet(
                                                ClaimState.NOT_DELEGATED, ClaimState.NOT_WON);
                                if (updateStatus(
                                        candidate.sessionId(),
                                        id,
                                        AsyncToolRecord.TIMEOUT,
                                        candidate)) {
                                    claim.state().set(ClaimState.WON);
                                }
                            });
                });
    }

    @Override
    public Mono<Void> markTimeout(String sessionId, String id) {
        return inSession(sessionId, markTimeout(id));
    }

    // Dispatch to the original virtual methods. A subclass delegating to super still gets the
    // direct session path, even if its publisher switches threads before doing the update.
    private Mono<Void> inSession(String sessionId, Mono<Void> update) {
        return sessionId == null
                ? update
                : update.contextWrite(ctx -> ctx.put(sessionKey, sessionId));
    }

    @Override
    public Mono<Boolean> tryMarkTimeout(AsyncToolRecord candidate) {
        return Mono.defer(
                () -> {
                    var state = new AtomicReference<>(ClaimState.NOT_DELEGATED);
                    var claim = new TimeoutClaim(candidate, state);
                    return markTimeout(candidate.sessionId(), candidate.id())
                            // A successful override may handle the timeout without delegating.
                            .then(Mono.fromSupplier(() -> state.get() != ClaimState.NOT_WON))
                            .onErrorReturn(error -> state.get() == ClaimState.WON, true)
                            .contextWrite(ctx -> ctx.put(timeoutClaimKey, claim));
                });
    }

    @Override
    public Mono<List<AsyncToolRecord>> findStale(String sessionId, Duration ttl) {
        return Mono.fromCallable(
                () -> {
                    String dir = sessionDir(sessionId);
                    if (!fs.exists(RC, dir)) {
                        return List.<AsyncToolRecord>of();
                    }
                    List<FileInfo> entries = listRecordsDirectory(dir);
                    Instant cutoff = Instant.now().minus(ttl);
                    List<AsyncToolRecord> stale = new ArrayList<>();
                    for (FileInfo fi : entries) {
                        if (fi.isDirectory() || !fi.path().endsWith(".json")) {
                            continue;
                        }
                        AsyncToolRecord rec;
                        synchronized (recordLock(fi.path())) {
                            rec = parseRecord(fi.path(), readJson(fi.path()));
                        }
                        if (rec != null
                                && Objects.equals(sessionId, rec.sessionId())
                                && AsyncToolRecord.RUNNING.equals(rec.status())
                                && rec.createdAt().isBefore(cutoff)) {
                            stale.add(rec);
                        }
                    }
                    return stale;
                });
    }

    private Mono<Void> updateStatus(String id, String newStatus) {
        return Mono.deferContextual(
                ctx ->
                        Mono.fromRunnable(
                                () ->
                                        updateStatus(
                                                ctx.getOrDefault(sessionKey, null),
                                                id,
                                                newStatus,
                                                null)));
    }

    private boolean updateStatus(
            String sessionId, String id, String newStatus, AsyncToolRecord expected) {
        String path = sessionId == null ? findRecordPath(id) : recordPath(sessionId, id);
        if (path == null) return false;
        synchronized (recordLock(path)) {
            String json = readJson(path);
            AsyncToolRecord record = parseRecord(path, json);
            if (record == null
                    || !id.equals(record.id())
                    || (sessionId != null && !sessionId.equals(record.sessionId()))
                    || (expected != null && !expected.equals(record))
                    || newStatus.equals(record.status())
                    || (AsyncToolRecord.TIMEOUT.equals(newStatus)
                            && !AsyncToolRecord.RUNNING.equals(record.status()))) {
                return false;
            }
            String updated = recordJson(record, newStatus);
            try {
                var edit = fs.edit(RC, path, json, updated, false);
                if (!edit.isSuccess()) {
                    throw new IllegalStateException(
                            "Failed to update " + path + ": " + edit.error());
                }
                return true;
            } catch (RuntimeException error) {
                // Under the record lock, only this edit could have installed the replacement.
                if (expected != null && updated.equals(readJson(path))) return true;
                throw error;
            }
        }
    }

    private static Object recordLock(String path) {
        String filename = path.substring(path.lastIndexOf('/') + 1);
        return RECORD_LOCKS[Math.floorMod(filename.hashCode(), RECORD_LOCKS.length)];
    }

    private static String recordJson(AsyncToolRecord record, String status) {
        return JsonUtils.getJsonCodec()
                .toJson(
                        Map.of(
                                "id", record.id(),
                                "sessionId", record.sessionId(),
                                "toolName", record.toolName(),
                                "toolCallId", record.toolCallId(),
                                "status", status,
                                "createdAt", record.createdAt().toString()));
    }

    private String readJson(String path) {
        ReadResult rr = fs.read(RC, path, 0, Integer.MAX_VALUE);
        if (rr.isNotFound()) return null;
        if (!rr.isSuccess() || rr.fileData() == null) {
            throw new IllegalStateException("Failed to read " + path + ": " + rr.error());
        }
        return rr.fileData().content();
    }

    private AsyncToolRecord parseRecord(String path, String json) {
        if (json == null) return null;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> data = JsonUtils.getJsonCodec().fromJson(json, Map.class);
            return new AsyncToolRecord(
                    (String) data.get("id"),
                    (String) data.get("sessionId"),
                    (String) data.get("toolName"),
                    (String) data.get("toolCallId"),
                    (String) data.get("status"),
                    Instant.parse((String) data.get("createdAt")));
        } catch (Exception e) {
            log.warn("Failed to parse async tool record at {}: {}", path, e.getMessage());
            return null;
        }
    }

    private String findRecordPath(String id) {
        for (FileInfo sessionDir : listRecordsDirectory(registryRoot)) {
            if (!sessionDir.isDirectory()) {
                continue;
            }
            String candidate = sessionDir.path() + "/" + id + ".json";
            if (fs.exists(RC, candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private List<FileInfo> listRecordsDirectory(String dir) {
        ListingResult<LsResult> page = fs.lsDetailed(RC, dir);
        LsResult listing = page.result();
        if (page.truncated()) {
            throw new IllegalStateException(
                    "Async tool registry listing truncated for "
                            + dir
                            + (listing.error() == null ? "" : ": " + listing.error()));
        }
        if (listing.isNotFound()) return List.of();
        if (!listing.isSuccess() || listing.entries() == null) {
            throw new IllegalStateException("Failed to list " + dir + ": " + listing.error());
        }
        return listing.entries();
    }

    private String sessionDir(String sessionId) {
        return registryRoot + "/" + sanitize(sessionId);
    }

    private String recordPath(String sessionId, String id) {
        return sessionDir(sessionId) + "/" + id + ".json";
    }

    private void ensureDir(String dir) {
        if (!fs.exists(RC, dir)) {
            fs.write(RC, dir + "/.keep", "");
        }
    }

    private static String sanitize(String s) {
        return s != null ? s.replaceAll("[^a-zA-Z0-9._-]", "_") : "default";
    }
}
