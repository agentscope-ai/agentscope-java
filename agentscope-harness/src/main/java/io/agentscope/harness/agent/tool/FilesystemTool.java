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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolErrorMetadata;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolDescriptionProvider;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.FileDownloadResponse;
import io.agentscope.harness.agent.filesystem.model.FileInfo;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepMatch;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import io.agentscope.harness.agent.filesystem.model.WriteResult;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.workspace.WorkspacePathNormalizer;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * File system tools backed by a {@link AbstractFilesystem}, exposing read/write/edit/grep/glob
 * operations as agent-callable tools.
 */
public class FilesystemTool implements ToolDescriptionProvider {

    static final int DEFAULT_GREP_LIMIT = 100;
    static final int DEFAULT_GLOB_LIMIT = 200;
    static final int MAX_SEARCH_LIMIT = 1_000;

    /** Default read page size in Unicode code points. */
    public static final int DEFAULT_READ_CHARS = 16_000;

    /** Default application limit for a read page in Unicode code points. */
    public static final int DEFAULT_MAX_READ_CHARS = 32_000;

    /**
     * Conservative default media types accepted by mainstream multimodal models. Used when the
     * caller does not declare model input types; PDFs are not included, so PDFs fall back to text
     * extraction by default.
     */
    public static final List<String> DEFAULT_MODEL_INPUT_TYPES =
            List.of("image/png", "image/jpeg", "image/gif", "image/webp");

    static final String PDF_MEDIA_TYPE = "application/pdf";

    static final String READ_FILE_BASE_DESCRIPTION =
            "Read a file's content. Unrecognized binary file types come back base64-encoded."
                    + " Images that cannot be delivered to the model return an error."
                    + " Paginate large files with offset (0-indexed start"
                    + " line) and limit (max lines). Output is also bounded by max_chars (Unicode"
                    + " code points). Continue with char_offset, keeping path, offset and limit"
                    + " unchanged, instead of reading everything at once; before editing, read the"
                    + " target region with enough surrounding context so your edit matches the"
                    + " current content.";

    private static final Map<String, String> IMAGE_MEDIA_TYPES =
            Map.ofEntries(
                    Map.entry(".png", "image/png"),
                    Map.entry(".jpg", "image/jpeg"),
                    Map.entry(".jpeg", "image/jpeg"),
                    Map.entry(".gif", "image/gif"),
                    Map.entry(".webp", "image/webp"),
                    Map.entry(".bmp", "image/bmp"),
                    Map.entry(".tiff", "image/tiff"),
                    Map.entry(".tif", "image/tiff"),
                    Map.entry(".ico", "image/x-icon"));

    private final AbstractFilesystem abstractFilesystem;
    private final WorkspacePathNormalizer pathNormalizer;
    private final int readFileMaxChars;
    private final CompactionConfig.TruncateArgsConfig truncateArgsConfig;
    private final List<String> modelInputTypes;
    private final Model configuredModel;
    private final Model fallbackModel;

    private record MediaRoute(FilesystemTool owner, Predicate<String> supported) {}

    public FilesystemTool(AbstractFilesystem abstractFilesystem) {
        this(abstractFilesystem, null);
    }

    public FilesystemTool(
            AbstractFilesystem abstractFilesystem, WorkspacePathNormalizer pathNormalizer) {
        this(abstractFilesystem, pathNormalizer, DEFAULT_MAX_READ_CHARS);
    }

    /**
     * Creates file tools with an application-defined read page limit.
     *
     * @param readFileMaxChars maximum Unicode code points per page, at least {@link
     *     #DEFAULT_READ_CHARS}
     * @throws IllegalArgumentException if the limit is smaller than the default page size
     */
    public FilesystemTool(
            AbstractFilesystem abstractFilesystem,
            WorkspacePathNormalizer pathNormalizer,
            int readFileMaxChars) {
        this(abstractFilesystem, pathNormalizer, readFileMaxChars, null);
    }

    /**
     * Creates file tools with an application-defined read page limit and optional argument
     * truncation config used to reject echoed history-omission placeholders on write/edit.
     *
     * @param readFileMaxChars maximum Unicode code points per page, at least {@link
     *     #DEFAULT_READ_CHARS}
     * @param truncateArgsConfig active argument truncation configuration, or {@code null}
     * @throws IllegalArgumentException if the limit is smaller than the default page size
     */
    public FilesystemTool(
            AbstractFilesystem abstractFilesystem,
            WorkspacePathNormalizer pathNormalizer,
            int readFileMaxChars,
            CompactionConfig.TruncateArgsConfig truncateArgsConfig) {
        this(abstractFilesystem, pathNormalizer, readFileMaxChars, truncateArgsConfig, null);
    }

    /**
     * Creates file tools with an application-defined read page limit, optional argument truncation
     * config, and declared media types. Standalone callers are responsible for ensuring their
     * consumer can receive the declared media as tool results.
     *
     * @param readFileMaxChars maximum Unicode code points per page, at least {@link
     *     #DEFAULT_READ_CHARS}
     * @param truncateArgsConfig active argument truncation configuration, or {@code null}
     * @param modelInputTypes media types the configured model accepts as input (for example
     *     {@code image/png}, {@code image/*}, or {@code application/pdf}); {@code null} uses
     *     {@link #DEFAULT_MODEL_INPUT_TYPES}, while an empty list disables image and native PDF
     *     reading
     * @throws IllegalArgumentException if the limit is smaller than the default page size
     */
    public FilesystemTool(
            AbstractFilesystem abstractFilesystem,
            WorkspacePathNormalizer pathNormalizer,
            int readFileMaxChars,
            CompactionConfig.TruncateArgsConfig truncateArgsConfig,
            List<String> modelInputTypes) {
        this(
                abstractFilesystem,
                pathNormalizer,
                readFileMaxChars,
                truncateArgsConfig,
                modelInputTypes,
                null,
                null);
    }

    /**
     * Creates file tools that also check whether the runtime can deliver the selected media.
     *
     * @param modelInputTypes accepted input MIME types or globs, or {@code null} for defaults
     * @param configuredModel model that owns the MIME declaration, or {@code null} for standalone
     *     use without a model transport
     * @param fallbackModel optional failover model that may receive the same result
     */
    public FilesystemTool(
            AbstractFilesystem abstractFilesystem,
            WorkspacePathNormalizer pathNormalizer,
            int readFileMaxChars,
            CompactionConfig.TruncateArgsConfig truncateArgsConfig,
            List<String> modelInputTypes,
            Model configuredModel,
            Model fallbackModel) {
        if (readFileMaxChars < DEFAULT_READ_CHARS) {
            throw new IllegalArgumentException(
                    "readFileMaxChars must be at least " + DEFAULT_READ_CHARS);
        }
        this.abstractFilesystem = abstractFilesystem;
        this.pathNormalizer = pathNormalizer;
        this.readFileMaxChars = readFileMaxChars;
        this.truncateArgsConfig = truncateArgsConfig;
        this.modelInputTypes =
                modelInputTypes == null ? DEFAULT_MODEL_INPUT_TYPES : List.copyOf(modelInputTypes);
        this.configuredModel = configuredModel;
        this.fallbackModel = fallbackModel;
    }

    /** Returns the configured MIME declaration (or its defaults), not transport capabilities. */
    public List<String> getModelInputTypes() {
        return modelInputTypes;
    }

    @Override
    public String getToolDescription(String toolName, String defaultDescription) {
        return "read_file".equals(toolName) ? catalogReadFileDescription() : defaultDescription;
    }

    /**
     * Returns the static catalog description. For Harness, a search snapshot can precede model
     * routing, so it must not promise native media.
     */
    public String catalogReadFileDescription() {
        return configuredModel == null
                ? readFileDescription()
                : describeReadFile(type -> false, "Text is extracted per page by default.");
    }

    /** Returns the read description for the configured model or standalone declaration. */
    public String readFileDescription() {
        return describeReadFile(mediaSupport(null), "Text is extracted per page.");
    }

    /** Returns the description for the model and options at final request preparation. */
    public String readFileDescription(
            RuntimeContext context, Model target, GenerateOptions options) {
        return describeReadFile(
                requestMediaSupport(context, target, options), "Text is extracted per page.");
    }

    /** Records the final route for tools requested by this reasoning step. */
    public void recordReadFileRoute(RuntimeContext context, Model target, GenerateOptions options) {
        context.put(
                MediaRoute.class,
                new MediaRoute(this, requestMediaSupport(context, target, options)));
    }

    /** Clears any preceding route before starting a new reasoning step. */
    public void clearReadFileRoute(RuntimeContext context) {
        context.put(MediaRoute.class, new MediaRoute(this, type -> false));
    }

    private String describeReadFile(Predicate<String> mediaSupport, String pdfFallbackDescription) {
        StringBuilder description = new StringBuilder(READ_FILE_BASE_DESCRIPTION);
        List<String> imageTypes = supportedImageInputTypes(mediaSupport);
        if (!imageTypes.isEmpty()) {
            description
                    .append("\n- This tool allows you to read images (")
                    .append(String.join(", ", imageTypes))
                    .append(
                            "). When reading an image file the contents are presented visually as"
                                    + " you're a multimodal LLM.");
        }
        if (!pdfBoxAvailable()) {
            description.append(
                    "\n- PDF files cannot be read because the optional"
                            + " org.apache.pdfbox:pdfbox dependency is not on the classpath.");
            return description.toString();
        }
        boolean nativePdf = mediaSupport.test(PDF_MEDIA_TYPE);
        description
                .append("\n- This tool can read PDF files (.pdf). ")
                .append(
                        nativePdf
                                ? "When reading a PDF file the pages are presented to you as a"
                                        + " document."
                                : pdfFallbackDescription)
                .append(" For large PDFs (more than ")
                .append(PdfSupport.MAX_PAGES_WITHOUT_RANGE)
                .append(
                        " pages), you MUST provide the pages parameter to read specific pages (max"
                                + " ")
                .append(PdfSupport.MAX_PAGES_PER_READ)
                .append(" pages per request).");
        return description.toString();
    }

    private static boolean pdfBoxAvailable() {
        try {
            Class.forName("org.apache.pdfbox.Loader", false, FilesystemTool.class.getClassLoader());
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private List<String> supportedImageInputTypes(Predicate<String> mediaSupport) {
        return IMAGE_MEDIA_TYPES.values().stream()
                .distinct()
                .filter(mediaSupport)
                .sorted()
                .toList();
    }

    private Predicate<String> mediaSupport(RuntimeContext context) {
        if (configuredModel == null) {
            return type -> matchesInputType(type, modelInputTypes);
        }
        MediaRoute route = context != null ? context.get(MediaRoute.class) : null;
        if (route != null && route.owner() == this) {
            return route.supported();
        }
        if (context != null && context.getRunId() != null) {
            // A resumed or synthetic tool call need not have a prepared model request.
            return type -> false;
        }
        return requestMediaSupport(context, primaryModel(context), null);
    }

    private Model primaryModel(RuntimeContext context) {
        Model selected = context != null ? context.get(Model.class) : null;
        return selected != null ? selected : configuredModel;
    }

    private Predicate<String> requestMediaSupport(
            RuntimeContext context, Model target, GenerateOptions options) {
        String modelName = options != null ? options.getModelName() : null;
        // A fallback can request the tool, but the next reasoning step tries the primary again.
        Model alternate = fallbackModel == target ? primaryModel(context) : fallbackModel;
        return type ->
                canDeliver(type, target, modelName)
                        && (alternate == null
                                || alternate == target
                                || canDeliver(type, alternate, modelName));
    }

    private boolean canDeliver(String mediaType, Model model, String wireModelName) {
        if (model == null
                || (wireModelName != null
                        && !Objects.equals(wireModelName, model.getModelName()))) {
            return false;
        }
        List<String> inputTypes =
                model == configuredModel ? modelInputTypes : DEFAULT_MODEL_INPUT_TYPES;
        return matchesInputType(mediaType, inputTypes) && model.supportsToolResultMedia(mediaType);
    }

    static boolean matchesInputType(String mediaType, List<String> patterns) {
        if (mediaType == null || patterns == null || patterns.isEmpty()) {
            return false;
        }
        String normalized = mediaType.toLowerCase(Locale.ROOT);
        for (String pattern : patterns) {
            if (pattern == null || pattern.isBlank()) {
                continue;
            }
            if (globMatches(normalized, pattern.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static boolean globMatches(String value, String pattern) {
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                regex.append(".*");
            } else if (c == '?') {
                regex.append('.');
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return value.matches(regex.toString());
    }

    private static String fileName(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static String extension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(dot).toLowerCase(Locale.ROOT) : "";
    }

    private record BinaryRead(byte[] bytes, String error) {}

    private BinaryRead readBinary(RuntimeContext runtimeContext, String normalizedPath) {
        List<FileDownloadResponse> responses =
                abstractFilesystem.downloadFiles(runtimeContext, List.of(normalizedPath));
        if (responses == null || responses.isEmpty()) {
            return new BinaryRead(null, "File '" + normalizedPath + "' not found");
        }
        FileDownloadResponse response = responses.get(0);
        if (response == null) {
            return new BinaryRead(null, "File '" + normalizedPath + "' not found");
        }
        if (!response.isSuccess()) {
            return new BinaryRead(null, normalizeDownloadError(response.error(), normalizedPath));
        }
        return new BinaryRead(response.content() != null ? response.content() : new byte[0], null);
    }

    private static String normalizeDownloadError(String error, String normalizedPath) {
        if (error == null) {
            return "File '" + normalizedPath + "' not found";
        }
        String lower = error.toLowerCase(Locale.ROOT);
        if (lower.contains("file_not_found")
                || lower.contains("no such file")
                || lower.contains("is_directory")
                || lower.contains("not found")) {
            return "File '" + normalizedPath + "' not found";
        }
        if (lower.contains("permission_denied") || lower.contains("permission denied")) {
            return "Permission denied: " + normalizedPath;
        }
        return error;
    }

    private ToolResultBlock readImageFile(
            RuntimeContext runtimeContext,
            String normalizedPath,
            String fileName,
            String mediaType) {
        BinaryRead read = readBinary(runtimeContext, normalizedPath);
        if (read.error() != null) {
            return filesystemError(read.error(), normalizedPath);
        }
        Predicate<String> support = mediaSupport(runtimeContext);
        if (!support.test(mediaType)) {
            List<String> imageTypes = supportedImageInputTypes(support);
            String message =
                    imageTypes.isEmpty()
                            ? "Unsupported image type "
                                    + mediaType
                                    + ": image reading is disabled for this model or its formatter"
                                    + " cannot deliver images in tool results."
                            : "Unsupported image type "
                                    + mediaType
                                    + ", only "
                                    + String.join(", ", imageTypes)
                                    + " are supported.";
            return ToolResultBlock.error(message)
                    .withMetadata(
                            ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT, normalizedPath));
        }
        DataBlock block =
                DataBlock.builder()
                        .source(
                                Base64Source.builder()
                                        .mediaType(mediaType)
                                        .data(Base64.getEncoder().encodeToString(read.bytes()))
                                        .build())
                        .name(fileName)
                        .build();
        return ToolResultBlock.of(block).withState(ToolResultState.SUCCESS);
    }

    private ToolResultBlock readPdfFile(
            RuntimeContext runtimeContext,
            String normalizedPath,
            String fileName,
            String pages,
            int start,
            int size) {
        BinaryRead read = readBinary(runtimeContext, normalizedPath);
        if (read.error() != null) {
            return filesystemError(read.error(), normalizedPath);
        }
        boolean nativePdf = mediaSupport(runtimeContext).test(PDF_MEDIA_TYPE);
        PdfSupport.PdfReadResult result;
        try {
            result = PdfSupport.readPdf(read.bytes(), normalizedPath, pages, nativePdf);
        } catch (LinkageError e) {
            return ToolResultBlock.error(
                            "PDF support requires the org.apache.pdfbox:pdfbox dependency on the"
                                    + " classpath.")
                    .withMetadata(ToolErrorMetadata.of(ToolErrorKind.IO_ERROR, normalizedPath));
        }
        if (result.error() != null) {
            return result.error();
        }
        if (result.text() != null) {
            return paginateText(result.text(), start, size, normalizedPath, true);
        }
        byte[] documentBytes = result.documentBytes();
        DocumentBlock block =
                DocumentBlock.builder()
                        .source(
                                Base64Source.builder()
                                        .mediaType(PDF_MEDIA_TYPE)
                                        .data(Base64.getEncoder().encodeToString(documentBytes))
                                        .build())
                        .name(fileName)
                        .mimeType(PDF_MEDIA_TYPE)
                        .sizeBytes((long) documentBytes.length)
                        .build();
        return ToolResultBlock.of(block).withState(ToolResultState.SUCCESS);
    }

    private ToolResultBlock paginateText(
            String content, int start, int size, String normalizedPath, boolean pdf) {
        int total = content.codePointCount(0, content.length());
        if (start > total) {
            return ToolResultBlock.error(
                            "char_offset exceeds the selected content length: " + total)
                    .withMetadata(
                            ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT, normalizedPath));
        }
        int end = start + Math.min(size, total - start);
        String page =
                content.substring(
                        content.offsetByCodePoints(0, start), content.offsetByCodePoints(0, end));
        if (end < total) {
            page +=
                    pdf
                            ? "\n[Output truncated. Continue with char_offset="
                                    + end
                                    + " and the same path and pages. Offsets count Unicode code"
                                    + " points within the selected page text.]"
                            : "\n[Output truncated. Continue with char_offset="
                                    + end
                                    + " and the same path, offset and limit. Offsets count"
                                    + " Unicode code points within the selected line range.]";
        }
        return ToolResultBlock.success(page);
    }

    static final int MAX_LISTING_ENTRIES = 200;
    static final int MAX_LISTING_CHARS = 16000;

    private static String boundedListing(
            java.util.stream.Stream<String> lines, int total, int limit, String resultLabel) {
        StringBuilder out = new StringBuilder();
        var iterator = lines.iterator();
        int count = 0;
        boolean characterLimitReached = false;
        while (count < limit && iterator.hasNext()) {
            String line = iterator.next();
            int separatorLength = count > 0 ? 1 : 0;
            if (out.length() + line.length() + separatorLength > MAX_LISTING_CHARS) {
                characterLimitReached = true;
                break;
            }
            if (count++ > 0) out.append('\n');
            out.append(line);
        }
        if (count == total) {
            return out.toString();
        }
        String guidance =
                characterLimitReached
                        ? "Output character limit of "
                                + MAX_LISTING_CHARS
                                + " reached; narrow the path/pattern."
                        : "entries".equals(resultLabel)
                                ? "Listing limit of " + limit + " reached; narrow the directory."
                                : limit < MAX_SEARCH_LIMIT
                                        ? "Narrow the path/pattern or increase limit (hard maximum:"
                                                + " "
                                                + MAX_SEARCH_LIMIT
                                                + ")."
                                        : "Hard maximum of "
                                                + MAX_SEARCH_LIMIT
                                                + " reached; narrow the path/pattern to retrieve"
                                                + " more targeted results.";
        return out
                + "\n[Results truncated: showing "
                + count
                + " of "
                + total
                + " "
                + resultLabel
                + ". "
                + guidance
                + "]";
    }

    private String norm(String path, RuntimeContext runtimeContext) {
        return pathNormalizer != null ? pathNormalizer.normalize(path, runtimeContext) : path;
    }

    /**
     * Classifies a backend error at the tool boundary. Filesystem backends report a message and,
     * for writes, an explicit already-exists flag; the tool adds the machine-readable kind without
     * changing the text or the backend contract.
     */
    private static ToolResultBlock filesystemError(String message, String scope) {
        return ToolResultBlock.error(message)
                .withMetadata(ToolErrorMetadata.of(classifyFilesystemError(message, scope), scope));
    }

    private static ToolErrorKind classifyFilesystemError(String message, String scope) {
        String error = message == null ? "" : message;
        if (error.startsWith("Error: ")) error = error.substring(7);
        // Strip only a known operation envelope with this exact path. Never scan arbitrary
        // path names, replacement text, or backend diagnostics for error keywords.
        for (String operation : List.of("reading file", "writing file", "editing file")) {
            String prefix = "Error " + operation + " '" + scope + "': ";
            if (error.startsWith(prefix)) {
                error = error.substring(prefix.length());
                break;
            }
        }
        String lower = error.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("string not found in file:")
                || lower.startsWith("oldstring must ")
                || lower.startsWith("newstring must ")
                || lower.matches(
                        "(?s)string '.*' appears (?:[0-9]+ times in file|multiple times)\\. use"
                                + " replaceall=true .*")) {
            return ToolErrorKind.INVALID_ARGUMENT;
        }
        if (error.equals("File '" + scope + "' not found")
                || lower.startsWith("path does not exist:")
                || lower.startsWith("source does not exist:")
                || lower.equals("file_not_found")
                || lower.endsWith(": file_not_found")
                || lower.equals("no such file")
                || lower.equals("no such file or directory")
                || lower.startsWith("file not found:")) {
            return ToolErrorKind.NOT_FOUND;
        }
        if (lower.equals("already exists")
                || lower.startsWith("file already exists:")
                || error.startsWith("Edit conflict on '" + scope + "' after ")) {
            return ToolErrorKind.CONFLICT;
        }
        if (lower.equals("permission denied")
                || lower.startsWith("permission denied:")
                || lower.equals("access denied")
                || lower.startsWith("access denied:")
                || lower.startsWith("cannot delete shared ")
                || lower.startsWith("cannot read shared ")
                || lower.startsWith("read-only filesystem:")) {
            return ToolErrorKind.PERMISSION_DENIED;
        }
        if (lower.startsWith("not a directory:")
                || lower.startsWith("invalid file data")
                || lower.startsWith("line offset ")
                || error.equals("File '" + scope + "' is empty")
                || lower.equals("file is not valid utf-8")) {
            return ToolErrorKind.INVALID_ARGUMENT;
        }
        return ToolErrorKind.IO_ERROR;
    }

    @Tool(
            name = "read_file",
            readOnly = true,
            evictable = false,
            prunable = false,
            description = READ_FILE_BASE_DESCRIPTION)
    public ToolResultBlock readFile(
            RuntimeContext runtimeContext,
            @ToolParam(name = "path", description = "File path to read") String path,
            @ToolParam(
                            name = "offset",
                            description = "Start line (0-indexed). Default: 0 (from beginning)",
                            required = false)
                    Integer offset,
            @ToolParam(
                            name = "limit",
                            description = "Max lines to return. Default: 0 (all lines)",
                            required = false)
                    Integer limit,
            @ToolParam(
                            name = "char_offset",
                            description =
                                    "Unicode code point offset within the selected line range."
                                            + " Default: 0",
                            required = false)
                    Integer charOffset,
            @ToolParam(
                            name = "max_chars",
                            description =
                                    "Maximum Unicode code points per page. Default: 16000; clamped"
                                        + " to the application-configured maximum (default: 32000)",
                            required = false)
                    Integer maxChars,
            @ToolParam(
                            name = "pages",
                            description =
                                    "Page range for PDF files (e.g. \"1-5\", \"3\", \"10-20\")."
                                            + " Required when the PDF has more than 10 pages; at"
                                            + " most 20 pages per request. Only applies to PDF"
                                            + " files.",
                            required = false)
                    String pages) {
        if (pages == null) {
            // Keep the pre-pages entry point overridable for existing subclasses.
            return readFile(runtimeContext, path, offset, limit, charOffset, maxChars);
        }
        return readFileInternal(runtimeContext, path, offset, limit, charOffset, maxChars, pages);
    }

    /** Read a text or media file using the default character page size. */
    public ToolResultBlock readFile(
            RuntimeContext runtimeContext, String path, Integer offset, Integer limit) {
        return readFile(runtimeContext, path, offset, limit, null, null, null);
    }

    /** Read a text or media file with explicit character paging and no PDF page range. */
    public ToolResultBlock readFile(
            RuntimeContext runtimeContext,
            String path,
            Integer offset,
            Integer limit,
            Integer charOffset,
            Integer maxChars) {
        return readFileInternal(runtimeContext, path, offset, limit, charOffset, maxChars, null);
    }

    private ToolResultBlock readFileInternal(
            RuntimeContext runtimeContext,
            String path,
            Integer offset,
            Integer limit,
            Integer charOffset,
            Integer maxChars,
            String pages) {
        int start = charOffset != null ? charOffset : 0;
        int size = maxChars != null ? Math.min(maxChars, readFileMaxChars) : DEFAULT_READ_CHARS;
        String normalizedPath = norm(path, runtimeContext);
        if (start < 0 || size < 1) {
            return ToolResultBlock.error(
                            "char_offset must be non-negative and max_chars must be greater than 0")
                    .withMetadata(
                            ToolErrorMetadata.of(
                                    ToolErrorKind.INVALID_ARGUMENT,
                                    normalizedPath == null ? "" : normalizedPath));
        }
        if (normalizedPath == null || normalizedPath.isBlank()) {
            return ToolResultBlock.error("Path must not be null or blank")
                    .withMetadata(
                            ToolErrorMetadata.of(
                                    ToolErrorKind.INVALID_ARGUMENT,
                                    normalizedPath == null ? "" : normalizedPath));
        }
        String fileName = fileName(normalizedPath);
        String extension = extension(fileName);
        if (".pdf".equals(extension)) {
            return readPdfFile(runtimeContext, normalizedPath, fileName, pages, start, size);
        }
        String imageMediaType = IMAGE_MEDIA_TYPES.get(extension);
        if (imageMediaType != null) {
            return readImageFile(runtimeContext, normalizedPath, fileName, imageMediaType);
        }
        int off = offset != null ? offset : 0;
        int lim = limit != null ? limit : 0;
        ReadResult r = abstractFilesystem.read(runtimeContext, normalizedPath, off, lim);
        if (!r.isSuccess()) {
            return filesystemError(r.error(), normalizedPath);
        }
        String content = r.fileData() != null ? r.fileData().content() : "";
        return paginateText(content, start, size, normalizedPath, false);
    }

    @Tool(
            name = "write_file",
            evictable = false,
            description =
                    "Create a new file with the given full content (parent directories are"
                            + " created). Fails if the path already exists — read_file the"
                            + " existing file and use edit_file to change it instead of"
                            + " overwriting.")
    public ToolResultBlock writeFile(
            RuntimeContext runtimeContext,
            @ToolParam(name = "path", description = "Target file path") String path,
            @ToolParam(name = "content", description = "File content to write") String content) {
        String normalizedPath = norm(path, runtimeContext);
        ToolResultBlock placeholderError =
                OmittedArgGuard.rejectIfPlaceholder(
                        content,
                        truncateArgsConfig,
                        "write_file",
                        "content",
                        normalizedPath,
                        "Read the file from workspace, reissue with the complete unabbreviated"
                                + " content, or write it in smaller chunks.");
        if (placeholderError != null) {
            return placeholderError;
        }
        WriteResult r = abstractFilesystem.write(runtimeContext, normalizedPath, content);
        if (r.isSuccess()) {
            return ToolResultBlock.success("Written to " + r.path());
        }
        return ToolResultBlock.error(r.error())
                .withMetadata(
                        ToolErrorMetadata.of(
                                r.isAlreadyExists()
                                        ? ToolErrorKind.CONFLICT
                                        : classifyFilesystemError(r.error(), normalizedPath),
                                normalizedPath));
    }

    @Tool(
            name = "edit_file",
            evictable = false,
            description =
                    "Replace an exact text string in an existing file after line-ending"
                            + " normalization; whitespace and indentation within lines must match."
                            + " There is no fuzzy matching. If the string is not"
                            + " found, read_file the region again and copy the exact text (with"
                            + " surrounding context) instead of guessing variants; if it appears"
                            + " more than once, add surrounding context to make it unique or set"
                            + " replace_all=true.")
    public ToolResultBlock editFile(
            RuntimeContext runtimeContext,
            @ToolParam(name = "path", description = "File to edit") String path,
            @ToolParam(
                            name = "old_string",
                            description =
                                    "Text to find. Must match exactly once unless replace_all is"
                                            + " true; otherwise the edit fails.")
                    String oldString,
            @ToolParam(name = "new_string", description = "Replacement text") String newString,
            @ToolParam(
                            name = "replace_all",
                            description = "Replace all occurrences (default: false)",
                            required = false)
                    Boolean replaceAll) {
        boolean shouldReplaceAll = Boolean.TRUE.equals(replaceAll);
        String normalizedPath = norm(path, runtimeContext);
        ToolResultBlock placeholderError =
                OmittedArgGuard.rejectIfPlaceholder(
                        newString,
                        truncateArgsConfig,
                        "edit_file",
                        "new_string",
                        normalizedPath,
                        "Read the file from workspace, reissue with the complete unabbreviated"
                                + " content, or apply edits in smaller chunks.");
        if (placeholderError != null) {
            return placeholderError;
        }
        EditResult r =
                abstractFilesystem.edit(
                        runtimeContext, normalizedPath, oldString, newString, shouldReplaceAll);
        return r.isSuccess()
                ? ToolResultBlock.success(
                        "Edited " + r.path() + " (" + r.occurrences() + " replacement(s))")
                : filesystemError(r.error(), normalizedPath);
    }

    @Tool(
            name = "grep_files",
            readOnly = true,
            description =
                    "Search file contents for literal text, not a regular expression. Returns"
                            + " path:line:text matches, at most 100 by default. Use glob_files for"
                            + " file path/name patterns and read_file on a matched file for"
                            + " surrounding context.")
    public ToolResultBlock grepFiles(
            RuntimeContext runtimeContext,
            @ToolParam(name = "pattern", description = "Literal text pattern to search for")
                    String pattern,
            @ToolParam(name = "path", description = "Directory or file to search", required = false)
                    String path,
            @ToolParam(
                            name = "glob",
                            description =
                                    "Optional file glob filter matched against the file name only"
                                            + " (e.g., *.java). Path-based patterns such as"
                                            + " **/*.java are not supported here; the search"
                                            + " already recurses into subdirectories.",
                            required = false)
                    String glob,
            @ToolParam(
                            name = "limit",
                            description =
                                    "Maximum matches to return (default/recommended: 100; hard"
                                            + " maximum: 1000)",
                            required = false)
                    Integer limit) {
        int effectiveLimit = effectiveLimit(limit, DEFAULT_GREP_LIMIT);
        if (effectiveLimit < 1) {
            return ToolResultBlock.error("limit must be greater than 0")
                    .withMetadata(ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT));
        }
        String normalizedPath = norm(path, runtimeContext);
        GrepResult r = abstractFilesystem.grep(runtimeContext, pattern, normalizedPath, glob);
        if (!r.isSuccess()) {
            return filesystemError(
                    r.error(),
                    normalizedPath == null || normalizedPath.isBlank() ? "." : normalizedPath);
        }
        List<GrepMatch> matches = r.matches();
        if (matches == null || matches.isEmpty()) {
            return ToolResultBlock.success("No matches found");
        }
        return ToolResultBlock.success(
                boundedListing(
                        matches.stream().map(m -> m.path() + ":" + m.line() + ":" + m.text()),
                        matches.size(),
                        effectiveLimit,
                        "matches"));
    }

    /** Search using the default result limit. */
    public ToolResultBlock grepFiles(
            RuntimeContext runtimeContext, String pattern, String path, String glob) {
        return grepFiles(runtimeContext, pattern, path, glob, null);
    }

    @Tool(
            name = "glob_files",
            readOnly = true,
            description =
                    "Find files by name using a glob pattern (e.g., **/*.java). Use this to locate"
                            + " files by path/name; use grep_files instead to search file"
                            + " contents. Returns at most 200 files by default to keep tool"
                            + " output bounded.")
    public ToolResultBlock globFiles(
            RuntimeContext runtimeContext,
            @ToolParam(name = "pattern", description = "Glob pattern (e.g., **/*.java)")
                    String pattern,
            @ToolParam(
                            name = "path",
                            description = "Base directory to search from",
                            required = false)
                    String path,
            @ToolParam(
                            name = "limit",
                            description =
                                    "Maximum files to return (default/recommended: 200; hard"
                                            + " maximum: 1000)",
                            required = false)
                    Integer limit) {
        int effectiveLimit = effectiveLimit(limit, DEFAULT_GLOB_LIMIT);
        if (effectiveLimit < 1) {
            return ToolResultBlock.error("limit must be greater than 0")
                    .withMetadata(ToolErrorMetadata.of(ToolErrorKind.INVALID_ARGUMENT));
        }
        String normalizedPath = norm(path, runtimeContext);
        GlobResult r = abstractFilesystem.glob(runtimeContext, pattern, normalizedPath);
        if (!r.isSuccess()) {
            return filesystemError(
                    r.error(),
                    normalizedPath == null || normalizedPath.isBlank() ? "." : normalizedPath);
        }
        List<FileInfo> files = r.matches();
        if (files == null || files.isEmpty()) {
            return ToolResultBlock.success("No matching files found");
        }
        return ToolResultBlock.success(
                boundedListing(
                        files.stream()
                                .map(
                                        f ->
                                                f.path()
                                                        + (f.isDirectory()
                                                                ? "/"
                                                                : " (" + f.size() + " bytes)")),
                        files.size(),
                        effectiveLimit,
                        "files"));
    }

    /** Search using the default result limit. */
    public ToolResultBlock globFiles(RuntimeContext runtimeContext, String pattern, String path) {
        return globFiles(runtimeContext, pattern, path, null);
    }

    private static int effectiveLimit(Integer requestedLimit, int defaultLimit) {
        if (requestedLimit == null) {
            return defaultLimit;
        }
        return Math.min(requestedLimit, MAX_SEARCH_LIMIT);
    }

    @Tool(
            name = "list_files",
            readOnly = true,
            description = "List files and directories at the given path.")
    public ToolResultBlock listFiles(
            RuntimeContext runtimeContext,
            @ToolParam(name = "path", description = "Directory path to list") String path) {
        String normalizedPath = norm(path, runtimeContext);
        LsResult r = abstractFilesystem.ls(runtimeContext, normalizedPath);
        if (!r.isSuccess()) {
            return filesystemError(r.error(), normalizedPath);
        }
        List<FileInfo> infos = r.entries();
        if (infos == null || infos.isEmpty()) {
            return ToolResultBlock.success("Empty directory: " + path);
        }
        return ToolResultBlock.success(
                boundedListing(
                        infos.stream()
                                .map(
                                        f ->
                                                (f.isDirectory() ? "[DIR]  " : "[FILE] ")
                                                        + f.path()
                                                        + (f.isDirectory()
                                                                ? ""
                                                                : " (" + f.size() + " bytes)")),
                        infos.size(),
                        MAX_LISTING_ENTRIES,
                        "entries"));
    }
}
