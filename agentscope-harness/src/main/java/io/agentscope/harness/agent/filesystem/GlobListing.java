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
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.ListingResult;
import java.util.function.Predicate;

/** Glob matches and an existence check for the enumerated directory, including nonmatching keys. */
public record GlobListing(GlobResult result, boolean truncated, Predicate<String> exists) {
    public GlobListing(GlobResult result, Predicate<String> exists) {
        this(result, false, exists);
    }

    public GlobListing(ListingResult<GlobResult> page, Predicate<String> exists) {
        this(page.result(), page.truncated(), exists);
    }

    /** A backend that can reuse its search listing when merging an overlay. */
    public interface Source {
        GlobListing globWithListing(RuntimeContext rc, String pattern, String path);

        Predicate<String> globPresence(RuntimeContext rc, String path);
    }

    static Predicate<String> presence(AbstractFilesystem fs, RuntimeContext rc, String scope) {
        if (fs instanceof Source source && !WorkspaceGlob.replayMatching()) {
            return source.globPresence(rc, scope);
        }
        return file -> fs.exists(rc, file);
    }

    static GlobListing search(
            AbstractFilesystem fs, RuntimeContext rc, String pattern, String path) {
        if (WorkspaceGlob.replayMatching()) {
            return new GlobListing(fs.glob(rc, pattern, path), file -> fs.exists(rc, file));
        }
        if (fs instanceof Source source) {
            return source.globWithListing(rc, pattern, path);
        }
        return new GlobListing(fs.globDetailed(rc, pattern, path), file -> fs.exists(rc, file));
    }
}
