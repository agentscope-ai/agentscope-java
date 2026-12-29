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
package io.agentscope.harness.agent.filesystem;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.AtomicJournalStorage;
import io.agentscope.harness.agent.filesystem.internal.ListingCompatibility;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.ListingResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Filesystem wrapper that substitutes a fixed {@link RuntimeContext} on every delegated call,
 * ignoring whatever RC the caller supplies.
 *
 * <p>Used by {@code HarnessAgent.workspaceFor(userId, sessionId)} to construct an out-of-band
 * {@link io.agentscope.harness.agent.workspace.WorkspaceManager} view bound to an explicit user
 * identity. Controllers acting on another user's namespace can pass {@link RuntimeContext#empty()}
 * downstream; this wrapper ensures the namespace factory underneath still receives the baked-in
 * identity rather than the (empty) caller context.
 */
public final class BakedContextFilesystem
        implements AbstractFilesystem, WorkspaceGlob.View, GrepListing.Source, GlobListing.Source {

    @Override
    public GlobListing globWithListing(RuntimeContext rc, String pattern, String path) {
        return GlobListing.search(delegate, bakedRc, pattern, path);
    }

    @Override
    public Predicate<String> globPresence(RuntimeContext rc, String path) {
        return GlobListing.presence(delegate, bakedRc, path);
    }

    @Override
    public WorkspaceGlob.Origins globOrigins(RuntimeContext rc, String scope) {
        return WorkspaceGlob.origins(delegate, bakedRc, scope);
    }

    @Override
    public GrepListing grepWithListing(
            RuntimeContext rc, String pattern, String path, String glob) {
        return GrepListing.search(delegate, bakedRc, pattern, path, glob);
    }

    @Override
    public boolean testGlobOrigin(
            RuntimeContext rc, String path, Predicate<AbstractFilesystem> test) {
        return WorkspaceGlob.testOrigin(delegate, bakedRc, path, test);
    }

    @Override
    public boolean requiresLegacyFilesystemReplay() {
        return delegate.requiresLegacyFilesystemReplay();
    }

    @Override
    public <T> T readSnapshot(Supplier<T> read) {
        return delegate.readSnapshot(read);
    }

    private final AbstractFilesystem delegate;
    private final RuntimeContext bakedRc;

    public BakedContextFilesystem(AbstractFilesystem delegate, RuntimeContext bakedRc) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.bakedRc = bakedRc != null ? bakedRc : RuntimeContext.empty();
    }

    @Override
    public AtomicJournalStorage journalStorage(RuntimeContext runtimeContext) {
        return delegate.journalStorage(bakedRc);
    }

    @Override
    public LsResult ls(RuntimeContext runtimeContext, String path) {
        return ListingCompatibility.legacyLs(lsDetailed(runtimeContext, path));
    }

    @Override
    public ListingResult<LsResult> lsDetailed(RuntimeContext runtimeContext, String path) {
        if (OverlayFilesystem.legacyListing() || requiresLegacyFilesystemReplay()) {
            return ListingResult.of(delegate.ls(bakedRc, path));
        }
        return delegate.lsDetailed(bakedRc, path);
    }

    @Override
    public ReadResult read(RuntimeContext runtimeContext, String filePath, int offset, int limit) {
        return delegate.read(bakedRc, filePath, offset, limit);
    }

    @Override
    public WriteResult write(RuntimeContext runtimeContext, String filePath, String content) {
        return delegate.write(bakedRc, filePath, content);
    }

    @Override
    public WriteResult appendText(RuntimeContext runtimeContext, String filePath, String content) {
        return delegate.appendText(bakedRc, filePath, content);
    }

    @Override
    public EditResult edit(
            RuntimeContext runtimeContext,
            String filePath,
            String oldString,
            String newString,
            boolean replaceAll) {
        return delegate.edit(bakedRc, filePath, oldString, newString, replaceAll);
    }

    @Override
    public GrepResult grep(
            RuntimeContext runtimeContext, String pattern, String path, String glob) {
        return ListingCompatibility.legacyGrep(grepDetailed(runtimeContext, pattern, path, glob));
    }

    @Override
    public ListingResult<GrepResult> grepDetailed(
            RuntimeContext runtimeContext, String pattern, String path, String glob) {
        if (WorkspaceGlob.replayMatching() || requiresLegacyFilesystemReplay()) {
            return ListingResult.of(delegate.grep(bakedRc, pattern, path, glob));
        }
        return delegate.grepDetailed(bakedRc, pattern, path, glob);
    }

    @Override
    public GlobResult glob(RuntimeContext runtimeContext, String pattern, String path) {
        return ListingCompatibility.legacyGlob(globDetailed(runtimeContext, pattern, path));
    }

    @Override
    public ListingResult<GlobResult> globDetailed(
            RuntimeContext runtimeContext, String pattern, String path) {
        if (WorkspaceGlob.replayMatching() || requiresLegacyFilesystemReplay()) {
            return ListingResult.of(delegate.glob(bakedRc, pattern, path));
        }
        return delegate.globDetailed(bakedRc, pattern, path);
    }

    @Override
    public List<FileUploadResponse> uploadFiles(
            RuntimeContext runtimeContext, List<Map.Entry<String, byte[]>> files) {
        return delegate.uploadFiles(bakedRc, files);
    }

    @Override
    public List<FileDownloadResponse> downloadFiles(
            RuntimeContext runtimeContext, List<String> paths) {
        return delegate.downloadFiles(bakedRc, paths);
    }

    @Override
    public WriteResult delete(RuntimeContext runtimeContext, String path) {
        return delegate.delete(bakedRc, path);
    }

    @Override
    public WriteResult move(RuntimeContext runtimeContext, String fromPath, String toPath) {
        return delegate.move(bakedRc, fromPath, toPath);
    }

    @Override
    public boolean exists(RuntimeContext runtimeContext, String path) {
        return delegate.exists(bakedRc, path);
    }
}
