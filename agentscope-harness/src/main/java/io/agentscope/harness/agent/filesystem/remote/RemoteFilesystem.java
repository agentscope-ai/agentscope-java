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
package io.agentscope.harness.agent.filesystem.remote;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.AtomicJournalStorage;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.GrepListing;
import io.agentscope.harness.agent.filesystem.WorkspaceGlob;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.FileData;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.KeyBatches;
import io.agentscope.harness.agent.filesystem.remote.store.NamespaceFactory;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.filesystem.util.FilesystemUtils;
import io.agentscope.harness.agent.journal.StoreJournalStorage;
import io.agentscope.harness.agent.workspace.WorkspaceIndex;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * {@link AbstractFilesystem} backed by a {@link BaseStore} (persistent, cross-thread).
 *
 * <p>Files are organized via namespaces and persist across threads/sessions. The namespace can be
 * static (fixed at construction time) or dynamic (resolved at every operation via a {@link
 * NamespaceFactory}).
 *
 * <p>Dynamic namespace example:
 *
 * <pre>{@code
 * RemoteFilesystem fs = new RemoteFilesystem(store,
 *     () -> List.of("sessions", sessionIdSupplier.get(), "filesystem"));
 * }</pre>
 */
public class RemoteFilesystem implements AbstractFilesystem, GrepListing.Source {

    @Override
    public <T> T readSnapshot(Supplier<T> read) {
        return store.readSnapshot(read);
    }

    /** Page size used when walking a key prefix. */
    private static final int LIST_PAGE_SIZE = 1000;

    private static final ThreadLocal<Boolean> LEGACY_KEY_SCOPE = new ThreadLocal<>();

    private final BaseStore store;
    private final NamespaceFactory namespaceFactory;
    private final java.util.function.Predicate<RuntimeContext> acceptsContext;
    private final boolean legacyReplay;
    private final boolean validateAddresses;

    /**
     * Creates a RemoteFilesystem with a {@link NamespaceFactory} that is called on every operation,
     * allowing the namespace to vary based on runtime context.
     *
     * @param store the store to use for persistence
     * @param namespaceFactory factory that returns the namespace tuple per operation
     */
    public RemoteFilesystem(BaseStore store, NamespaceFactory namespaceFactory) {
        this(store, namespaceFactory, rc -> true);
    }

    /** Creates a backend that checks the caller identity before resolving a file namespace. */
    public RemoteFilesystem(
            BaseStore store,
            NamespaceFactory namespaceFactory,
            java.util.function.Predicate<RuntimeContext> acceptsContext) {
        this(store, namespaceFactory, acceptsContext, false);
    }

    /** Enables address checks for a workspace without a local fallback. */
    public RemoteFilesystem(
            BaseStore store,
            NamespaceFactory namespaceFactory,
            java.util.function.Predicate<RuntimeContext> acceptsContext,
            boolean validateAddresses) {
        if (store == null) {
            throw new IllegalArgumentException("store must not be null");
        }
        if (namespaceFactory == null) {
            throw new IllegalArgumentException("namespaceFactory must not be null");
        }
        this.store = store;
        this.namespaceFactory = namespaceFactory;
        this.acceptsContext = java.util.Objects.requireNonNull(acceptsContext);
        this.legacyReplay = store.requiresLegacyFilesystemReplay();
        this.validateAddresses = validateAddresses;
    }

    /**
     * Creates a RemoteFilesystem with a fixed namespace.
     *
     * @param store the store to use for persistence
     * @param namespace the namespace tuple for organizing files
     */
    public RemoteFilesystem(BaseStore store, List<String> namespace) {
        this(store, toFactory(namespace));
    }

    /**
     * Creates a RemoteFilesystem with a default "filesystem" namespace.
     *
     * @param store the store to use for persistence
     */
    public RemoteFilesystem(BaseStore store) {
        this(store, List.of("filesystem"));
    }

    /**
     * Retained for compatibility with callers that previously supplied a workspace index.
     *
     * @param index ignored workspace index; may be {@code null}
     * @return this instance
     * @deprecated Remove this call. Listings come from the store, and the supplied index is
     *     neither retained nor closed.
     */
    @Deprecated
    public RemoteFilesystem withIndex(WorkspaceIndex index) {
        return this;
    }

    private static NamespaceFactory toFactory(List<String> namespace) {
        if (namespace == null || namespace.isEmpty()) {
            throw new IllegalArgumentException("namespace must not be empty");
        }
        List<String> frozen = List.copyOf(namespace);
        return rc -> frozen;
    }

    @Override
    public AtomicJournalStorage journalStorage(RuntimeContext rc) {
        return new StoreJournalStorage(store, resolveNamespace(rc), validateAddresses);
    }

    /** Whether this route belongs to a remote-only workspace. */
    public boolean isRemoteOnlyRoute() {
        return validateAddresses;
    }

    private void put(List<String> namespace, String key, Map<String, Object> value) {
        if (validateAddresses) store.validateAddress(namespace, key);
        store.put(namespace, key, value);
    }

    private boolean putIfVersion(
            List<String> namespace, String key, Map<String, Object> value, long version) {
        if (validateAddresses) store.validateAddress(namespace, key);
        return store.putIfVersion(namespace, key, value, version);
    }

    /** Whether this backend supports compare-and-swap file updates across nodes. */
    public boolean supportsAtomicUpdates() {
        return store.supportsAtomicJournalStorage();
    }

    @Override
    public boolean requiresLegacyFilesystemReplay() {
        return usesLegacyKeys();
    }

    /**
     * Runs a synchronous historical filesystem operation using the original key spelling, even
     * through wrappers around a non-Durable store. This preserves which mutations run and which
     * keys they address when one side of a historical move used such a store.
     */
    public static <T> T withLegacyKeySemantics(Supplier<T> operation) {
        if (Boolean.TRUE.equals(LEGACY_KEY_SCOPE.get())) {
            return operation.get();
        }
        LEGACY_KEY_SCOPE.set(true);
        try {
            return operation.get();
        } finally {
            LEGACY_KEY_SCOPE.remove();
        }
    }

    private boolean usesLegacyKeys() {
        return legacyReplay || Boolean.TRUE.equals(LEGACY_KEY_SCOPE.get());
    }

    /**
     * Registers routing metadata for host-side task maintenance. The registry is a separate
     * store namespace, never a file visible to agent filesystem tools. Each resolved scope has
     * its own key so concurrent registrations do not overwrite a shared list.
     */
    public void registerTaskScope(RuntimeContext rc, String agentId) {
        List<String> namespace = getNamespace(rc);
        if (acceptsContext.test(RuntimeContext.empty())
                && namespace.equals(getNamespace(RuntimeContext.empty()))) {
            return;
        }
        String key = validateAddresses ? taskScopeItemKey(namespace) : scopeKey(namespace);
        put(
                taskScopeNamespace(agentId),
                key,
                Map.of(
                        "namespace",
                        List.copyOf(namespace),
                        "userId",
                        rc.getUserId() == null ? "" : rc.getUserId(),
                        "sessionId",
                        rc.getSessionId() == null ? "" : rc.getSessionId()));
    }

    /**
     * Returns registered contexts for trusted task maintenance, including the default context.
     * This does not change the namespace used by ordinary filesystem operations.
     */
    public List<RuntimeContext> taskMaintenanceContexts(String agentId) {
        List<RuntimeContext> contexts = new ArrayList<>();
        Set<List<String>> visited = new LinkedHashSet<>();
        if (acceptsContext.test(RuntimeContext.empty())) {
            contexts.add(RuntimeContext.empty());
            visited.add(getNamespace(RuntimeContext.empty()));
        }
        final int pageSize = 64;
        for (int offset = 0; ; offset += pageSize) {
            List<StoreItem> page = store.search(taskScopeNamespace(agentId), pageSize, offset);
            for (StoreItem item : page) {
                Map<String, Object> value = item.value();
                RuntimeContext rc =
                        RuntimeContext.builder()
                                .userId((String) value.get("userId"))
                                .sessionId((String) value.get("sessionId"))
                                .build();
                // Ignore entries from incompatible namespace factories/configurations.
                if (acceptsContext.test(rc)) {
                    List<String> namespace = resolveNamespace(rc);
                    if (!namespace.equals(value.get("namespace")) || visited.contains(namespace)) {
                        continue;
                    }
                    try {
                        if (validateAddresses) store.validateAddress(namespace, "");
                    } catch (IllegalArgumentException invalidScope) {
                        // An old registration can exceed the current table's address limits.
                        continue;
                    }
                    visited.add(namespace);
                    contexts.add(rc);
                }
            }
            if (page.size() < pageSize) {
                return contexts;
            }
        }
    }

    private List<String> taskScopeNamespace(String agentId) {
        return List.of(
                "harness",
                "task-scopes",
                scopeKey(namespaceFactory.getNamespace(RuntimeContext.empty())),
                agentId);
    }

    private static String scopeKey(List<String> namespace) {
        return namespace.stream()
                .map(
                        segment ->
                                Base64.getUrlEncoder()
                                        .withoutPadding()
                                        .encodeToString(segment.getBytes(StandardCharsets.UTF_8)))
                .collect(java.util.stream.Collectors.joining("."));
    }

    private static String taskScopeItemKey(List<String> namespace) {
        String key = scopeKey(namespace);
        if (key.length() <= 255) {
            return key;
        }
        try {
            // Registry values already contain the full routing namespace and identity.
            return "sha256:"
                    + HexFormat.of()
                            .formatHex(
                                    MessageDigest.getInstance("SHA-256")
                                            .digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    /**
     * Returns the effective storage namespace for this call as an immutable snapshot.
     *
     * @param rc call identity; null is treated as an empty context
     * @return the namespace used for remote file operations
     */
    public List<String> storageNamespace(RuntimeContext rc) {
        return List.copyOf(getNamespace(rc != null ? rc : RuntimeContext.empty()));
    }

    private List<String> getNamespace(RuntimeContext rc) {
        var namespace = resolveNamespace(rc);
        if (validateAddresses) store.validateAddress(namespace, "");
        return namespace;
    }

    private List<String> resolveNamespace(RuntimeContext rc) {
        if (!acceptsContext.test(rc)) {
            throw new IllegalArgumentException(
                    "Remote workspace requires a valid runtime userId and, for SESSION scope,"
                            + " a sessionId");
        }
        List<String> ns = namespaceFactory.getNamespace(rc);
        if (ns == null || ns.isEmpty()) {
            throw new IllegalStateException("NamespaceFactory returned null or empty namespace");
        }
        return ns;
    }

    @Override
    public LsResult ls(RuntimeContext runtimeContext, String path) {
        String normalizedPath = normalizePath(path);
        List<FileInfo> infos = new ArrayList<>();
        Set<String> subdirs = new LinkedHashSet<>();
        List<String> files = new ArrayList<>();
        for (String key : listAllKeys(runtimeContext, normalizedPath)) {
            if (!matchesPathPrefix(key, normalizedPath)) {
                continue;
            }
            String relative = relativeTo(key, normalizedPath);
            if (relative == null || relative.isEmpty()) {
                continue;
            }
            int slash = relative.indexOf('/');
            if (slash >= 0) {
                subdirs.add(childPath(normalizedPath, relative.substring(0, slash)) + "/");
            } else {
                files.add(key);
            }
        }
        forEachFile(getNamespace(runtimeContext), files, item -> infos.add(fileInfoOf(item)));

        for (String subdir : subdirs) {
            infos.add(FileInfo.ofDir(subdir, ""));
        }
        infos.sort(Comparator.comparing(FileInfo::path));
        return LsResult.success(infos);
    }

    @Override
    public ReadResult read(RuntimeContext runtimeContext, String filePath, int offset, int limit) {
        StoreItem item = getFileItemForCallerPath(getNamespace(runtimeContext), filePath);
        if (item == null) {
            return ReadResult.notFound(filePath);
        }

        FileData fileData = convertItemToFileData(item);
        if (fileData == null) {
            return ReadResult.fail("Invalid file data for '" + filePath + "'");
        }

        if (!"text".equals(FilesystemUtils.getFileType(filePath))) {
            return ReadResult.success(fileData);
        }

        String content = fileData.content();
        if (content == null || content.isBlank()) {
            return ReadResult.success(fileData);
        }

        String[] lines = content.split("\n", -1);
        int startIdx = Math.max(0, offset);
        // Historical paging results can affect which mutations execute during replay.
        long requestedEnd = usesLegacyKeys() ? startIdx + limit : (long) startIdx + limit;
        int endIdx = limit > 0 ? (int) Math.min(requestedEnd, lines.length) : lines.length;

        if (startIdx >= lines.length) {
            return ReadResult.fail(
                    "Line offset " + offset + " exceeds file length (" + lines.length + " lines)");
        }

        StringBuilder sb = new StringBuilder();
        for (int i = startIdx; i < endIdx; i++) {
            if (i > startIdx) {
                sb.append('\n');
            }
            sb.append(lines[i]);
        }

        return ReadResult.success(
                new FileData(
                        sb.toString(),
                        fileData.encoding(),
                        fileData.createdAt(),
                        fileData.modifiedAt()));
    }

    @Override
    public WriteResult write(RuntimeContext runtimeContext, String filePath, String content) {
        if (usesLegacyKeys()) {
            List<String> ns = getNamespace(runtimeContext);
            boolean written =
                    putIfVersion(ns, filePath, fileDataToStoreValue(FileData.create(content)), 0L);
            return written ? WriteResult.ok(filePath) : WriteResult.alreadyExists(filePath);
        }
        AbstractFilesystem.validatePath(filePath);
        List<String> ns = getNamespace(runtimeContext);
        String key = canonicalKey(filePath);
        String legacy = legacyKey(key);
        if (legacy != null && store.get(ns, legacy) != null) {
            return WriteResult.alreadyExists(filePath);
        }
        // Both caller spellings use the same key for atomic create-if-absent.
        boolean written = putIfVersion(ns, key, fileDataToStoreValue(FileData.create(content)), 0L);
        if (!written) {
            return WriteResult.alreadyExists(filePath);
        }
        return WriteResult.ok(filePath);
    }

    /** Maximum CAS retry attempts for {@link #edit} under concurrent writers. */
    static final int EDIT_MAX_RETRIES = 5;

    @Override
    public WriteResult appendText(RuntimeContext runtimeContext, String filePath, String content) {
        AbstractFilesystem.validatePath(filePath);
        if (!supportsAtomicUpdates()) {
            return AbstractFilesystem.super.appendText(runtimeContext, filePath, content);
        }
        List<String> ns = getNamespace(runtimeContext);
        String canonical = canonicalKey(filePath);
        for (int attempt = 0; attempt < EDIT_MAX_RETRIES; attempt++) {
            StoreItem existing = getFileItem(ns, canonical);
            FileData updated;
            if (existing == null) {
                updated = FileData.create(content);
            } else {
                FileData data = convertItemToFileData(existing);
                if (data == null || !"utf-8".equalsIgnoreCase(data.encoding())) {
                    return WriteResult.fail("Cannot append text to '" + filePath + "'");
                }
                updated = data.withContent(data.content() + content);
            }
            if (putIfVersion(
                    ns,
                    existing == null ? canonical : existing.key(),
                    fileDataToStoreValue(updated),
                    existing == null ? 0L : existing.version())) {
                return WriteResult.ok(filePath);
            }
        }
        return WriteResult.fail("Append conflict on '" + filePath + "'");
    }

    @Override
    public EditResult edit(
            RuntimeContext runtimeContext,
            String filePath,
            String oldString,
            String newString,
            boolean replaceAll) {
        EditResult invalid = FilesystemUtils.validateEditArguments(oldString, newString);
        if (invalid != null) {
            return invalid;
        }

        List<String> ns = getNamespace(runtimeContext);
        // Bounded CAS retry loop: re-read the current version on each attempt and retry on
        // version mismatch. After EDIT_MAX_RETRIES failed CAS attempts we surface a conflict
        // error rather than spinning indefinitely.
        for (int attempt = 0; attempt < EDIT_MAX_RETRIES; attempt++) {
            StoreItem item = getFileItemForCallerPath(ns, filePath);
            if (item == null) {
                return EditResult.fail("Error: File '" + filePath + "' not found");
            }

            FileData fileData = convertItemToFileData(item);
            if (fileData == null) {
                return EditResult.fail("Error: Invalid file data");
            }

            String content = fileData.content() != null ? fileData.content() : "";
            FilesystemUtils.ReplacementResult result =
                    FilesystemUtils.stringReplacement(content, oldString, newString, replaceAll);

            if (!result.isSuccess()) {
                return EditResult.fail(result.error());
            }

            String newContent = result.content();
            int occurrences = result.occurrences();

            FileData updated = fileData.withContent(newContent);
            boolean ok =
                    putIfVersion(
                            ns,
                            usesLegacyKeys() ? filePath : item.key(),
                            fileDataToStoreValue(updated),
                            item.version());
            if (ok) {
                return EditResult.ok(filePath, occurrences);
            }
            // Version mismatch — another writer raced us. Re-read and retry.
        }
        return EditResult.fail(
                "Edit conflict on '"
                        + filePath
                        + "' after "
                        + EDIT_MAX_RETRIES
                        + " retries. Another writer is concurrently modifying this file.");
    }

    @Override
    public GrepResult grep(
            RuntimeContext runtimeContext, String pattern, String path, String glob) {
        return grepListing(runtimeContext, pattern, path, glob, false).result();
    }

    @Override
    public GrepListing grepWithListing(
            RuntimeContext rc, String pattern, String path, String glob) {
        // Subclasses may override either grep or exists. Preserve their public dispatch.
        if (getClass() != RemoteFilesystem.class) {
            return new GrepListing(grep(rc, pattern, path, glob), file -> exists(rc, file));
        }
        return grepListing(rc, pattern, path, glob, true);
    }

    private GrepListing grepListing(
            RuntimeContext runtimeContext,
            String pattern,
            String path,
            String glob,
            boolean indexKeys) {
        String normalizedPath = normalizePath(path);

        var globMatcher =
                glob == null || glob.isBlank()
                        ? null
                        : WorkspaceGlob.basename(glob, usesLegacyKeys());

        // A path may name a file, a directory, or both; `path` is documented as
        // "directory or file", so the exact key is a candidate even when the prefix scan
        // already found children.
        Set<String> keys = new LinkedHashSet<>(listAllKeys(runtimeContext, normalizedPath));
        String exactKey = existingKeyAt(runtimeContext, normalizedPath);
        if (exactKey != null) {
            keys.add(exactKey);
        }

        List<String> candidates = new ArrayList<>();
        for (String key : keys) {
            if (!matchesPathPrefix(key, normalizedPath)) {
                continue;
            }
            if (globMatcher != null) {
                String fileName = key.contains("/") ? key.substring(key.lastIndexOf('/') + 1) : key;
                if (!globMatcher.test(fileName)) {
                    continue;
                }
            }
            candidates.add(key);
        }

        List<GrepMatch> matches = new ArrayList<>();
        forEachFile(
                getNamespace(runtimeContext),
                candidates,
                item -> {
                    FileData fd = convertItemToFileData(item);
                    if (fd == null || fd.content() == null) {
                        return;
                    }
                    String[] lines = fd.content().split("\n", -1);
                    for (int i = 0; i < lines.length; i++) {
                        if (lines[i].contains(pattern)) {
                            matches.add(new GrepMatch(item.key(), i + 1, lines[i]));
                        }
                    }
                });
        GrepResult result = GrepResult.success(matches);
        if (!indexKeys) {
            return new GrepListing(result, file -> exists(runtimeContext, file));
        }
        // exists() includes virtual directories. Keep the unfiltered keys, not just grep hits.
        var visible = new TreeSet<String>();
        keys.forEach(key -> visible.add(canonicalKey(key)));
        return new GrepListing(
                result,
                file -> {
                    String key = normalizePath(file);
                    if (!key.equals(normalizedPath) && relativeTo(key, normalizedPath) == null) {
                        return exists(runtimeContext, file);
                    }
                    if (visible.contains(key)) {
                        return true;
                    }
                    String prefix = key.equals("/") ? "/" : key + "/";
                    String next = visible.ceiling(prefix);
                    return next != null && next.startsWith(prefix);
                });
    }

    @Override
    public GlobResult glob(RuntimeContext runtimeContext, String pattern, String path) {
        String normalizedPath = normalizePath(path);
        String effectivePattern = WorkspaceGlob.relativePattern(pattern);

        var matcher =
                usesLegacyKeys() || WorkspaceGlob.replayMatching()
                        ? WorkspaceGlob.replay(effectivePattern, true)
                        : WorkspaceGlob.recursive(effectivePattern);

        List<String> matched = new ArrayList<>();
        for (String key : listAllKeys(runtimeContext, normalizedPath)) {
            if (!matchesPathPrefix(key, normalizedPath)) {
                continue;
            }
            String relativePath = relativeTo(key, normalizedPath);
            if (relativePath == null || relativePath.isEmpty()) {
                continue;
            }
            if (matcher.test(relativePath)) {
                matched.add(key);
            }
        }
        List<FileInfo> results = new ArrayList<>();
        forEachFile(getNamespace(runtimeContext), matched, item -> results.add(fileInfoOf(item)));
        results.sort(Comparator.comparing(FileInfo::path));
        return GlobResult.success(results);
    }

    private void forEachFile(
            List<String> namespace,
            List<String> keys,
            java.util.function.Consumer<StoreItem> visit) {
        for (List<String> batch : KeyBatches.of(keys)) {
            store.getMany(namespace, batch).forEach(visit);
        }
    }

    @Override
    public List<FileUploadResponse> uploadFiles(
            RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files) {
        if (usesLegacyKeys()) {
            List<String> ns = getNamespace(runtimeContext);
            List<FileUploadResponse> responses = new ArrayList<>();
            for (Map.Entry<String, byte[]> entry : files) {
                String path = entry.getKey();
                FileData data = fileDataFromBytes(entry.getValue());
                put(ns, path, fileDataToStoreValue(data));
                responses.add(FileUploadResponse.success(path));
            }
            return responses;
        }
        List<String> errors = new ArrayList<>();
        List<String> validKeys = new ArrayList<>();
        for (Map.Entry<String, byte[]> entry : files) {
            if (entry == null) {
                errors.add("File entry must not be null");
                continue;
            }
            String error = transferPathError(entry.getKey());
            if (error == null && !usesLegacyKeys() && entry.getValue() == null) {
                error = "File content must not be null";
            }
            errors.add(error);
            if (error == null && !usesLegacyKeys()) {
                validKeys.add(canonicalKey(entry.getKey()));
            }
        }
        List<String> ns = getNamespace(runtimeContext);
        Set<String> legacyOnly =
                usesLegacyKeys() || validKeys.isEmpty()
                        ? Set.of()
                        : legacyOnlyKeys(ns, validKeys.stream());
        List<FileUploadResponse> responses = new ArrayList<>();
        for (int i = 0; i < files.size(); i++) {
            Map.Entry<String, byte[]> entry = files.get(i);
            String filePath = entry == null ? null : entry.getKey();
            if (errors.get(i) != null) {
                responses.add(FileUploadResponse.fail(filePath, errors.get(i)));
                continue;
            }
            FileData fileData = fileDataFromBytes(entry.getValue());
            // Last-write-wins: uploadFiles is the snapshot-push API (session mirror, audit-log
            // rotation, WorkspaceManager.writeUtf8WorkspaceRelative).
            String key =
                    usesLegacyKeys() ? filePath : overwriteKey(canonicalKey(filePath), legacyOnly);
            put(ns, key, fileDataToStoreValue(fileData));
            responses.add(FileUploadResponse.success(filePath));
        }
        return responses;
    }

    @Override
    public List<FileDownloadResponse> downloadFiles(
            RuntimeContext runtimeContext, List<String> paths) {
        List<String> ns = getNamespace(runtimeContext);
        List<FileDownloadResponse> responses = new ArrayList<>();
        for (String filePath : paths) {
            String error = transferPathError(filePath);
            if (error != null) {
                responses.add(FileDownloadResponse.fail(filePath, error));
                continue;
            }
            StoreItem item = getFileItemForCallerPath(ns, filePath);
            if (item == null) {
                responses.add(FileDownloadResponse.fail(filePath, "file_not_found"));
                continue;
            }

            FileData fd = convertItemToFileData(item);
            if (fd == null || fd.content() == null) {
                responses.add(FileDownloadResponse.fail(filePath, "invalid file data"));
                continue;
            }

            byte[] contentBytes;
            try {
                if ("base64".equals(fd.encoding())) {
                    contentBytes = Base64.getMimeDecoder().decode(fd.content());
                } else {
                    contentBytes = fd.content().getBytes(StandardCharsets.UTF_8);
                }
            } catch (IllegalArgumentException invalidContent) {
                if (usesLegacyKeys()) {
                    throw invalidContent;
                }
                responses.add(FileDownloadResponse.fail(filePath, "invalid file data"));
                continue;
            }
            responses.add(FileDownloadResponse.success(filePath, contentBytes));
        }
        return responses;
    }

    private String transferPathError(String path) {
        if (!usesLegacyKeys()) {
            try {
                AbstractFilesystem.validatePath(path);
            } catch (IllegalArgumentException invalidPath) {
                return invalidPath.getMessage();
            }
        }
        return null;
    }

    @Override
    public boolean exists(RuntimeContext runtimeContext, String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String normalized = normalizePath(path);

        List<String> ns = getNamespace(runtimeContext);
        if (usesLegacyKeys()) {
            // An exact slashless key was not visible to the old exists call. In an overlay
            // its presence must not replace a template copy with a different Durable receipt.
            return store.get(ns, normalized) != null
                    || legacyMutationKeys(ns, normalized).stream()
                            .map(RemoteFilesystem::legacyMutationPath)
                            .anyMatch(key -> key.startsWith(normalized + "/"));
        }
        if (getListedItem(ns, normalized) != null) {
            return true;
        }
        // Directory-like: any key under this prefix makes the path exist. One key is enough.
        // The root has no parent, so its prefix is the empty one, which covers both key shapes.
        String directoryPrefix = "/".equals(normalized) ? "/" : normalized + "/";
        for (String variant : prefixVariants(directoryPrefix)) {
            if (!store.listKeys(ns, variant, 1, 0).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public WriteResult delete(RuntimeContext runtimeContext, String path) {
        AbstractFilesystem.validatePath(path);
        List<String> ns = getNamespace(runtimeContext);
        String normalized = normalizePath(path);
        boolean replay = usesLegacyKeys();
        List<String> keys =
                replay ? legacyMutationKeys(ns, normalized) : keysAtOrUnder(ns, normalized);
        for (String key : keys) {
            store.delete(ns, replay ? legacyMutationPath(key) : key);
        }
        // idempotent — not found is still success
        return WriteResult.ok(path);
    }

    @Override
    public WriteResult move(RuntimeContext runtimeContext, String fromPath, String toPath) {
        AbstractFilesystem.validatePath(fromPath);
        AbstractFilesystem.validatePath(toPath);
        List<String> ns = getNamespace(runtimeContext);
        String normFrom = normalizePath(fromPath);
        String normTo = normalizePath(toPath);
        boolean replay = usesLegacyKeys();
        List<StoreItem> items;
        if (replay && !legacyReplay) {
            // Scoped replay can reach an ordinary store whose listing order differs from SEARCH.
            items = legacySearchMutationItems(ns, normFrom);
        } else {
            List<String> keys =
                    replay ? legacyMutationKeys(ns, normFrom) : keysAtOrUnder(ns, normFrom);
            items = new ArrayList<>();
            forEachFile(ns, keys, items::add);
        }
        if (items.isEmpty()) {
            return WriteResult.fail("Source does not exist: " + fromPath);
        }
        if (replay) {
            // Each PUT/DELETE pair occupies two consecutive finalization receipt slots.
            for (StoreItem item : items) {
                String key = legacyMutationPath(item.key());
                put(ns, normTo + key.substring(normFrom.length()), item.value());
                store.delete(ns, key);
            }
            return WriteResult.ok(toPath);
        }
        if (normFrom.equals(normTo)) {
            return WriteResult.ok(toPath);
        }

        Map<String, StoreItem> sources = new LinkedHashMap<>();
        for (StoreItem item : items) {
            String canonical = canonicalKey(item.key());
            if (canonical.equals(item.key())) {
                sources.put(canonical, item);
            } else {
                sources.putIfAbsent(canonical, item);
            }
        }
        Map<String, String> destinations = new LinkedHashMap<>();
        for (String source : sources.keySet()) {
            String suffix = "/".equals(normFrom) ? "" : source.substring(normFrom.length());
            destinations.put(source, canonicalKey(moveTarget(normTo, suffix)));
        }
        Set<String> legacyOnly = legacyOnlyKeys(ns, destinations.values().stream());
        Map<String, Map<String, Object>> targets = new LinkedHashMap<>();
        for (Map.Entry<String, StoreItem> source : sources.entrySet()) {
            String targetKey = overwriteKey(destinations.get(source.getKey()), legacyOnly);
            if (validateAddresses) store.validateAddress(ns, targetKey);
            targets.put(targetKey, source.getValue().value());
        }
        // Retire both source aliases, but keep any keys now used by the destination.
        List<String> obsoleteKeys = new ArrayList<>();
        for (StoreItem item : items) {
            String sourceKey = store.normalizesKeys() ? canonicalKey(item.key()) : item.key();
            if (!targets.containsKey(sourceKey)) {
                obsoleteKeys.add(item.key());
            }
        }
        return store.moveMany(ns, targets, obsoleteKeys)
                ? WriteResult.ok(toPath)
                : WriteResult.fail(
                        "Store cannot preserve the exact destination keys for: " + toPath);
    }

    // ==================== Internal helpers ====================

    private static String moveTarget(String directory, String suffix) {
        // Moving a subtree to the root must not join into "//child".
        return "/".equals(directory) && !suffix.isEmpty() ? suffix : directory + suffix;
    }

    private StoreItem getFileItemForCallerPath(List<String> namespace, String path) {
        if (!usesLegacyKeys()) {
            AbstractFilesystem.validatePath(path);
        }
        return usesLegacyKeys()
                ? store.get(namespace, path)
                : getFileItem(namespace, canonicalKey(path));
    }

    private StoreItem getListedItem(List<String> namespace, String path) {
        StoreItem item = store.get(namespace, path);
        String alternate = item == null ? alternateListedKey(path) : null;
        return alternate == null ? item : store.get(namespace, alternate);
    }

    private String alternateListedKey(String path) {
        if (usesLegacyKeys() && !"/".equals(path) && !store.normalizesKeys()) {
            return path.substring(1);
        }
        return legacyKey(path);
    }

    /** Normalizing stores strip all leading slashes; verbatim stores keep additional ones. */
    private String canonicalKey(String key) {
        if (key == null || key.isEmpty()) {
            return key;
        }
        if (!key.startsWith("/")) {
            return "/" + key;
        }
        if (key.length() > 1 && key.charAt(1) == '/' && store.normalizesKeys()) {
            int first = 2;
            while (first < key.length() && key.charAt(first) == '/') {
                first++;
            }
            return "/" + key.substring(first);
        }
        return key;
    }

    private String legacyKey(String canonical) {
        return hasLegacySpelling(canonical) && !store.normalizesKeys()
                ? canonical.substring(1)
                : null;
    }

    private static boolean hasLegacySpelling(String canonical) {
        return canonical != null && canonical.length() > 1 && canonical.charAt(1) != '/';
    }

    private StoreItem getFileItem(List<String> namespace, String canonical) {
        StoreItem item = store.get(namespace, canonical);
        if (item != null) {
            return item;
        }
        String legacy = legacyKey(canonical);
        return legacy == null ? null : store.get(namespace, legacy);
    }

    private Set<String> legacyOnlyKeys(List<String> namespace, Stream<String> canonicalKeys) {
        if (store.normalizesKeys()) {
            return Set.of();
        }
        List<String> legacyCandidates =
                canonicalKeys
                        .filter(RemoteFilesystem::hasLegacySpelling)
                        .map(key -> key.substring(1))
                        .distinct()
                        .toList();
        Set<String> legacyOnly = new LinkedHashSet<>();
        for (List<String> batch : KeyBatches.of(legacyCandidates)) {
            for (StoreItem item : store.getMany(namespace, batch)) {
                legacyOnly.add(canonicalKey(item.key()));
            }
        }
        // Canonical keys win, but only read those for which a legacy alias actually exists.
        for (List<String> batch : KeyBatches.of(new ArrayList<>(legacyOnly))) {
            for (StoreItem item : store.getMany(namespace, batch)) {
                legacyOnly.remove(item.key());
            }
        }
        return legacyOnly;
    }

    private static String overwriteKey(String canonical, Set<String> legacyOnly) {
        return canonical != null && legacyOnly.contains(canonical)
                ? canonical.substring(1)
                : canonical;
    }

    /**
     * Keys that name {@code normalizedPath} itself or anything beneath it, in both stored key
     * shapes. The root is only deleted as a file: removing "/" never removes the namespace.
     */
    private List<String> keysAtOrUnder(List<String> ns, String normalizedPath) {
        Set<String> keys = new LinkedHashSet<>();
        keys.add(store.normalizesKeys() ? normalizedPath.substring(1) : normalizedPath);
        if ("/".equals(normalizedPath)) {
            return new ArrayList<>(keys);
        }
        String legacy = alternateListedKey(normalizedPath);
        if (legacy != null) {
            keys.add(legacy);
        }
        for (String variant : prefixVariants(normalizedPath + "/")) {
            keys.addAll(keysUnderPrefix(ns, variant));
        }
        return new ArrayList<>(keys);
    }

    private List<String> legacyMutationKeys(List<String> namespace, String path) {
        if (!legacyReplay) {
            return legacySearchMutationItems(namespace, path).stream().map(StoreItem::key).toList();
        }
        // Durable lists keys in SEARCH order. Keep both raw key shapes together and read values
        // only for a move, retaining duplicate normalized paths in the receipt sequence.
        return keysUnderPrefix(namespace, "").stream()
                .filter(key -> matchesLegacyMutationPath(key, path))
                .toList();
    }

    private List<StoreItem> legacySearchMutationItems(List<String> namespace, String path) {
        // This is the historical SEARCH page size and order, even for prefix-capable stores.
        int pageSize = 100;
        List<StoreItem> matches = new ArrayList<>();
        for (int offset = 0; ; offset += pageSize) {
            List<StoreItem> page = store.search(namespace, pageSize, offset);
            for (StoreItem item : page) {
                if (matchesLegacyMutationPath(item.key(), path)) {
                    matches.add(item);
                }
            }
            if (page.size() < pageSize) {
                return matches;
            }
        }
    }

    private static boolean matchesLegacyMutationPath(String key, String path) {
        String normalized = legacyMutationPath(key);
        return normalized.equals(path) || normalized.startsWith(path + "/");
    }

    private static String legacyMutationPath(String key) {
        return key.startsWith("/") ? key : "/" + key;
    }

    private List<String> keysUnderPrefix(List<String> namespace, String prefix) {
        List<String> keys = new ArrayList<>();
        for (int offset = 0; ; ) {
            List<String> page = store.listKeys(namespace, prefix, LIST_PAGE_SIZE, offset);
            if (page.isEmpty()) {
                return keys;
            }
            keys.addAll(page);
            offset = Math.addExact(offset, page.size());
        }
    }

    private static FileInfo fileInfoOf(StoreItem item) {
        FileData data = convertItemToFileData(item);
        int size = data != null && data.content() != null ? data.content().length() : 0;
        String modifiedAt = data != null && data.modifiedAt() != null ? data.modifiedAt() : "";
        return FileInfo.ofFile(item.key(), size, modifiedAt);
    }

    private static FileData convertItemToFileData(StoreItem item) {
        if (item == null || item.value() == null) {
            return null;
        }
        Map<String, Object> value = item.value();
        Object contentObj = value.get("content");
        if (contentObj == null) {
            return null;
        }

        String content;
        if (contentObj instanceof List<?> list) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    sb.append('\n');
                }
                sb.append(list.get(i));
            }
            content = sb.toString();
        } else if (contentObj instanceof String s) {
            content = s;
        } else {
            return null;
        }

        String encoding =
                value.containsKey("encoding") ? String.valueOf(value.get("encoding")) : "utf-8";
        String createdAt =
                value.containsKey("created_at") ? String.valueOf(value.get("created_at")) : null;
        String modifiedAt =
                value.containsKey("modified_at") ? String.valueOf(value.get("modified_at")) : null;

        return new FileData(content, encoding, createdAt, modifiedAt);
    }

    private static FileData fileDataFromBytes(byte[] content) {
        try {
            return FileData.create(FilesystemUtils.decodeUtf8Strict(content), "utf-8");
        } catch (CharacterCodingException e) {
            return FileData.create(Base64.getEncoder().encodeToString(content), "base64");
        }
    }

    private static Map<String, Object> fileDataToStoreValue(FileData fd) {
        Map<String, Object> result = new HashMap<>();
        result.put("content", fd.content());
        result.put("encoding", fd.encoding());
        if (fd.createdAt() != null) {
            result.put("created_at", fd.createdAt());
        }
        if (fd.modifiedAt() != null) {
            result.put("modified_at", fd.modifiedAt());
        }
        return result;
    }

    /**
     * Lists stored keys under a directory, sorted.
     *
     * <p>Both key shapes exist in deployed verbatim stores. Keep the canonical key when both
     * shapes exist unless replay needs the original listing of both.
     */
    private List<String> listAllKeys(RuntimeContext runtimeContext, String normalizedPath) {
        String prefix = "/".equals(normalizedPath) ? "/" : normalizedPath + "/";
        List<String> ns = getNamespace(runtimeContext);
        Set<String> keys = new LinkedHashSet<>();
        for (String variant : prefixVariants(prefix)) {
            keys.addAll(keysUnderPrefix(ns, variant));
        }
        if (!usesLegacyKeys() && !store.normalizesKeys()) {
            keys.removeIf(
                    key ->
                            !key.isEmpty()
                                    && !key.startsWith("/")
                                    && keys.contains(canonicalKey(key)));
        }
        List<String> ordered = new ArrayList<>(keys);
        ordered.sort(Comparator.naturalOrder());
        return ordered;
    }

    /**
     * The stored key for a path that may itself be a file, or {@code null} when nothing lives
     * there. A path can name both a file and a directory in the store.
     */
    private String existingKeyAt(RuntimeContext runtimeContext, String normalizedPath) {
        if ("/".equals(normalizedPath)) {
            return null;
        }
        StoreItem item = getListedItem(getNamespace(runtimeContext), normalizedPath);
        return item == null ? null : item.key();
    }

    /**
     * Prefixes that name the same place. A store that normalizes key shape has one shape only; at
     * the root the empty prefix covers both shapes in one scan.
     */
    private List<String> prefixVariants(String prefix) {
        if ("/".equals(prefix)) {
            return List.of("");
        }
        if (store.normalizesKeys()) {
            return List.of(prefix.substring(1));
        }
        String alternate = alternateListedKey(prefix);
        return alternate == null ? List.of(prefix) : List.of(prefix, alternate);
    }

    /** Both stored key shapes for a prefix: with and without the leading slash. */
    private static String childPath(String parent, String name) {
        return "/".equals(parent) ? "/" + name : parent + "/" + name;
    }

    /** Returns the same backend path that move and delete use for a mount boundary check. */
    public String normalizeMutationPath(String path) {
        return normalizePath(path);
    }

    private String normalizePath(String path) {
        if (path == null || path.isBlank() || (!usesLegacyKeys() && ".".equals(path))) {
            return "/";
        }
        if (!usesLegacyKeys()) {
            AbstractFilesystem.validatePath(path);
        }
        String normalized =
                usesLegacyKeys() ? (path.startsWith("/") ? path : "/" + path) : canonicalKey(path);
        if (!"/".equals(normalized) && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private boolean matchesPathPrefix(String key, String normalizedPath) {
        return key.equals(normalizedPath)
                || ((usesLegacyKeys() || hasLegacySpelling(normalizedPath))
                        && key.equals(normalizedPath.substring(1)))
                || relativeTo(key, normalizedPath) != null;
    }

    /**
     * Path of {@code key} relative to a directory, or {@code null} when the key is not inside it.
     * Accepts both stored shapes: keys with and without the leading slash.
     */
    private String relativeTo(String key, String normalizedPath) {
        if ("/".equals(normalizedPath)) {
            return key.startsWith("/") ? key.substring(1) : key;
        }
        if (key.startsWith(normalizedPath + "/")) {
            return key.substring(normalizedPath.length() + 1);
        }
        if ((usesLegacyKeys() || hasLegacySpelling(normalizedPath))
                && key.startsWith(normalizedPath.substring(1) + "/")) {
            return key.substring(normalizedPath.length());
        }
        return null;
    }
}
