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
package io.agentscope.harness.agent.filesystem.model;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * Result from abstract filesystem read operations.
 *
 * @param error error message on failure, {@code null} on success
 * @param fileData file data on success, {@code null} on failure
 * @param blankText original text when {@code fileData} displays a blank-file notice
 */
public record ReadResult(String error, FileData fileData, @JsonIgnore String blankText) {

    private static final FileData BLANK_TEXT_NOTICE =
            new FileData("System reminder: File exists but has empty contents", "utf-8");

    public ReadResult(String error, FileData fileData) {
        this(error, fileData, null);
    }

    /** A successful blank-file read that carries the existing file-tool notice. */
    public static ReadResult blankTextNotice(String original) {
        return new ReadResult(null, BLANK_TEXT_NOTICE, original);
    }

    /** Returns the unformatted text on success, without replacing whitespace with a notice. */
    public String rawText() {
        return blankText != null ? blankText : fileData == null ? null : fileData.content();
    }

    public static ReadResult success(FileData fileData) {
        return new ReadResult(null, fileData);
    }

    public static ReadResult fail(String error) {
        return new ReadResult(error, null);
    }

    /** A missing file, as distinct from a failed read of an existing file. */
    public static ReadResult notFound(String path) {
        return fail("File '" + path + "' not found");
    }

    public boolean isSuccess() {
        return error == null;
    }

    /** Whether the backend reported that the requested file is missing. */
    public boolean isNotFound() {
        return error != null && error.startsWith("File '") && error.endsWith("' not found");
    }
}
