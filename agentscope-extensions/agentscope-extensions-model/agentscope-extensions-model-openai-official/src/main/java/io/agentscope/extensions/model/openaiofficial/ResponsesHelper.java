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
package io.agentscope.extensions.model.openaiofficial;

import com.openai.core.JsonField;
import com.openai.core.JsonValue;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseError;
import com.openai.models.responses.ResponseOutputItem;
import com.openai.models.responses.ResponseOutputMessage;
import com.openai.models.responses.ResponseOutputText;
import com.openai.models.responses.ResponseStatus;
import com.openai.models.responses.ResponseUsage;
import io.agentscope.core.model.ChatUsage;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

final class ResponsesHelper {

    private ResponsesHelper() {}

    /**
     * Extracts response-level metadata (id, status, timestamps, incomplete details,
     * error) from a terminal {@link Response}.
     *
     * @param response the SDK Response object
     * @return a mutable metadata map containing response-level keys
     */
    static Map<String, Object> extractResponseMetadata(Response response) {
        Map<String, Object> metadata = new HashMap<>();

        metadata.put(OpenAIOfficialConstants.MD_RESPONSE_ID, response.id());

        Optional<ResponseStatus> statusOpt = response.status();
        if (statusOpt.isPresent()) {
            metadata.put(OpenAIOfficialConstants.MD_RESPONSE_STATUS, statusOpt.get().asString());
        }

        metadata.put(OpenAIOfficialConstants.MD_RESPONSE_CREATED_AT, response.createdAt());

        Optional<Double> completedAt = response.completedAt();
        if (completedAt.isPresent()) {
            metadata.put(OpenAIOfficialConstants.MD_RESPONSE_COMPLETED_AT, completedAt.get());
        }

        Optional<Response.IncompleteDetails> incompleteDetails = response.incompleteDetails();
        if (incompleteDetails.isPresent()) {
            Optional<Response.IncompleteDetails.Reason> reason = incompleteDetails.get().reason();
            if (reason.isPresent()) {
                metadata.put(
                        OpenAIOfficialConstants.MD_RESPONSE_INCOMPLETE_REASON,
                        reason.get().asString());
            }
        }

        Optional<ResponseError> error = response.error();
        if (error.isPresent()) {
            Map<String, Object> errorMap = new HashMap<>();
            errorMap.put("message", error.get().message());
            try {
                errorMap.put("code", error.get().code().asString());
            } catch (RuntimeException ignored) {
                // code field may be missing
            }
            metadata.put(OpenAIOfficialConstants.MD_RESPONSE_ERROR, errorMap);
        }

        List<Map<String, Object>> citations = extractCitations(response);
        if (!citations.isEmpty()) {
            metadata.put(OpenAIOfficialConstants.MD_RESPONSE_CITATIONS, citations);
        }

        Optional<Response.PromptCacheOptions> promptCacheOptions =
                response._promptCacheOptions().asKnown();
        if (promptCacheOptions.isPresent()) {
            Response.PromptCacheOptions opts = promptCacheOptions.get();
            Map<String, String> cacheOptsMap = new LinkedHashMap<>();
            String mode =
                    readJsonFieldString(opts._mode(), Response.PromptCacheOptions.Mode::asString);
            if (mode != null && !mode.isBlank()) {
                cacheOptsMap.put("mode", mode);
            }
            String ttl =
                    readJsonFieldString(opts._ttl(), Response.PromptCacheOptions.Ttl::asString);
            if (ttl != null && !ttl.isBlank()) {
                cacheOptsMap.put("ttl", ttl);
            }
            if (!cacheOptsMap.isEmpty()) {
                metadata.put(
                        OpenAIOfficialConstants.MD_RESPONSE_PROMPT_CACHE_OPTIONS, cacheOptsMap);
            }
        }

        return metadata;
    }

    private static <T> String readJsonFieldString(
            JsonField<T> field, java.util.function.Function<T, String> extractor) {
        if (field == null || field.isMissing() || field.isNull()) {
            return null;
        }
        try {
            return field.asKnown().map(extractor).orElseGet(() -> field.asString().orElse(null));
        } catch (RuntimeException ignored) {
            return field.asString().orElse(null);
        }
    }

    private static List<Map<String, Object>> extractCitations(Response response) {
        List<Map<String, Object>> citations = new ArrayList<>();
        for (ResponseOutputItem item : response.output()) {
            if (!item.isMessage()) {
                continue;
            }
            for (ResponseOutputMessage.Content content : item.asMessage().content()) {
                if (!content.isOutputText()) {
                    continue;
                }
                for (ResponseOutputText.Annotation annotation :
                        content.asOutputText().annotations()) {
                    if (annotation.isUrlCitation()) {
                        ResponseOutputText.Annotation.UrlCitation citation =
                                annotation.asUrlCitation();
                        Map<String, Object> citationMap = new LinkedHashMap<>();
                        citationMap.put("type", "url_citation");
                        citationMap.put("start_index", citation.startIndex());
                        citationMap.put("end_index", citation.endIndex());
                        citationMap.put("title", citation.title());
                        citationMap.put("url", citation.url());
                        citations.add(citationMap);
                    } else if (annotation.isContainerFileCitation()) {
                        ResponseOutputText.Annotation.ContainerFileCitation citation =
                                annotation.asContainerFileCitation();
                        Map<String, Object> citationMap = new LinkedHashMap<>();
                        citationMap.put("type", "container_file_citation");
                        citationMap.put("container_id", citation.containerId());
                        citationMap.put("end_index", citation.endIndex());
                        citationMap.put("file_id", citation.fileId());
                        citationMap.put("filename", citation.filename());
                        citationMap.put("start_index", citation.startIndex());
                        citations.add(citationMap);
                    } else if (annotation.isFileCitation()) {
                        ResponseOutputText.Annotation.FileCitation citation =
                                annotation.asFileCitation();
                        Map<String, Object> citationMap = new LinkedHashMap<>();
                        citationMap.put("type", "file_citation");
                        citationMap.put("file_id", citation.fileId());
                        citationMap.put("filename", citation.filename());
                        citationMap.put("index", citation.index());
                        citations.add(citationMap);
                    } else if (annotation.isFilePath()) {
                        ResponseOutputText.Annotation.FilePath citation = annotation.asFilePath();
                        Map<String, Object> citationMap = new LinkedHashMap<>();
                        citationMap.put("type", "file_path");
                        citationMap.put("file_id", citation.fileId());
                        citationMap.put("index", citation.index());
                        citations.add(citationMap);
                    }
                }
            }
        }
        return citations;
    }

    /**
     * Extracts usage from a terminal {@link Response}.
     *
     * @param response the SDK Response object
     * @param startTime the start time for wall-clock timing
     * @return a {@link ChatUsage}, or {@code null} if the response has no usage
     */
    static ChatUsage extractUsage(Response response, Instant startTime) {
        Optional<ResponseUsage> usageOpt = response.usage();
        if (usageOpt.isEmpty()) {
            return null;
        }

        ResponseUsage respUsage = usageOpt.get();
        long inputTokens = respUsage.inputTokens();
        long outputTokens = respUsage.outputTokens();
        // Read the breakdowns through the JSON-field accessors: providers such as DeepSeek omit
        // individual sub-fields (e.g. cache_write_tokens) while still reporting totals, and the
        // required-field accessors throw on read, failing the whole model call (#3564).
        long cachedTokens = orZero(respUsage.inputTokensDetails()._cachedTokens());
        long cacheCreationTokens = orZero(respUsage.inputTokensDetails()._cacheWriteTokens());
        long cacheCreation5m = 0L;
        long cacheCreation1h = 0L;
        Optional<ResponseUsage.InputTokensDetails.CacheWriteTokensDetails> writeDetailsOpt =
                respUsage.inputTokensDetails()._cacheWriteTokensDetails().asKnown();
        if (writeDetailsOpt.isPresent()) {
            Map<String, JsonValue> additional = writeDetailsOpt.get()._additionalProperties();
            cacheCreation5m = orZeroNumber(additional.get("ttl_5m_tokens"));
            cacheCreation1h = orZeroNumber(additional.get("ttl_1h_tokens"));
        }
        if (cacheCreationTokens == 0L && (cacheCreation5m > 0L || cacheCreation1h > 0L)) {
            cacheCreationTokens = cacheCreation5m + cacheCreation1h;
        }
        long reasoningTokens = orZero(respUsage.outputTokensDetails()._reasoningTokens());

        double time = Duration.between(startTime, Instant.now()).toMillis() / 1000.0;

        return ChatUsage.builder()
                .inputTokens((int) inputTokens)
                .outputTokens((int) outputTokens)
                .cachedTokens((int) cachedTokens)
                .cacheCreationTokens((int) cacheCreationTokens)
                .cacheCreation5mTokens((int) cacheCreation5m)
                .cacheCreation1hTokens((int) cacheCreation1h)
                .reasoningTokens((int) reasoningTokens)
                .time(time)
                .build();
    }

    /**
     * Unwraps an optional JSON field, defaulting to {@code 0} when the field is missing or null.
     *
     * @param field the JSON field to read
     * @return the field's value, or {@code 0} when absent
     */
    private static long orZero(JsonField<Long> field) {
        return field.asKnown().orElse(0L);
    }

    private static long orZeroNumber(JsonValue value) {
        if (value == null || value.isMissing() || value.isNull()) {
            return 0L;
        }
        Optional<?> numOpt = value.asNumber();
        if (numOpt != null && numOpt.isPresent() && numOpt.get() instanceof Number num) {
            return num.longValue();
        }
        return 0L;
    }
}
