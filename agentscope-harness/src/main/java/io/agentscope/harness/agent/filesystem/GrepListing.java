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
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.ListingResult;
import java.util.function.Predicate;

/** Grep hits and an existence check for paths in that search, including nonmatching files. */
public record GrepListing(GrepResult result, boolean truncated, Predicate<String> exists) {
    public GrepListing(GrepResult result, Predicate<String> exists) {
        this(result, false, exists);
    }

    public GrepListing(ListingResult<GrepResult> page, Predicate<String> exists) {
        this(page.result(), page.truncated(), exists);
    }

    /** A backend that can reuse its search listing when merging an overlay. */
    public interface Source {
        GrepListing grepWithListing(RuntimeContext rc, String pattern, String path, String glob);
    }

    static GrepListing search(
            AbstractFilesystem fs, RuntimeContext rc, String pattern, String path, String glob) {
        if (WorkspaceGlob.replayMatching()) {
            return new GrepListing(fs.grep(rc, pattern, path, glob), file -> fs.exists(rc, file));
        }
        if (fs instanceof Source source) {
            return source.grepWithListing(rc, pattern, path, glob);
        }
        return new GrepListing(
                fs.grepDetailed(rc, pattern, path, glob), file -> fs.exists(rc, file));
    }
}
