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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Regression test for #4593: an empty {@code oldString} reached {@link
 * FilesystemUtils#countOccurrences}, whose loop never advances for an empty needle — the call
 * spun forever on one core, and the tool-level thread interrupt could not break it. The entry
 * guard must return the error result promptly; the count itself must treat an empty substring as
 * zero matches.
 *
 * <p>Every call that reaches the counting loop runs under a 5 s future bound: on the unfixed
 * code the spinning thread is abandoned and the test fails red (timeout) instead of hanging the
 * build.
 */
class FilesystemUtilsTest {

    private static <T> T within5s(Supplier<T> call) {
        CompletableFuture<T> future = CompletableFuture.supplyAsync(call);
        return assertDoesNotThrow(() -> future.get(5, TimeUnit.SECONDS));
    }

    /** The unfixed code loops forever; the 5 s bound turns that hang into a red test. */
    private static Object[] replace(
            String content, String oldString, String newString, boolean all) {
        return within5s(
                () -> FilesystemUtils.performStringReplacement(content, oldString, newString, all));
    }

    @Test
    void emptyOldString_returnsTheErrorInsteadOfLooping() {
        Object[] result = replace("hello\n", "", "test", false);

        assertEquals(1, result.length, "a failed replacement reports a single error element");
        assertTrue(
                String.valueOf(result[0]).contains("oldString must not be null or empty"),
                "the error must steer the model to anchor the edit: " + result[0]);
    }

    @Test
    void nullOldString_returnsTheErrorInsteadOfLooping() {
        Object[] result = replace("hello\n", null, "test", true);

        assertEquals(1, result.length);
        assertTrue(String.valueOf(result[0]).contains("oldString must not be null or empty"));
    }

    @Test
    void countOccurrences_emptySubstring_hasZeroMatches() {
        assertEquals(0, within5s(() -> FilesystemUtils.countOccurrences("hello", "")));
    }

    @Test
    void countOccurrences_nullSubstring_hasZeroMatches() {
        assertEquals(0, within5s(() -> FilesystemUtils.countOccurrences("hello", null)));
    }

    @Test
    void singleOccurrence_replacesItAndReportsTheCount() {
        Object[] result = replace("hello\n", "hello", "hi", false);

        assertEquals(2, result.length);
        assertEquals("hi\n", result[0]);
        assertEquals(1, ((Number) result[1]).intValue());
    }

    @Test
    void replaceAll_replacesEveryOccurrence() {
        Object[] result = replace("a b a", "a", "x", true);

        assertEquals(2, result.length);
        assertEquals("x b x", result[0]);
        assertEquals(2, ((Number) result[1]).intValue());
    }

    @Test
    void missingString_reportsNotFound() {
        Object[] result = replace("hello\n", "world", "x", false);

        assertEquals(1, result.length);
        assertTrue(String.valueOf(result[0]).contains("String not found in file"));
    }

    @Test
    void multipleOccurrencesWithoutReplaceAll_failsWithGuidance() {
        Object[] result = replace("a a a", "a", "x", false);

        assertEquals(1, result.length);
        assertTrue(String.valueOf(result[0]).contains("replaceAll=true"));
    }

    @Test
    void emptyContent_withNonEmptyOldString_reportsNotFound() {
        Object[] result = replace("", "x", "y", false);

        assertEquals(1, result.length);
        assertNotNull(result[0]);
        assertTrue(String.valueOf(result[0]).contains("String not found in file"));
    }

    @Test
    void countOccurrences_countsNonOverlappingMatches() {
        assertEquals(3, within5s(() -> FilesystemUtils.countOccurrences("a a a", "a")));
        assertEquals(2, within5s(() -> FilesystemUtils.countOccurrences("aaaa", "aa")));
        assertEquals(1, within5s(() -> FilesystemUtils.countOccurrences("hello\n", "hello")));
    }
}
