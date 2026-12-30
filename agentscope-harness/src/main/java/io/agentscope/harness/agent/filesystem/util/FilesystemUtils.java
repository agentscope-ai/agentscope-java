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
package io.agentscope.harness.agent.filesystem.util;

import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.CompositeFilesystem;
import io.agentscope.harness.agent.filesystem.RoutedSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Set;

/**
 * Shared utility functions for filesystem implementations.
 */
public final class FilesystemUtils {

    /**
     * Comparable key for a listed entry: separators unified, leading {@code ./} and leading or
     * trailing slashes dropped. Layers spell the same entry differently -- a virtual layer reports
     * {@code /src/}, a namespaced one {@code src/} -- so merging on the raw spelling lists one entry
     * twice and never lets the upper layer win.
     */
    public static String entryKey(String path) {
        String key = path == null ? "" : path.replace('\\', '/');
        while (key.startsWith("./")) {
            key = key.substring(2);
        }
        while (key.startsWith("/")) {
            key = key.substring(1);
        }
        while (key.endsWith("/")) {
            key = key.substring(0, key.length() - 1);
        }
        return key;
    }

    /**
     * Resolves {@code path} to where it lands on disk, through the nearest existing ancestor, so
     * a file that does not exist yet still resolves through a linked directory. Symbolic links are
     * followed and casing matches the on-disk form. {@code null} when nothing along it resolves.
     */
    public static Path physicalPath(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        Path existing = absolute;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            return null;
        }
        try {
            return existing.toRealPath().resolve(existing.relativize(absolute));
        } catch (java.io.IOException e) {
            return null;
        }
    }

    private FilesystemUtils() {}

    /** Decode UTF-8 strictly, rejecting malformed or unmappable byte sequences. */
    public static String decodeUtf8Strict(byte[] bytes) throws CharacterCodingException {
        CharsetDecoder decoder =
                StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
        return decoder.decode(ByteBuffer.wrap(bytes)).toString();
    }

    private static final Set<String> BINARY_EXTENSIONS =
            Set.of(
                    ".png", ".jpg", ".jpeg", ".gif", ".webp", ".heic", ".heif", ".bmp", ".ico",
                    ".svg", ".mp4", ".mpeg", ".mov", ".avi", ".flv", ".mpg", ".webm", ".wmv",
                    ".3gpp", ".wav", ".mp3", ".aiff", ".aac", ".ogg", ".flac", ".pdf", ".ppt",
                    ".pptx", ".doc", ".docx", ".xls", ".xlsx", ".zip", ".tar", ".gz", ".bz2", ".7z",
                    ".rar", ".class", ".jar", ".war", ".ear", ".so", ".dll", ".dylib", ".exe");

    /**
     * Classify a file as "text" or "binary" based on extension.
     */
    public static String getFileType(String path) {
        if (path == null) {
            return "text";
        }
        int dot = path.lastIndexOf('.');
        if (dot < 0) {
            return "text";
        }
        String ext = path.substring(dot).toLowerCase();
        return BINARY_EXTENSIONS.contains(ext) ? "binary" : "text";
    }

    /** Result of a string replacement operation. */
    public record ReplacementResult(String content, int occurrences, String error) {

        public static ReplacementResult success(String content, int occurrences) {
            return new ReplacementResult(content, occurrences, null);
        }

        public static ReplacementResult error(String message) {
            return new ReplacementResult(null, 0, message);
        }

        public boolean isSuccess() {
            return error == null;
        }
    }

    /**
     * Validates {@code edit()} arguments shared by every filesystem implementation.
     *
     * <p>Both are rejected uniformly so all implementations behave identically: a {@code null}
     * {@code newString} is not a deletion (pass {@code ""} for that, which keeps the normal
     * replacement semantics and occurrence count), and an empty {@code oldString} is invalid.
     * {@link #countOccurrences} defensively treats an empty substring as zero matches.
     *
     * @return an {@link EditResult#fail} result when the arguments are invalid, otherwise
     *         {@code null} to signal that the edit may proceed
     */
    public static EditResult validateEditArguments(String oldStr, String newStr) {
        if (oldStr == null || oldStr.isEmpty()) {
            return EditResult.fail("Error: oldString must not be null or empty");
        }
        if (newStr == null) {
            return EditResult.fail(
                    "Error: newString must not be null; pass an empty string to delete the"
                            + " matched text");
        }
        return null;
    }

    /**
     * Perform string replacement with occurrence validation.
     *
     * @return {@code Object[]} of {@code [newContent, occurrenceCount]} on success, or a
     *         single-element array {@code [errorMessage]} on failure
     * @deprecated superseded by {@link #stringReplacement(String, String, String, boolean)}.
     *     This compatibility bridge preserves the exact string-matching behavior of the
     *     published v2.0.1-v2.0.3 implementation, including line endings. The typed method
     *     normalizes CRLF/lone-CR to LF.
     */
    @Deprecated
    public static Object[] performStringReplacement(
            String content, String oldString, String newString, boolean replaceAll) {
        ReplacementResult result = replaceExact(content, oldString, newString, replaceAll);
        if (!result.isSuccess()) {
            return new Object[] {result.error()};
        }
        return new Object[] {result.content(), result.occurrences()};
    }

    /**
     * Perform string replacement with occurrence validation.
     *
     * <p>Line endings are normalized to {@code \n} on the content and on both patterns first, so
     * a caller need not care whether the file uses CRLF or lone CR. The returned content is
     * therefore always LF-terminated: on a Unix-style filesystem CRLF is a defect worth removing,
     * and every implementation must agree on this or the same edit would match on one backend and
     * not on another.
     *
     * @return {@link ReplacementResult#success(String, int)} on success, or
     *         {@link ReplacementResult#error(String)} on failure
     */
    public static ReplacementResult stringReplacement(
            String content, String oldString, String newString, boolean replaceAll) {
        if (oldString == null || oldString.isEmpty()) {
            return ReplacementResult.error("Error: oldString must not be null or empty");
        }
        if (newString == null) {
            return ReplacementResult.error(
                    "Error: newString must not be null; pass an empty string to delete the"
                            + " matched text");
        }
        String normalizedContent = normalizeLineEndings(content);
        String normalizedOld = normalizeLineEndings(oldString);
        String normalizedNew = normalizeLineEndings(newString);

        return replaceExact(normalizedContent, normalizedOld, normalizedNew, replaceAll);
    }

    /** Exact-string replacement used by the deprecated compatibility bridge. */
    private static ReplacementResult replaceExact(
            String content, String oldString, String newString, boolean replaceAll) {
        if (oldString == null || oldString.isEmpty()) {
            return ReplacementResult.error("Error: oldString must not be null or empty");
        }
        if (newString == null) {
            return ReplacementResult.error(
                    "Error: newString must not be null; pass an empty string to delete the"
                            + " matched text");
        }

        int occurrences = countOccurrences(content, oldString);

        if (occurrences == 0) {
            return ReplacementResult.error("Error: String not found in file: '" + oldString + "'");
        }

        if (occurrences > 1 && !replaceAll) {
            return ReplacementResult.error(
                    "Error: String '"
                            + oldString
                            + "' appears "
                            + occurrences
                            + " times in file. "
                            + "Use replaceAll=true to replace all instances, or provide a more"
                            + " specific string with surrounding context.");
        }

        String newContent;
        if (replaceAll) {
            newContent = content.replace(oldString, newString);
        } else {
            int idx = content.indexOf(oldString);
            newContent =
                    content.substring(0, idx)
                            + newString
                            + content.substring(idx + oldString.length());
        }
        return ReplacementResult.success(newContent, occurrences);
    }

    /** Normalize CRLF and lone CR to LF. */
    private static String normalizeLineEndings(String text) {
        if (text.indexOf('\r') < 0) {
            return text;
        }
        return text.replace("\r\n", "\n").replace("\r", "\n");
    }

    /** Count non-overlapping occurrences of a substring; an empty substring has zero matches. */
    public static int countOccurrences(String text, String sub) {
        if (sub == null || sub.isEmpty()) {
            return 0;
        }
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(sub, idx)) >= 0) {
            count++;
            idx += sub.length();
        }
        return count;
    }

    /** Shell-escape a string for safe use in shell commands. */
    public static String shellQuote(String s) {
        if (s == null || s.isEmpty()) {
            return "''";
        }
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /**
     * Resolves the innermost filesystem reachable through delegate-style wrappers. A wrapper that
     * exposes a public {@code delegate()} accessor or a {@code delegate} field assignable to
     * {@link AbstractFilesystem} is transparently followed, so capability checks (shell tool
     * registration, normalizer and shell-policy wiring) classify the wrapped filesystem rather
     * than the wrapper (#3671). Routing layers are unwrapped through {@link #primaryBackend},
     * and overlays stay as-is (they already expose their upper layer's capabilities).
     */
    public static AbstractFilesystem unwrap(AbstractFilesystem filesystem) {
        AbstractFilesystem current = filesystem;
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        while (seen.add(System.identityHashCode(current))) {
            AbstractFilesystem next = delegateOf(current);
            if (next == null) {
                AbstractFilesystem backend = primaryBackend(current);
                if (backend == null || backend == current) {
                    return current;
                }
                current = backend;
                continue;
            }
            current = next;
        }
        return current;
    }

    /** Returns the wrapped filesystem, or {@code null} when this is not a delegating wrapper. */
    private static AbstractFilesystem delegateOf(AbstractFilesystem fs) {
        try {
            java.lang.reflect.Method accessor = fs.getClass().getMethod("delegate");
            if (AbstractFilesystem.class.isAssignableFrom(accessor.getReturnType())) {
                return (AbstractFilesystem) accessor.invoke(fs);
            }
        } catch (NoSuchMethodException ignored) {
            // fall through to the field convention
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
        try {
            java.lang.reflect.Field field = fs.getClass().getDeclaredField("delegate");
            if (AbstractFilesystem.class.isAssignableFrom(field.getType())) {
                field.setAccessible(true);
                return (AbstractFilesystem) field.get(fs);
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return null;
        }
        return null;
    }

    /**
     * Unwraps routing layers to the filesystem serving unrouted paths. Overlays are returned as-is:
     * one filesystem already exposing its upper layer's capabilities.
     */
    public static AbstractFilesystem primaryBackend(AbstractFilesystem filesystem) {
        AbstractFilesystem current = filesystem;
        while (current instanceof CompositeFilesystem
                || current instanceof RoutedSandboxFilesystem) {
            AbstractFilesystem next =
                    current instanceof CompositeFilesystem composite
                            ? composite.getDefaultBackend()
                            : ((RoutedSandboxFilesystem) current).primary();
            if (next == current) {
                return current;
            }
            current = next;
        }
        return current;
    }
}
