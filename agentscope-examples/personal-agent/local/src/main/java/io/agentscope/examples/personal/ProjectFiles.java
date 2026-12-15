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
package io.agentscope.examples.personal;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.durable.DurableJson;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.FileUploadResponse;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.workspace.LocalFsMode;
import io.agentscope.harness.agent.workspace.PathPolicy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Per-file undo for small text changes made through the project filesystem. */
final class ProjectFiles extends LocalFilesystem {
    record Change(String path, String before, String after) {}

    private final Path changes;
    private final RuntimeContext ctx = RuntimeContext.empty();

    ProjectFiles(Path project, Path home) throws IOException {
        super(
                project.getParent(),
                LocalFsMode.ROOTED,
                PathPolicy.empty(),
                10,
                rc -> List.of(project.getFileName().toString()));
        namespaceBoundary(true);
        excludeSubtree(home.getParent());
        excludeSubtree(home.getParent().getParent().resolve("managed"));
        excludeSubtree(Path.of(System.getProperty("user.home"), ".saa", "managed"));
        excludeSubtree(project.resolve(".git"));
        changes = Files.createDirectories(home.resolve("changes"));
    }

    private Path recordPath(String path) {
        return changes.resolve(DurableJson.digest(path) + ".json");
    }

    private String text(String path) {
        var file = stat(ctx, path);
        if (file.isEmpty()) return null;
        if (file.get().isDirectory() || file.get().size() > 1024 * 1024)
            throw new IllegalArgumentException("Only text files up to 1 MiB support undo");
        var content = downloadFiles(ctx, List.of(path)).get(0);
        if (!content.isSuccess()) throw new IllegalArgumentException("Unreadable file");
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .decode(ByteBuffer.wrap(content.content()))
                    .toString();
        } catch (IOException ex) {
            throw new IllegalArgumentException("Expected a UTF-8 file");
        }
    }

    private void record(String path, String before, String after) {
        if (Objects.equals(before, after)) return;
        try {
            var tmp = Files.createTempFile(changes, "change-", ".tmp");
            Files.writeString(tmp, DurableJson.value(new Change(path, before, after)).toString());
            Files.move(
                    tmp,
                    recordPath(path),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized WriteResult write(RuntimeContext context, String path, String content) {
        var result = super.write(context, path, content);
        if (result.isSuccess()) record(path, null, content);
        return result;
    }

    @Override
    public synchronized EditResult edit(
            RuntimeContext context, String path, String old, String replacement, boolean all) {
        var before = text(path);
        var result = super.edit(context, path, old, replacement, all);
        if (result.isSuccess()) record(path, before, text(path));
        return result;
    }

    @Override
    public synchronized List<FileUploadResponse> uploadFiles(
            RuntimeContext context, List<Map.Entry<String, byte[]>> files) {
        var before = files.stream().map(f -> text(f.getKey())).toList();
        var result = super.uploadFiles(context, files);
        for (int i = 0; i < files.size(); i++)
            if (result.get(i).isSuccess())
                record(
                        files.get(i).getKey(),
                        before.get(i),
                        new String(files.get(i).getValue(), StandardCharsets.UTF_8));
        return result;
    }

    @Override
    public synchronized WriteResult delete(RuntimeContext context, String path) {
        var before = text(path);
        var result = super.delete(context, path);
        if (result.isSuccess()) record(path, before, null);
        return result;
    }

    synchronized Change change(String path, boolean undo) throws IOException {
        var file = recordPath(path);
        if (!Files.exists(file)) throw new IllegalArgumentException("No recorded change");
        var item = DurableJson.convert(DurableJson.parse(Files.readString(file)), Change.class);
        if (undo) {
            if (!path.equals(item.path) || !Objects.equals(text(path), item.after))
                throw new IllegalArgumentException(
                        "File changed externally; review before restoring");
            boolean ok =
                    item.before == null
                            ? super.delete(ctx, path).isSuccess()
                            : item.after == null
                                    ? super.write(ctx, path, item.before).isSuccess()
                                    : super.uploadFiles(
                                                    ctx,
                                                    List.of(
                                                            Map.entry(
                                                                    path,
                                                                    item.before.getBytes(
                                                                            StandardCharsets
                                                                                    .UTF_8))))
                                            .get(0)
                                            .isSuccess();
            if (!ok) throw new IllegalArgumentException("Cannot restore the file");
            Files.delete(file);
        }
        return item;
    }
}
