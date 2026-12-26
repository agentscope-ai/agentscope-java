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
package io.agentscope.extensions.hub.skill;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.skill.util.MarkdownSkillParser;
import io.agentscope.core.skill.util.MarkdownSkillParser.ParsedMarkdown;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Public registry client for ClawHub ({@code https://clawhub.ai}).
 *
 * <p>Supports cursor-paginated catalog browsing ({@code GET /api/v1/skills}), relevance-ranked
 * search ({@code GET /api/v1/search}), full card detail + {@code SKILL.md} retrieval ({@code GET
 * /api/v1/skills/{slug}} and {@code GET /api/v1/skills/{slug}/file}), and 64 KiB chunked ZIP
 * archive streaming ({@code GET /api/v1/download}).
 *
 * <p>Optional {@code Bearer clh_...} authentication is restricted to the configured ClawHub origin;
 * redirects are disabled so credentials are never forwarded across origins. HTTP {@code 429}
 * responses are retried non-blockingly according to {@code Retry-After}, {@code RateLimit-Reset},
 * or {@code X-RateLimit-Reset}.
 */
public final class ClawSkillHub implements SkillHub {

    public static final String DEFAULT_BASE_URL = "https://clawhub.ai";
    public static final String DEFAULT_HUB_ID = "clawhub";
    public static final String DEFAULT_DISPLAY_NAME = "ClawHub";
    public static final String DEFAULT_DESCRIPTION = "The ClawHub public skill registry.";
    public static final String DEFAULT_ICON_URL = "https://openclaw.ai/favicon.svg";
    public static final int DEFAULT_CHUNK_SIZE = 64 * 1024;
    public static final int DEFAULT_MAX_RETRIES = 3;
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);
    public static final long DEFAULT_MAX_ARCHIVE_BYTES = 64L * 1024 * 1024;

    private static final long MAX_METADATA_BYTES = 8L * 1024 * 1024;
    private static final int MAX_ERROR_BODY_BYTES = 64 * 1024;
    private static final Pattern TOKEN_PATTERN = Pattern.compile("^[a-zA-Z0-9._~+/-]+=*$");
    private static final Pattern SEGMENT_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]+$");
    private static final Pattern TIMESTAMP_VERSION_PATTERN =
            Pattern.compile("^0\\.(\\d{8})\\.(\\d{6})$");
    private static final DateTimeFormatter TIMESTAMP_VERSION_FORMAT =
            DateTimeFormatter.ofPattern("uuuuMMddHHmmss").withResolverStyle(ResolverStyle.STRICT);
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final ObjectMapper JSON =
            new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final String hubId;
    private final String displayName;
    private final String description;
    private final String iconUrl;
    private final HttpUrl baseUrl;
    private final String baseUrlString;
    private final String apiToken;
    private final int maxRetries;
    private final int chunkSize;
    private final long maxArchiveBytes;
    private final long jitterMaxMillis;
    private final Clock clock;
    private final OkHttpClient httpClient;

    /** Create an anonymous ClawHub client against {@link #DEFAULT_BASE_URL}. */
    public ClawSkillHub() {
        this((String) null);
    }

    /** Create a ClawHub client with an optional {@code clh_...} bearer token. */
    public ClawSkillHub(String apiToken) {
        this(builder().apiToken(apiToken));
    }

    private ClawSkillHub(Builder builder) {
        this.hubId = requireNonBlank(builder.hubId, "hubId");
        this.displayName = requireNonBlank(builder.displayName, "displayName");
        this.description = builder.description == null ? "" : builder.description;
        this.iconUrl = builder.iconUrl;
        HttpUrl parsed = HttpUrl.parse(requireNonBlank(builder.baseUrl, "baseUrl"));
        if (parsed == null
                || (!"https".equalsIgnoreCase(parsed.scheme())
                        && !"http".equalsIgnoreCase(parsed.scheme()))) {
            throw new IllegalArgumentException("Invalid ClawHub baseUrl: " + builder.baseUrl);
        }
        String normalizedBase = builder.baseUrl.strip();
        while (normalizedBase.endsWith("/")) {
            normalizedBase = normalizedBase.substring(0, normalizedBase.length() - 1);
        }
        this.baseUrlString = normalizedBase;
        this.baseUrl = Objects.requireNonNull(HttpUrl.parse(normalizedBase + "/"));

        String token =
                builder.apiToken == null || builder.apiToken.isBlank()
                        ? null
                        : builder.apiToken.strip();
        if (token != null && !TOKEN_PATTERN.matcher(token).matches()) {
            throw new IllegalArgumentException("Invalid ClawHub bearer token format");
        }
        this.apiToken = token;

        if (builder.maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries must be >= 0");
        }
        if (builder.chunkSize < 1024) {
            throw new IllegalArgumentException("chunkSize must be at least 1024 bytes");
        }
        if (builder.maxArchiveBytes < builder.chunkSize) {
            throw new IllegalArgumentException("maxArchiveBytes must be >= chunkSize");
        }
        if (builder.timeout == null || builder.timeout.isZero() || builder.timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        this.maxRetries = builder.maxRetries;
        this.chunkSize = builder.chunkSize;
        this.maxArchiveBytes = builder.maxArchiveBytes;
        this.jitterMaxMillis = Math.max(0L, builder.jitterMaxMillis);
        this.clock = Objects.requireNonNull(builder.clock, "clock must not be null");
        this.httpClient =
                new OkHttpClient.Builder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .retryOnConnectionFailure(false)
                        .callTimeout(builder.timeout.toMillis(), TimeUnit.MILLISECONDS)
                        .connectTimeout(builder.timeout.toMillis(), TimeUnit.MILLISECONDS)
                        .readTimeout(builder.timeout.toMillis(), TimeUnit.MILLISECONDS)
                        .build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public String getHubId() {
        return hubId;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getDescription() {
        return description;
    }

    public String getIconUrl() {
        return iconUrl;
    }

    /**
     * Browse or search the ClawHub catalog.
     *
     * <p>When {@code q} is non-blank, {@code GET /api/v1/search} is called and returns a single
     * relevance-ranked page ({@code nextCursor == null}). Otherwise {@code GET /api/v1/skills} is
     * called with cursor-based pagination.
     */
    @Override
    public Mono<Page> listSkills(String q, String cursor, int limit) {
        if (limit < 1 || limit > 200) {
            return Mono.error(new IllegalArgumentException("limit must be between 1 and 200"));
        }
        boolean searching = q != null && !q.isBlank();
        HttpUrl url;
        if (searching) {
            url =
                    baseUrl.newBuilder()
                            .addPathSegments("api/v1/search")
                            .addQueryParameter("q", q.strip())
                            .addQueryParameter("limit", Integer.toString(limit))
                            .build();
        } else {
            HttpUrl.Builder ub =
                    baseUrl.newBuilder()
                            .addPathSegments("api/v1/skills")
                            .addQueryParameter("limit", Integer.toString(limit));
            if (cursor != null && !cursor.isBlank()) {
                ub.addQueryParameter("cursor", cursor);
            }
            url = ub.build();
        }

        return requestJson(url, false)
                .map(
                        payload -> {
                            JsonNode arrayNode =
                                    searching ? payload.path("results") : payload.path("items");
                            List<SkillCard> cards = new ArrayList<>();
                            if (arrayNode.isArray()) {
                                for (JsonNode record : arrayNode) {
                                    String slug = textOrNull(record, "slug");
                                    if (slug != null && !slug.isBlank()) {
                                        cards.add(toCard(record));
                                    }
                                }
                            }
                            String nextCursor =
                                    searching ? null : textOrNull(payload, "nextCursor");
                            return new Page(cards, nextCursor);
                        });
    }

    @Override
    public Mono<SkillCard> getSkill(String cardId) {
        CardRef ref;
        try {
            ref = splitCardId(cardId);
        } catch (IllegalArgumentException e) {
            return Mono.error(e);
        }

        HttpUrl.Builder detailUrl =
                baseUrl.newBuilder().addPathSegments("api/v1/skills").addPathSegment(ref.slug());
        HttpUrl.Builder fileUrl =
                baseUrl.newBuilder()
                        .addPathSegments("api/v1/skills")
                        .addPathSegment(ref.slug())
                        .addPathSegment("file")
                        .addQueryParameter("path", "SKILL.md");
        if (ref.ownerHandle() != null) {
            detailUrl.addQueryParameter("ownerHandle", ref.ownerHandle());
            fileUrl.addQueryParameter("ownerHandle", ref.ownerHandle());
        }

        Mono<JsonNode> detailMono = requestJson(detailUrl.build(), true);
        Mono<String> markdownMono = requestText(fileUrl.build(), true);

        return Mono.zip(detailMono, markdownMono)
                .map(
                        tuple -> {
                            JsonNode detailPayload = tuple.getT1();
                            String rawMarkdown = stripBom(tuple.getT2());

                            ObjectNode item = JSON.createObjectNode();
                            JsonNode skillNode = detailPayload.get("skill");
                            if (skillNode != null && skillNode.isObject()) {
                                item.setAll((ObjectNode) skillNode);
                            }
                            if (textOrNull(item, "slug") == null) {
                                item.put("slug", ref.slug());
                            }
                            if (detailPayload.has("latestVersion")) {
                                item.set("latestVersion", detailPayload.get("latestVersion"));
                            }
                            if (detailPayload.has("owner")) {
                                item.set("owner", detailPayload.get("owner"));
                            }

                            SkillCard baseCard = toCard(item);
                            ParsedMarkdown parsed = MarkdownSkillParser.parse(rawMarkdown);
                            Object fmDesc = parsed.getMetadata().get("description");
                            String fallbackDesc = fmDesc instanceof String s ? s : null;
                            return baseCard.withMarkdown(parsed.getContent(), fallbackDesc);
                        });
    }

    @Override
    public Mono<SkillArchive> download(String cardId, String version) {
        return download(cardId, version, null);
    }

    /**
     * Open a ZIP skill archive via {@code GET /api/v1/download} with optional version or tag
     * selector.
     *
     * @param cardId skill identifier ({@code owner/slug} or {@code slug})
     * @param version optional exact version
     * @param tag optional version tag (for example {@code "latest"})
     * @return streaming {@link SkillArchive} yielding chunks up to configured {@code chunkSize}
     */
    public Mono<SkillArchive> download(String cardId, String version, String tag) {
        CardRef ref;
        try {
            ref = splitCardId(cardId);
        } catch (IllegalArgumentException e) {
            return Mono.error(e);
        }

        HttpUrl.Builder url =
                baseUrl.newBuilder()
                        .addPathSegments("api/v1/download")
                        .addQueryParameter("slug", ref.slug());
        if (ref.ownerHandle() != null) {
            url.addQueryParameter("ownerHandle", ref.ownerHandle());
        }
        if (version != null && !version.isBlank()) {
            url.addQueryParameter("version", version.strip());
        }
        if (tag != null && !tag.isBlank()) {
            url.addQueryParameter("tag", tag.strip());
        }

        return openArchiveWithRetry(url.build(), 0)
                .doOnDiscard(SkillArchive.class, SkillArchive::close);
    }

    private Mono<SkillArchive> openArchiveWithRetry(HttpUrl url, int attempt) {
        return executeAsync(url, "application/zip, application/octet-stream, */*")
                .flatMap(
                        response -> {
                            int code = response.code();
                            if (code == 429 && attempt < maxRetries) {
                                Duration delay = computeRetryDelay(response.headers());
                                response.close();
                                return Mono.delay(delay, Schedulers.parallel())
                                        .then(
                                                Mono.defer(
                                                        () ->
                                                                openArchiveWithRetry(
                                                                        url, attempt + 1)));
                            }
                            if (code == 404) {
                                response.close();
                                return Mono.empty();
                            }
                            if (!response.isSuccessful()) {
                                String retryAfter = response.header("Retry-After");
                                String bodyText = readBoundedErrorText(response.body());
                                response.close();
                                String detail =
                                        code == 429
                                                ? "Rate limit exceeded after retries"
                                                : describeError(code, bodyText);
                                return Mono.error(
                                        new SkillHubException(hubId, code, detail, retryAfter));
                            }

                            ResponseBody body = response.body();
                            if (body == null) {
                                response.close();
                                return Mono.error(
                                        new SkillHubException(
                                                hubId, code, "Empty archive response body"));
                            }
                            long declaredLength = body.contentLength();
                            if (declaredLength > maxArchiveBytes) {
                                response.close();
                                return Mono.error(
                                        new IOException(
                                                "Skill archive exceeds maximum size of "
                                                        + maxArchiveBytes
                                                        + " bytes"));
                            }

                            AtomicBoolean started = new AtomicBoolean(false);
                            Flux<byte[]> chunkFlux =
                                    Flux.<byte[]>create(
                                                    sink -> {
                                                        if (!started.compareAndSet(false, true)) {
                                                            sink.error(
                                                                    new IllegalStateException(
                                                                            "SkillArchive stream"
                                                                                    + " can only be"
                                                                                    + " consumed"
                                                                                    + " once"));
                                                            return;
                                                        }
                                                        sink.onCancel(response::close);
                                                        try (response;
                                                                InputStream in =
                                                                        body.byteStream()) {
                                                            byte[] buf = new byte[chunkSize];
                                                            long total = 0L;
                                                            while (!sink.isCancelled()) {
                                                                int filled = fillChunk(in, buf);
                                                                if (filled < 0) {
                                                                    break;
                                                                }
                                                                total += filled;
                                                                if (total > maxArchiveBytes) {
                                                                    sink.error(
                                                                            new IOException(
                                                                                    "Skill archive"
                                                                                        + " exceeds"
                                                                                        + " maximum"
                                                                                        + " size of"
                                                                                        + " "
                                                                                            + maxArchiveBytes
                                                                                            + " bytes"));
                                                                    return;
                                                                }
                                                                sink.next(
                                                                        Arrays.copyOf(buf, filled));
                                                            }
                                                            if (!sink.isCancelled()) {
                                                                sink.complete();
                                                            }
                                                        } catch (IOException e) {
                                                            if (!sink.isCancelled()) {
                                                                sink.error(e);
                                                            }
                                                        }
                                                    })
                                            .subscribeOn(Schedulers.boundedElastic());

                            return Mono.just(
                                    new SkillArchive(
                                            SkillArchive.Format.ZIP, chunkFlux, response::close));
                        });
    }

    private static int fillChunk(InputStream in, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int n = in.read(buffer, offset, buffer.length - offset);
            if (n < 0) {
                return offset == 0 ? -1 : offset;
            }
            offset += n;
        }
        return offset;
    }

    private Mono<JsonNode> requestJson(HttpUrl url, boolean allowMissing) {
        return requestWithRetry(
                url,
                "application/json",
                allowMissing,
                0,
                body -> {
                    byte[] bytes = readBoundedBytes(body, MAX_METADATA_BYTES);
                    try {
                        JsonNode node = JSON.readTree(bytes);
                        if (node != null && node.isObject()) {
                            return node;
                        }
                    } catch (JsonProcessingException ignored) {
                        // Avoid echoing arbitrary upstream payloads in parse errors.
                    }
                    throw new IOException("Invalid ClawHub JSON response");
                });
    }

    private Mono<String> requestText(HttpUrl url, boolean allowMissing) {
        return requestWithRetry(
                url,
                "text/markdown, text/plain, */*",
                allowMissing,
                0,
                body -> {
                    byte[] bytes = readBoundedBytes(body, MAX_METADATA_BYTES);
                    return new String(bytes, StandardCharsets.UTF_8);
                });
    }

    private interface BodyReader<T> {
        T read(ResponseBody body) throws IOException;
    }

    private <T> Mono<T> requestWithRetry(
            HttpUrl url,
            String accept,
            boolean allowMissing,
            int attempt,
            BodyReader<T> bodyReader) {
        return executeAsync(url, accept)
                .flatMap(
                        response -> {
                            try (response) {
                                int code = response.code();
                                if (code == 429 && attempt < maxRetries) {
                                    Duration delay = computeRetryDelay(response.headers());
                                    return Mono.delay(delay, Schedulers.parallel())
                                            .then(
                                                    Mono.defer(
                                                            () ->
                                                                    requestWithRetry(
                                                                            url,
                                                                            accept,
                                                                            allowMissing,
                                                                            attempt + 1,
                                                                            bodyReader)));
                                }
                                if (allowMissing && code == 404) {
                                    return Mono.empty();
                                }
                                if (!response.isSuccessful()) {
                                    String retryAfter = response.header("Retry-After");
                                    String bodyText = readBoundedErrorText(response.body());
                                    String detail =
                                            code == 429
                                                    ? "Rate limit exceeded after retries"
                                                    : describeError(code, bodyText);
                                    return Mono.error(
                                            new SkillHubException(hubId, code, detail, retryAfter));
                                }
                                ResponseBody body = response.body();
                                if (body == null) {
                                    return Mono.error(
                                            new SkillHubException(
                                                    hubId, code, "Empty response body"));
                                }
                                return Mono.just(bodyReader.read(body));
                            } catch (IOException | RuntimeException e) {
                                return Mono.error(e);
                            }
                        });
    }

    private Mono<Response> executeAsync(HttpUrl url, String acceptHeader) {
        return Mono.<Response>create(
                        sink -> {
                            Request.Builder req =
                                    new Request.Builder().url(url).header("Accept", acceptHeader);
                            if (apiToken != null) {
                                req.header("Authorization", "Bearer " + apiToken);
                            }
                            Call call = httpClient.newCall(req.build());
                            sink.onCancel(call::cancel);
                            call.enqueue(
                                    new Callback() {
                                        @Override
                                        public void onFailure(Call call, IOException e) {
                                            sink.error(e);
                                        }

                                        @Override
                                        public void onResponse(Call call, Response response) {
                                            sink.success(response);
                                        }
                                    });
                        })
                .doOnDiscard(Response.class, Response::close);
    }

    private static byte[] readBoundedBytes(ResponseBody body, long maxBytes) throws IOException {
        if (body.contentLength() > maxBytes || body.source().request(maxBytes + 1)) {
            throw new IOException("ClawHub response exceeds " + maxBytes + " bytes");
        }
        return body.bytes();
    }

    private static String readBoundedErrorText(ResponseBody body) {
        if (body == null) {
            return "";
        }
        try (InputStream in = body.byteStream();
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while (total < MAX_ERROR_BODY_BYTES
                    && (n = in.read(buf, 0, Math.min(buf.length, MAX_ERROR_BODY_BYTES - total)))
                            >= 0) {
                out.write(buf, 0, n);
                total += n;
            }
            return out.toString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    Duration computeRetryDelay(Headers headers) {
        double baseSeconds = resolveRetrySeconds(headers, clock);
        long baseMillis = (long) Math.max(0.0, baseSeconds * 1000.0);
        long jitter =
                jitterMaxMillis > 0 ? ThreadLocalRandom.current().nextLong(jitterMaxMillis + 1) : 0;
        return Duration.ofMillis(baseMillis + jitter);
    }

    static double resolveRetrySeconds(Headers headers, Clock clock) {
        String retryAfter = headers.get("Retry-After");
        if (retryAfter != null && !retryAfter.isBlank()) {
            String trimmed = retryAfter.strip();
            try {
                return Math.max(0.0, Double.parseDouble(trimmed));
            } catch (NumberFormatException ignored) {
                try {
                    Instant target =
                            ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
                                    .toInstant();
                    long diffMillis = Duration.between(clock.instant(), target).toMillis();
                    return Math.max(0.0, diffMillis / 1000.0);
                } catch (DateTimeParseException ignoredDate) {
                    // Fall through to RateLimit-Reset headers.
                }
            }
        }

        String reset = headers.get("RateLimit-Reset");
        if (reset != null && !reset.isBlank()) {
            try {
                return Math.max(0.0, Double.parseDouble(reset.strip()));
            } catch (NumberFormatException ignored) {
                // Fall through to X-RateLimit-Reset.
            }
        }

        String xReset = headers.get("X-RateLimit-Reset");
        if (xReset != null && !xReset.isBlank()) {
            try {
                double epochSeconds = Double.parseDouble(xReset.strip());
                double nowSeconds = clock.millis() / 1000.0;
                return Math.max(0.0, epochSeconds - nowSeconds);
            } catch (NumberFormatException ignored) {
                // Fall back to default delay.
            }
        }
        return 1.0;
    }

    static String describeError(int statusCode, String body) {
        if (statusCode != 409 || body == null || body.isBlank()) {
            return body == null ? "" : body.strip();
        }
        try {
            JsonNode payload = JSON.readTree(body);
            if (!"AMBIGUOUS_SKILL_SLUG".equals(textOrNull(payload, "code"))) {
                return body.strip();
            }
            List<String> refs = new ArrayList<>();
            JsonNode matches = payload.path("matches");
            if (matches.isArray()) {
                for (JsonNode match : matches) {
                    String ref = textOrNull(match, "ref");
                    if (ref != null && !ref.isBlank()) {
                        refs.add(ref);
                    }
                }
            }
            String slug = textOrNull(payload, "slug");
            return "Several publishers use the skill name '"
                    + (slug == null ? "" : slug)
                    + "': "
                    + String.join(", ", refs)
                    + ". Search for it by name and install the qualified owner/slug.";
        } catch (IOException e) {
            return body.strip();
        }
    }

    /**
     * Render ClawHub's generated {@code 0.YYYYMMDD.HHMMSS} timestamp versions as {@code YYYY-MM-DD}
     * while leaving standard semver and invalid dates untouched.
     */
    static String humanizeVersion(String version) {
        if (version == null) {
            return null;
        }
        Matcher matcher = TIMESTAMP_VERSION_PATTERN.matcher(version);
        if (!matcher.matches()) {
            return version;
        }
        try {
            LocalDateTime dt =
                    LocalDateTime.parse(
                            matcher.group(1) + matcher.group(2), TIMESTAMP_VERSION_FORMAT);
            return dt.toLocalDate().toString();
        } catch (DateTimeParseException e) {
            return version;
        }
    }

    static CardRef splitCardId(String cardId) {
        if (cardId == null || cardId.isBlank()) {
            throw new IllegalArgumentException("cardId must not be null or blank");
        }
        String trimmed = cardId.strip();
        int slash = trimmed.indexOf('/');
        if (slash < 0) {
            validateSegment(trimmed, "slug");
            return new CardRef(null, trimmed);
        }
        if (trimmed.indexOf('/', slash + 1) >= 0) {
            throw new IllegalArgumentException(
                    "Invalid cardId '" + cardId + "': expected 'slug' or 'owner/slug'");
        }
        String owner = trimmed.substring(0, slash);
        String slug = trimmed.substring(slash + 1);
        validateSegment(owner, "ownerHandle");
        validateSegment(slug, "slug");
        return new CardRef(owner, slug);
    }

    private static void validateSegment(String value, String label) {
        if (value.isEmpty()
                || ".".equals(value)
                || "..".equals(value)
                || !SEGMENT_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid " + label + ": '" + value + "'");
        }
    }

    private SkillCard toCard(JsonNode item) {
        String slug = Objects.requireNonNull(textOrNull(item, "slug"), "slug");

        String rawVersion = null;
        JsonNode latest = item.get("latestVersion");
        if (latest != null && latest.isObject()) {
            rawVersion = textOrNull(latest, "version");
        } else if (latest != null && latest.isTextual()) {
            rawVersion = latest.asText();
        }
        if (rawVersion == null || rawVersion.isBlank()) {
            rawVersion = textOrNull(item, "version");
        }

        Instant updatedAt = null;
        JsonNode updatedNode = item.get("updatedAt");
        if (updatedNode != null && updatedNode.isNumber()) {
            updatedAt = Instant.ofEpochMilli(updatedNode.asLong());
        }

        JsonNode stats = item.path("stats");
        boolean hasStatsObj = stats.isObject();

        JsonNode owner = item.get("owner");
        if (owner == null || !owner.isObject()) {
            owner = item.path("native").path("owner");
        }
        boolean hasOwnerObj = owner != null && owner.isObject();

        String handle = textOrNull(item, "ownerHandle");
        if ((handle == null || handle.isBlank()) && hasOwnerObj) {
            handle = textOrNull(owner, "handle");
        }

        String canonical = textOrNull(item, "canonicalUrl");
        String url;
        if (canonical != null && !canonical.isBlank()) {
            if (canonical.startsWith("https://") || canonical.startsWith("http://")) {
                url = canonical;
            } else if (canonical.startsWith("/")) {
                url = baseUrlString + canonical;
            } else {
                url = baseUrlString + "/" + canonical;
            }
        } else {
            url = baseUrlString + "/skills/" + slug;
        }

        List<String> tags = new ArrayList<>();
        JsonNode topics = item.path("topics");
        if (topics.isArray()) {
            for (JsonNode topic : topics) {
                if (topic.isTextual() && !topic.asText().isBlank()) {
                    tags.add(topic.asText());
                }
            }
        }

        String author = null;
        String icon = null;
        if (hasOwnerObj) {
            author = textOrNull(owner, "displayName");
            if (author == null || author.isBlank()) {
                author = textOrNull(owner, "handle");
            }
            icon = textOrNull(owner, "image");
        }

        Integer installs = hasStatsObj ? intOrNull(stats, "installs") : null;
        Integer downloads = hasStatsObj ? intOrNull(stats, "downloads") : null;
        if (downloads == null) {
            downloads = intOrNull(item, "downloads");
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        for (String key : List.of("stats", "downloads", "tags")) {
            JsonNode metaVal = item.get(key);
            if (metaVal != null && !metaVal.isNull() && !metaVal.isMissingNode()) {
                if ((metaVal.isObject() || metaVal.isArray()) && metaVal.isEmpty()) {
                    continue;
                }
                metadata.put(key, JSON.convertValue(metaVal, Object.class));
            }
        }

        String id = (handle != null && !handle.isBlank()) ? handle + "/" + slug : slug;
        String summary = textOrNull(item, "summary");
        return new SkillCard(
                hubId,
                id,
                slug,
                textOrNull(item, "displayName"),
                summary == null ? "" : summary,
                tags,
                humanizeVersion(rawVersion),
                updatedAt,
                author,
                icon,
                installs,
                downloads,
                url,
                null,
                metadata);
    }

    private static String stripBom(String s) {
        if (s != null && !s.isEmpty() && s.charAt(0) == '\uFEFF') {
            return s.substring(1);
        }
        return s == null ? "" : s;
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode child = node.get(field);
        if (child == null || child.isNull() || !child.isTextual()) {
            return null;
        }
        String text = child.asText();
        return text.isEmpty() ? null : text;
    }

    private static Integer intOrNull(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode child = node.get(field);
        if (child == null || child.isNull() || !child.isIntegralNumber()) {
            return null;
        }
        return child.asInt();
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be null or blank");
        }
        return value;
    }

    record CardRef(String ownerHandle, String slug) {}

    /** Builder for {@link ClawSkillHub}. */
    public static final class Builder {
        private String hubId = DEFAULT_HUB_ID;
        private String displayName = DEFAULT_DISPLAY_NAME;
        private String description = DEFAULT_DESCRIPTION;
        private String iconUrl = DEFAULT_ICON_URL;
        private String baseUrl = DEFAULT_BASE_URL;
        private String apiToken;
        private Duration timeout = DEFAULT_TIMEOUT;
        private int maxRetries = DEFAULT_MAX_RETRIES;
        private int chunkSize = DEFAULT_CHUNK_SIZE;
        private long maxArchiveBytes = DEFAULT_MAX_ARCHIVE_BYTES;
        private long jitterMaxMillis = 1000L;
        private Clock clock = Clock.systemUTC();

        private Builder() {}

        public Builder hubId(String hubId) {
            this.hubId = hubId;
            return this;
        }

        public Builder displayName(String displayName) {
            this.displayName = displayName;
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        public Builder iconUrl(String iconUrl) {
            this.iconUrl = iconUrl;
            return this;
        }

        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        public Builder apiToken(String apiToken) {
            this.apiToken = apiToken;
            return this;
        }

        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        public Builder maxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
            return this;
        }

        public Builder chunkSize(int chunkSize) {
            this.chunkSize = chunkSize;
            return this;
        }

        public Builder maxArchiveBytes(long maxArchiveBytes) {
            this.maxArchiveBytes = maxArchiveBytes;
            return this;
        }

        // Package-private hooks for deterministic backoff tests without wall-clock sleeps.
        Builder jitterMaxMillis(long jitterMaxMillis) {
            this.jitterMaxMillis = jitterMaxMillis;
            return this;
        }

        Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        public ClawSkillHub build() {
            return new ClawSkillHub(this);
        }
    }
}
