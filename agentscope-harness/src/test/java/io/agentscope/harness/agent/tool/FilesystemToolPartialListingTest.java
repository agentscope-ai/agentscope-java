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
package io.agentscope.harness.agent.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolErrorMetadata;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.ListingResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class FilesystemToolPartialListingTest {
    private static final RuntimeContext RT = RuntimeContext.empty();
    private static final String BACKEND_NOTICE = "\n[Backend results truncated. Total unknown.]";

    private final AbstractFilesystem filesystem = mock(AbstractFilesystem.class);
    private final FilesystemTool tool = new FilesystemTool(filesystem);

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void keepsReturnedRowsAndMarksIncompleteResults(boolean truncated) {
        List<FileInfo> files = List.of(FileInfo.ofDir("dir", ""), FileInfo.ofFile("f", 7, ""));
        when(filesystem.lsDetailed(RT, "."))
                .thenReturn(new ListingResult<>(LsResult.success(files), truncated));
        when(filesystem.globDetailed(RT, "*", "."))
                .thenReturn(new ListingResult<>(GlobResult.success(files), truncated));
        when(filesystem.grepDetailed(RT, "hit", ".", null))
                .thenReturn(
                        new ListingResult<>(
                                GrepResult.success(List.of(new GrepMatch("f", 2, "hit"))),
                                truncated));

        String notice = truncated ? BACKEND_NOTICE : "";
        assertEquals(
                "[DIR]  dir\n[FILE] f (7 bytes)" + notice, successText(tool.listFiles(RT, ".")));
        assertEquals("dir/\nf (7 bytes)" + notice, successText(tool.globFiles(RT, "*", ".")));
        assertEquals("f:2:hit" + notice, successText(tool.grepFiles(RT, "hit", ".", null)));
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void distinguishesEmptyResultsFromIncompleteSearches(boolean truncated, boolean nullRows) {
        List<FileInfo> files = nullRows ? null : List.of();
        List<GrepMatch> matches = nullRows ? null : List.of();
        when(filesystem.lsDetailed(RT, "."))
                .thenReturn(new ListingResult<>(LsResult.success(files), truncated));
        when(filesystem.globDetailed(RT, "*", "."))
                .thenReturn(new ListingResult<>(GlobResult.success(files), truncated));
        when(filesystem.grepDetailed(RT, "hit", ".", null))
                .thenReturn(new ListingResult<>(GrepResult.success(matches), truncated));

        assertEquals(
                truncated ? "0 entries returned." + BACKEND_NOTICE : "Empty directory: .",
                successText(tool.listFiles(RT, ".")));
        assertEquals(
                truncated ? "0 files returned." + BACKEND_NOTICE : "No matching files found",
                successText(tool.globFiles(RT, "*", ".")));
        assertEquals(
                truncated ? "0 matches returned." + BACKEND_NOTICE : "No matches found",
                successText(tool.grepFiles(RT, "hit", ".", null)));
    }

    @Test
    void listingAndSearchLimitsApplyToReturnedRowsWhenTheTotalIsUnknown() {
        List<FileInfo> files =
                IntStream.rangeClosed(0, 200).mapToObj(i -> FileInfo.ofDir("d" + i, "")).toList();
        when(filesystem.lsDetailed(RT, "."))
                .thenReturn(new ListingResult<>(LsResult.success(files), true));
        when(filesystem.globDetailed(RT, "*", "."))
                .thenReturn(new ListingResult<>(GlobResult.success(files), true));

        String listing = successText(tool.listFiles(RT, "."));
        assertEquals(200L, listing.lines().filter(line -> line.startsWith("[DIR]")).count());
        assertTrue(
                listing.contains(
                        "[DIR]  d199\n[Results truncated: showing 200 of 201 returned entries."));
        assertFalse(listing.contains("d200"));
        assertTrue(listing.endsWith(BACKEND_NOTICE));

        assertEquals(
                "d0/\n[Results truncated: showing 1 of 201 returned files. Narrow the path/pattern"
                        + " or increase limit (hard maximum: 1000).]"
                        + BACKEND_NOTICE,
                successText(tool.globFiles(RT, "*", ".", 1)));
    }

    @Test
    void characterBudgetReportsOnlyDisplayedMatchesWhenTheBackendAlsoTruncates() {
        when(filesystem.grepDetailed(RT, "hit", ".", null))
                .thenReturn(
                        new ListingResult<>(
                                GrepResult.success(
                                        List.of(
                                                new GrepMatch("f", 1, "hit"),
                                                new GrepMatch("f", 2, "x".repeat(16_000)))),
                                true));

        assertEquals(
                "f:1:hit\n[Results truncated: showing 1 of 2 returned matches. Output character"
                        + " limit of 16000 reached; narrow the path/pattern.]"
                        + BACKEND_NOTICE,
                successText(tool.grepFiles(RT, "hit", ".", null)));
    }

    @Test
    void backendErrorsTakePrecedenceOverTheTruncationFlag() {
        String error = "Path does not exist: missing";
        when(filesystem.lsDetailed(RT, "missing"))
                .thenReturn(new ListingResult<>(LsResult.fail(error), true));
        when(filesystem.globDetailed(RT, "*", "missing"))
                .thenReturn(new ListingResult<>(GlobResult.fail(error), true));
        when(filesystem.grepDetailed(RT, "hit", "missing", null))
                .thenReturn(new ListingResult<>(GrepResult.fail(error), true));

        for (ToolResultBlock result :
                List.of(
                        tool.listFiles(RT, "missing"),
                        tool.globFiles(RT, "*", "missing"),
                        tool.grepFiles(RT, "hit", "missing", null))) {
            assertEquals(ToolResultState.ERROR, result.getState());
            assertEquals("Error: " + error, ((TextBlock) result.getOutput().get(0)).getText());
            assertEquals(
                    ToolErrorKind.NOT_FOUND.getValue(),
                    result.getMetadata().get(ToolErrorMetadata.METADATA_ERROR_KIND));
            assertEquals(
                    "missing", result.getMetadata().get(ToolErrorMetadata.METADATA_ERROR_SCOPE));
        }
    }

    private static String successText(ToolResultBlock result) {
        assertEquals(ToolResultState.SUCCESS, result.getState());
        return ((TextBlock) result.getOutput().get(0)).getText();
    }
}
