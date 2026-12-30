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
package io.agentscope.extensions.model.openai.compat.deepseek;

import static io.agentscope.core.model.ModelProviderSupport.firstNonBlank;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolErrorMetadata;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportFactory;
import io.agentscope.core.model.transport.ReactorNettyHttpTransport;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.util.JsonException;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.model.openai.OpenAIClient;
import io.agentscope.extensions.model.openai.exception.OpenAIException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Direct access to the <a href="https://api-docs.deepseek.com/guides/search/">DeepSeek Search
 * API</a>. Register this object with a toolkit to expose {@code deepseek_search}. Direct searches
 * are billed separately from chat completions.
 */
public final class DeepSeekSearchTool {
    private final String apiKey;
    private final String baseUrl;
    private final OpenAIClient client;
    private final DeepSeekImageDeduplicator.ThumbnailLoader thumbnailLoader;

    /** Uses the official DeepSeek endpoint and the shared HTTP transport. */
    public DeepSeekSearchTool(String apiKey) {
        // Share the chat transport, which avoids resending a potentially billable POST.
        this(
                apiKey,
                DeepSeekModelProvider.DEFAULT_BASE_URL,
                HttpTransportFactory.getDefault(
                        OpenAIChatModel.class,
                        () ->
                                new ReactorNettyHttpTransport(
                                        OpenAIChatModel.httpTransportDefaults().build())));
    }

    /** Uses a caller-managed transport. A blank base URL selects the official DeepSeek endpoint. */
    public DeepSeekSearchTool(String apiKey, String baseUrl, HttpTransport transport) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalArgumentException("DeepSeek API key is required");
        }
        this.apiKey = apiKey;
        this.baseUrl = firstNonBlank(baseUrl, DeepSeekModelProvider.DEFAULT_BASE_URL);
        this.client = new OpenAIClient(Objects.requireNonNull(transport, "transport"));
        this.thumbnailLoader = null;
    }

    private DeepSeekSearchTool(
            DeepSeekSearchTool source, DeepSeekImageDeduplicator.ThumbnailLoader thumbnailLoader) {
        this.apiKey = source.apiKey;
        this.baseUrl = source.baseUrl;
        this.client = source.client;
        this.thumbnailLoader = Objects.requireNonNull(thumbnailLoader, "thumbnailLoader");
    }

    /**
     * Returns a copy that downloads DeepSeek thumbnails to keep the first of visually similar
     * matches within each image search. Unreadable matches are kept. Disabled by default.
     */
    public DeepSeekSearchTool withImageDeduplication() {
        return withImageDeduplication(DeepSeekImageDeduplicator::download);
    }

    DeepSeekSearchTool withImageDeduplication(DeepSeekImageDeduplicator.ThumbnailLoader loader) {
        return new DeepSeekSearchTool(this, loader);
    }

    /** Supply either an HTTP(S) URL or plain Base64 without a data URI prefix. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Image(String url, String base64, Region region) {}

    /** Relative crop coordinates. Omitted minima default to zero and maxima to one. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Region(
            @JsonProperty("x_min") Double xMin,
            @JsonProperty("y_min") Double yMin,
            @JsonProperty("x_max") Double xMax,
            @JsonProperty("y_max") Double yMax) {
        private static boolean validRange(Double min, Double max) {
            double start = min == null ? 0 : min;
            double end = max == null ? 1 : max;
            return 0 <= start && start < end && end <= 1;
        }

        private boolean valid() {
            return validRange(xMin, xMax) && validRange(yMin, yMax);
        }
    }

    /** Searches without an original question or localization hint. */
    public Mono<ToolResultBlock> search(
            String type, String query, Image image, Integer count, Boolean needContent) {
        return search(type, query, image, count, needContent, null, null);
    }

    /**
     * Returns text and image blocks with matching {@code type} and {@code results} metadata.
     * When deduplication removes matches, {@code raw_results} holds the original list.
     * Empty search results are successful.
     */
    @Tool(
            name = "deepseek_search",
            readOnly = true,
            description =
                    "Search the web or find images with DeepSeek. Returns sources, summaries and"
                            + " matching images.")
    public Mono<ToolResultBlock> search(
            @ToolParam(
                            name = "type",
                            description = "text (default), text_to_image or image_to_image",
                            required = false)
                    String type,
            @ToolParam(
                            name = "query",
                            description = "Search text. Optional for image_to_image only.",
                            required = false)
                    String query,
            @ToolParam(
                            name = "image",
                            description =
                                    "For image_to_image only. Set exactly one of url or plain"
                                        + " base64. Optional region uses relative coordinates from"
                                        + " 0 to 1.",
                            required = false)
                    Image image,
            @ToolParam(
                            name = "count",
                            description = "Number of results, 1 to 50 (default 10)",
                            required = false)
                    Integer count,
            @ToolParam(
                            name = "need_content",
                            description = "Include page content in source order (default false)",
                            required = false)
                    Boolean needContent,
            @ToolParam(
                            name = "ori_question",
                            description = "Original user question",
                            required = false)
                    String originalQuestion,
            @ToolParam(
                            name = "localization",
                            description = "IP address to prioritize local results",
                            required = false)
                    String localization) {
        Request request =
                new Request(
                        type == null ? "text" : type,
                        query,
                        image,
                        count,
                        needContent,
                        originalQuestion,
                        localization);
        return Mono.fromCallable(() -> execute(request)).subscribeOn(Schedulers.boundedElastic());
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record Request(
            String type,
            String query,
            Image image,
            Integer count,
            @JsonProperty("need_content") Boolean needContent,
            @JsonProperty("ori_question") String originalQuestion,
            String localization) {
        private String validationError() {
            if (!List.of("text", "text_to_image", "image_to_image").contains(type)) {
                return "type must be text, text_to_image or image_to_image";
            }
            if (count != null && (count < 1 || count > 50)) {
                return "count must be between 1 and 50";
            }
            if ((query == null && !type.equals("image_to_image"))
                    || (query != null
                            && (query.isBlank()
                                    || query.codePointCount(0, query.length()) > 10000))) {
                return "query must contain 1 to 10000 characters and cannot be blank";
            }
            if (originalQuestion != null
                    && (originalQuestion.isEmpty()
                            || originalQuestion.codePointCount(0, originalQuestion.length())
                                    > 10000)) {
                return "ori_question must contain 1 to 10000 characters";
            }
            if (type.equals("image_to_image") != (image != null)) {
                return "image is required for image_to_image and forbidden for other searches";
            }
            if (image == null) {
                return null;
            }
            if ((image.url == null) == (image.base64 == null)) {
                return "Supply exactly one of image.url and image.base64";
            }
            if (image.url != null && (image.url.length() > 8192 || !isWebUrl(image.url))) {
                return "image.url must be an HTTP(S) URL without credentials, up to 8192"
                        + " characters";
            }
            if (image.base64 != null && !validBase64(image.base64)) {
                return "image.base64 must be plain Base64 encoding at most 32 MiB";
            }
            if (image.region != null && !image.region.valid()) {
                return "image.region must have 0 <= min < max <= 1 on each axis";
            }
            return null;
        }
    }

    private static boolean validBase64(String value) {
        int limit = 32 * 1024 * 1024;
        if (value.isEmpty() || value.length() > ((limit + 2) / 3) * 4) {
            return false;
        }
        try {
            return Base64.getDecoder().decode(value).length <= limit;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isWebUrl(String value) {
        try {
            URI uri = URI.create(value);
            return ("https".equalsIgnoreCase(uri.getScheme())
                            || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null
                    && uri.getUserInfo() == null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private record Response(String type, List<Map<String, Object>> results) {}

    private ToolResultBlock execute(Request request) {
        String error = request.validationError();
        if (error != null) {
            return ToolResultBlock.error(error)
                    .withMetadata(ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT));
        }
        try {
            String body = client.callApi(apiKey, baseUrl, "/v1/tools/search", request);
            Response response = JsonUtils.getJsonCodec().fromJson(body, Response.class);
            if (response == null
                    || !request.type.equals(response.type)
                    || response.results == null
                    || response.results.contains(null)) {
                return invalidResponse();
            }
            List<Map<String, Object>> results = response.results;
            if (thumbnailLoader != null && !response.type.equals("text") && results.size() > 1) {
                results = DeepSeekImageDeduplicator.filter(results, thumbnailLoader);
            }
            List<ContentBlock> output = new ArrayList<>();
            for (Map<String, Object> result : results) {
                appendResult(output, result);
            }
            if (results.isEmpty()) {
                output.add(TextBlock.builder().text("No results.").build());
            }
            Map<String, Object> metadata =
                    results.size() == response.results.size()
                            ? Map.of("type", response.type, "results", results)
                            : Map.of(
                                    "type",
                                    response.type,
                                    "results",
                                    results,
                                    "raw_results",
                                    response.results);
            return ToolResultBlock.builder()
                    .output(output)
                    .metadata(metadata)
                    .state(ToolResultState.SUCCESS)
                    .build();
        } catch (JsonException e) {
            return invalidResponse();
        } catch (OpenAIException e) {
            int code = e.getStatusCode() == null ? 0 : e.getStatusCode();
            ToolErrorKind kind =
                    switch (code) {
                        case 400, 413 -> ToolErrorKind.INVALID_ARGUMENT;
                        case 401, 402 -> ToolErrorKind.CONFIGURATION_ERROR;
                        case 408, 504 -> ToolErrorKind.TIMEOUT;
                        case 429 -> ToolErrorKind.RATE_LIMITED;
                        default -> ToolErrorKind.UPSTREAM_ERROR;
                    };
            boolean retry = code == 0 || code == 408 || code == 429 || code >= 500;
            return ToolResultBlock.error(
                            "DeepSeek Search failed" + (code == 0 ? "" : " (HTTP " + code + ")"))
                    .withMetadata(ToolErrorMetadata.of(kind, null, retry));
        }
    }

    private static ToolResultBlock invalidResponse() {
        return ToolResultBlock.error("Invalid DeepSeek Search response")
                .withMetadata(ToolErrorMetadata.of(ToolErrorKind.UPSTREAM_ERROR));
    }

    private static void appendResult(List<ContentBlock> output, Map<String, Object> result) {
        String summary = firstNonBlank(text(result, "summary"), text(result, "snippet"));
        String header =
                String.join(
                        "\n",
                        text(result, "title"),
                        text(result, "url"),
                        summary == null ? "" : summary);
        output.add(TextBlock.builder().text(header.strip()).build());
        if (result.get("image") instanceof Map<?, ?> image) {
            appendImage(output, image, "url", "thumbnail_url", "originurl");
        }
        if (result.get("content") instanceof String body && !body.isBlank()) {
            output.add(TextBlock.builder().text(body).build());
        } else if (result.get("content") instanceof List<?> parts) {
            for (Object part : parts) {
                if (part instanceof Map<?, ?> item) {
                    if ("text".equals(item.get("type"))) {
                        output.add(TextBlock.builder().text(text(item, "text")).build());
                    } else if ("image".equals(item.get("type"))) {
                        appendImage(output, item, "img_url");
                    }
                }
            }
        }
    }

    private static String text(Map<?, ?> item, String key) {
        return item.get(key) instanceof String value ? value : "";
    }

    private static void appendImage(List<ContentBlock> output, Map<?, ?> image, String... keys) {
        for (String key : keys) {
            String url = text(image, key);
            if (isWebUrl(url)) {
                output.add(new ImageBlock(new URLSource(url)));
                return;
            }
        }
    }
}
