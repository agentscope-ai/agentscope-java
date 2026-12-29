/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.agentscope.core.internal;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Resolves files below a configured directory, including files that have yet to be created. */
public final class ContainedPaths {

    private ContainedPaths() {}

    /** Resolve a relative path and reject targets outside the configured directory. */
    public static Path resolve(Path baseDir, Path relative) {
        if (relative.getRoot() != null) {
            throw new IllegalArgumentException("A relative path is required");
        }
        try {
            Path base = resolveExistingPrefix(baseDir.toAbsolutePath());
            Path target = resolveExistingPrefix(base.resolve(relative).normalize());
            if (target.equals(base) || !target.startsWith(base)) {
                throw new IllegalArgumentException("Path escapes its configured directory");
            }
            return target;
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to resolve path", e);
        }
    }

    private static Path resolveExistingPrefix(Path path) throws IOException {
        // Resolve links on Windows as well as Unix. Keep dangling links in the existing
        // prefix so toRealPath fails instead of treating them as new files.
        Path existing = path;
        while (existing.getParent() != null
                && Files.notExists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        return existing.toRealPath().resolve(existing.relativize(path));
    }
}
