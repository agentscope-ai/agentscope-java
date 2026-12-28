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
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.sandbox.BaseSandboxFilesystem;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Compiles globs for workspace keys. Only '/' separates segments; matching does not validate,
 * normalize, or case-fold the key as a host path.
 */
public final class WorkspaceGlob {

    private static final ThreadLocal<Boolean> REPLAY_MATCHING = new ThreadLocal<>();
    // Mount names are workspace keys, not host paths. Apply host case/Unicode rules
    // to their slash-separated spelling without constructing a Path from the virtual prefix.
    private static final int HOST_FLAGS = hostFlags(FileSystems.getDefault());

    static int hostFlags(FileSystem fs) {
        if ("\\".equals(fs.getSeparator())) {
            return Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
        }
        // U+037E (Greek question mark) is canonically equivalent to an ASCII semicolon.
        // Keep the native Path representable even when the process uses the C locale.
        return fs.getPathMatcher("glob:\u037e").matches(fs.getPath(";")) ? Pattern.CANON_EQ : 0;
    }

    private WorkspaceGlob() {}

    /** Searches the root and its descendants, including files directly in the root. */
    public static Predicate<String> recursive(String glob) {
        return compileRecursive(glob, true, false);
    }

    /** Matches a file name, accepting the optional recursive prefix used by grep. */
    public static Predicate<String> basename(String glob, boolean legacyReplay) {
        String direct = glob.startsWith("**/") ? glob.substring(3) : glob;
        return either(glob, direct, legacyReplay || replayMatching(), 0);
    }

    /** Keeps host matching only where required by historical filesystem replay. */
    public static Predicate<String> replay(String glob, boolean recursive) {
        return compileRecursive(glob, recursive, true);
    }

    /** Transparent views translate the context and path before testing a result's origin. */
    interface View {
        boolean testGlobOrigin(RuntimeContext rc, String path, Predicate<AbstractFilesystem> test);

        default Origins globOrigins(RuntimeContext rc, String scope) {
            return (path, test) -> testGlobOrigin(rc, path, test);
        }
    }

    @FunctionalInterface
    interface Origins {
        boolean test(String path, Predicate<AbstractFilesystem> test);
    }

    static Origins origins(AbstractFilesystem fs, RuntimeContext rc, String scope) {
        return fs instanceof View view
                ? view.globOrigins(rc, scope)
                : (path, test) -> test.test(fs);
    }

    static boolean testOrigin(
            AbstractFilesystem fs,
            RuntimeContext rc,
            String path,
            Predicate<AbstractFilesystem> test) {
        return fs instanceof View view ? view.testGlobOrigin(rc, path, test) : test.test(fs);
    }

    /** Apply host folding only to candidates from a local filesystem. */
    static final class MountMatcher {
        private final Predicate<String> matcher;
        private final Predicate<String> host;

        MountMatcher(String glob, boolean recursive) {
            this(glob, recursive, HOST_FLAGS);
        }

        MountMatcher(String glob, boolean recursive, int hostFlags) {
            boolean replay = replayMatching();
            matcher = compileRecursive(glob, recursive, replay);
            host =
                    replay || hostFlags == 0
                            ? matcher
                            : compileRecursive(glob, recursive, false, hostFlags);
        }

        boolean matchesKey(String key) {
            return matcher.test(key);
        }

        boolean matches(AbstractFilesystem fs, RuntimeContext rc, String path, String key) {
            return matches((file, test) -> testOrigin(fs, rc, file, test), path, key);
        }

        boolean matches(Origins origins, String path, String key) {
            boolean portableMatch = matcher.test(key);
            if (host == matcher) {
                return portableMatch;
            }
            boolean hostMatch = host.test(key);
            if (hostMatch == portableMatch) {
                return portableMatch;
            }
            // Folding can remove a match too, for example [!a] against a Windows file named A.
            return origins.test(path, leaf -> leaf instanceof LocalFilesystem)
                    ? hostMatch
                    : portableMatch;
        }

        boolean acceptsDefault(Origins origins, String path, String key) {
            // A shell's find -name can return extra candidates; other defaults already matched.
            return matcher.test(key)
                    || origins.test(path, leaf -> !(leaf instanceof BaseSandboxFilesystem));
        }
    }

    /** Removes the optional root marker, leaving any additional separators significant. */
    public static String relativePattern(String glob) {
        return glob.startsWith("/") ? glob.substring(1) : glob;
    }

    /** Whether a composite search is matching historical results from mixed backends. */
    public static boolean replayMatching() {
        return Boolean.TRUE.equals(REPLAY_MATCHING.get());
    }

    static <T> T withReplayMatcher(Supplier<T> search) {
        if (replayMatching()) {
            return search.get();
        }
        REPLAY_MATCHING.set(true);
        try {
            return search.get();
        } finally {
            REPLAY_MATCHING.remove();
        }
    }

    private static Predicate<String> compileRecursive(
            String glob, boolean recursive, boolean nativePaths) {
        return compileRecursive(glob, recursive, nativePaths, 0);
    }

    private static Predicate<String> compileRecursive(
            String glob, boolean recursive, boolean nativePaths, int flags) {
        String allDepths = recursive && !glob.startsWith("**") ? "**/" + glob : glob;
        String direct = glob.startsWith("**/") ? glob.substring(3) : glob.equals("**") ? "*" : glob;
        return either(allDepths, direct, nativePaths, flags);
    }

    private static Predicate<String> either(
            String first, String second, boolean nativePaths, int flags) {
        if (nativePaths) {
            var fs = FileSystems.getDefault();
            PathMatcher a = fs.getPathMatcher("glob:" + first);
            PathMatcher b = first.equals(second) ? a : fs.getPathMatcher("glob:" + second);
            return key -> {
                Path path = Path.of(key);
                return a.matches(path) || (b != a && b.matches(path));
            };
        }
        Pattern a = compile(first, flags);
        Pattern b = first.equals(second) ? a : compile(second, flags);
        return key -> a.matcher(key).matches() || (b != a && b.matcher(key).matches());
    }

    private static Pattern compile(String glob, int flags) {
        StringBuilder regex = new StringBuilder();
        boolean inGroup = false;
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            switch (c) {
                case '\\' -> {
                    if (++i == glob.length()) {
                        throw syntax("Missing escaped character", glob, i - 1);
                    }
                    appendLiteral(regex, glob.charAt(i));
                }
                case '*' -> {
                    if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                        regex.append(".*");
                        i++;
                    } else {
                        regex.append("[^/]*");
                    }
                }
                case '?' -> regex.append("[^/]");
                case '[' -> i = appendClass(regex, glob, i);
                case '{' -> {
                    if (inGroup) {
                        throw syntax("Cannot nest groups", glob, i);
                    }
                    regex.append("(?:");
                    inGroup = true;
                }
                case '}' -> {
                    regex.append(inGroup ? ")" : "\\}");
                    inGroup = false;
                }
                case ',' -> regex.append(inGroup ? '|' : ',');
                default -> appendLiteral(regex, c);
            }
        }
        if (inGroup) {
            throw syntax("Missing '}'", glob, glob.length() - 1);
        }
        return Pattern.compile(regex.toString(), flags);
    }

    private static int appendClass(StringBuilder regex, String glob, int start) {
        int i = start + 1;
        regex.append("[[^/]&&[");
        boolean negated = i < glob.length() && glob.charAt(i) == '!';
        if (negated) {
            regex.append('^');
            i++;
        }
        int first = i;
        boolean canStartRange = false;
        for (; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == ']') {
                if (i == first) {
                    throw syntax("Empty character class", glob, start);
                }
                regex.append("]]");
                return i;
            }
            if (c == '-' && i != first) {
                if (!canStartRange) {
                    throw syntax("Invalid character range", glob, i);
                }
                regex.append(c);
                if (i + 1 < glob.length() && glob.charAt(i + 1) != ']') {
                    char end = glob.charAt(++i);
                    if (end == '[') {
                        throw syntax("Invalid character range", glob, i);
                    }
                    if (end == '\\') {
                        if (i + 1 == glob.length() || glob.charAt(i + 1) == ']') {
                            throw syntax("Invalid character range", glob, i);
                        }
                        end = glob.charAt(++i);
                    }
                    if (end == '/') {
                        // The outer intersection still excludes '/' from the match.
                        regex.append('/');
                    } else {
                        appendClassLiteral(regex, glob, i);
                    }
                }
                canStartRange = false;
            } else {
                appendClassLiteral(regex, glob, i);
                canStartRange = i != first || (c != '-' && (negated || c != '^'));
            }
        }
        throw syntax("Missing ']'", glob, start);
    }

    private static void appendClassLiteral(StringBuilder regex, String glob, int i) {
        char c = glob.charAt(i);
        if (c == '/') {
            throw syntax("Cannot match a separator in a character class", glob, i);
        }
        if ("\\[&^-".indexOf(c) >= 0) {
            regex.append('\\');
        }
        regex.append(c);
    }

    private static void appendLiteral(StringBuilder regex, char c) {
        if ("\\.^$|?*+()[]{}".indexOf(c) >= 0) {
            regex.append('\\');
        }
        regex.append(c);
    }

    private static PatternSyntaxException syntax(String message, String glob, int at) {
        return new PatternSyntaxException(message, glob, at);
    }
}
