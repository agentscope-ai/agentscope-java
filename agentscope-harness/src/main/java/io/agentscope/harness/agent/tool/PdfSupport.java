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

import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolErrorMetadata;
import io.agentscope.core.message.ToolResultBlock;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;

/**
 * PDF inspection, page-range selection, and text extraction for {@code read_file}.
 *
 * <p>Kept in a separate class so PDFBox remains an optional runtime dependency of
 * {@code agentscope-harness}: callers without PDFBox on the classpath receive a clear error
 * instead of failing to load {@link FilesystemTool}.
 */
final class PdfSupport {

    static final int MAX_PAGES_WITHOUT_RANGE = 10;
    static final int MAX_PAGES_PER_READ = 20;

    private static final Pattern PAGE_RANGE_PATTERN =
            Pattern.compile("\\s*(\\d+)\\s*(?:-\\s*(\\d+)\\s*)?");

    private PdfSupport() {}

    /**
     * Result of reading a PDF: either extracted page text, selected document bytes, or an error
     * result.
     */
    record PdfReadResult(String text, byte[] documentBytes, ToolResultBlock error) {

        static PdfReadResult text(String text) {
            return new PdfReadResult(text, null, null);
        }

        static PdfReadResult document(byte[] bytes) {
            return new PdfReadResult(null, bytes, null);
        }

        static PdfReadResult error(ToolResultBlock error) {
            return new PdfReadResult(null, null, error);
        }
    }

    /**
     * Reads a PDF from raw bytes. When {@code nativePdf} is true, returns the selected pages as
     * PDF bytes for a {@code DocumentBlock}; otherwise extracts their text.
     *
     * @param bytes raw PDF file bytes
     * @param normalizedPath path used in error metadata
     * @param pages optional page range ({@code "3"} or {@code "1-5"}), required for PDFs over 10
     *     pages
     * @param nativePdf whether the runtime can deliver a native PDF tool result
     * @return extracted text, selected document bytes, or an error result
     */
    static PdfReadResult readPdf(
            byte[] bytes, String normalizedPath, String pages, boolean nativePdf) {
        PDDocument document = null;
        try {
            document = Loader.loadPDF(bytes);
            int totalPages = document.getNumberOfPages();
            if (totalPages <= 0) {
                return PdfReadResult.error(
                        error("PDF has no pages.", normalizedPath, ToolErrorKind.IO_ERROR));
            }

            int first;
            int last;
            if (pages == null) {
                if (totalPages > MAX_PAGES_WITHOUT_RANGE) {
                    return PdfReadResult.error(
                            error(
                                    "PDF has "
                                            + totalPages
                                            + " pages, more than "
                                            + MAX_PAGES_WITHOUT_RANGE
                                            + ". You must provide the pages parameter (e.g."
                                            + " \"1-5\") to read specific pages, max "
                                            + MAX_PAGES_PER_READ
                                            + " pages per request.",
                                    normalizedPath,
                                    ToolErrorKind.INVALID_ARGUMENT));
                }
                first = 1;
                last = totalPages;
            } else {
                Matcher matcher = PAGE_RANGE_PATTERN.matcher(pages);
                if (!matcher.matches()) {
                    return PdfReadResult.error(
                            error(
                                    invalidPagesMessage(pages),
                                    normalizedPath,
                                    ToolErrorKind.INVALID_ARGUMENT));
                }
                try {
                    first = Integer.parseInt(matcher.group(1));
                    last = matcher.group(2) != null ? Integer.parseInt(matcher.group(2)) : first;
                } catch (NumberFormatException e) {
                    return PdfReadResult.error(
                            error(
                                    invalidPagesMessage(pages),
                                    normalizedPath,
                                    ToolErrorKind.INVALID_ARGUMENT));
                }
                if (first < 1 || first > last || first > totalPages) {
                    return PdfReadResult.error(
                            error(
                                    "Invalid pages '"
                                            + pages
                                            + "'. PDF has "
                                            + totalPages
                                            + " page(s).",
                                    normalizedPath,
                                    ToolErrorKind.INVALID_ARGUMENT));
                }
                last = Math.min(last, totalPages);
                if (last - first + 1 > MAX_PAGES_PER_READ) {
                    return PdfReadResult.error(
                            error(
                                    "Requested "
                                            + (last - first + 1)
                                            + " pages, at most "
                                            + MAX_PAGES_PER_READ
                                            + " pages can be read per request.",
                                    normalizedPath,
                                    ToolErrorKind.INVALID_ARGUMENT));
                }
            }

            if (!nativePdf) {
                return PdfReadResult.text(extractText(document, first, last, totalPages));
            }
            return PdfReadResult.document(selectPages(document, bytes, first, last, totalPages));
        } catch (Exception e) {
            return PdfReadResult.error(
                    error(
                            "Failed to read PDF '" + normalizedPath + "': " + e.getMessage(),
                            normalizedPath,
                            ToolErrorKind.IO_ERROR));
        } finally {
            if (document != null) {
                try {
                    document.close();
                } catch (IOException ignored) {
                    // Best-effort close; the read result is already determined.
                }
            }
        }
    }

    private static String extractText(PDDocument document, int first, int last, int totalPages)
            throws IOException {
        PDFTextStripper stripper = new PDFTextStripper();
        StringBuilder text = new StringBuilder();
        for (int page = first; page <= last; page++) {
            if (text.length() > 0) {
                text.append("\n\n");
            }
            stripper.setStartPage(page);
            stripper.setEndPage(page);
            String pageText = stripper.getText(document);
            text.append("--- Page ").append(page).append('/').append(totalPages).append(" ---\n");
            if (pageText != null) {
                text.append(pageText.stripTrailing());
            }
        }
        return text.toString();
    }

    private static byte[] selectPages(
            PDDocument document, byte[] originalBytes, int first, int last, int totalPages)
            throws IOException {
        if (first == 1 && last == totalPages) {
            return originalBytes;
        }
        try (PDDocument trimmed = new PDDocument()) {
            for (int page = first; page <= last; page++) {
                PDPage sourcePage = document.getPage(page - 1);
                PDPage importedPage = trimmed.importPage(sourcePage);
                // The selected page can no longer inherit resources from its original page tree.
                importedPage.setResources(sourcePage.getResources());
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            trimmed.save(output);
            return output.toByteArray();
        }
    }

    private static String invalidPagesMessage(String pages) {
        return "Invalid pages '"
                + pages
                + "'. Expected a page number or range like \"3\" or \"1-5\".";
    }

    private static ToolResultBlock error(
            String message, String normalizedPath, ToolErrorKind kind) {
        return ToolResultBlock.error(message)
                .withMetadata(ToolErrorMetadata.of(kind, normalizedPath));
    }
}
