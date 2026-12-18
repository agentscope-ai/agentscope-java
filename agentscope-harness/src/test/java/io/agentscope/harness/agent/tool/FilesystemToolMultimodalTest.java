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

import static io.agentscope.harness.agent.tool.ToolResultAssertions.assertErrorKind;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolErrorKind;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.ReadResult;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Multimodal image/PDF reading and input-type gating for {@link FilesystemTool}. */
class FilesystemToolMultimodalTest {

    private static final RuntimeContext RT = RuntimeContext.empty();

    private static final byte[] PNG_BYTES =
            Base64.getDecoder()
                    .decode(
                            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY"
                                + "42YAAAAASUVORK5CYII=");

    @TempDir Path workspace;

    private LocalFilesystem filesystem;

    @BeforeEach
    void setUp() {
        filesystem = new LocalFilesystem(workspace);
    }

    private FilesystemTool tool(List<String> modelInputTypes) {
        return new FilesystemTool(
                filesystem, null, FilesystemTool.DEFAULT_MAX_READ_CHARS, null, modelInputTypes);
    }

    private static String textOf(ToolResultBlock result) {
        return result.getOutput().stream()
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast)
                .map(TextBlock::getText)
                .collect(Collectors.joining());
    }

    private static Path writeBytes(Path root, String name, byte[] bytes) throws IOException {
        Path path = root.resolve(name);
        Files.write(path, bytes);
        return path;
    }

    private static Path writePdf(Path root, String name, int pageCount, List<String> pageTexts)
            throws IOException {
        Path path = root.resolve(name);
        try (PDDocument document = new PDDocument()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (int i = 0; i < pageCount; i++) {
                PDPage page = new PDPage();
                document.addPage(page);
                String text = i < pageTexts.size() ? pageTexts.get(i) : "Page " + (i + 1) + " body";
                try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                    content.beginText();
                    content.setFont(font, 12);
                    content.newLineAtOffset(72, 700);
                    content.showText(text);
                    content.endText();
                }
            }
            document.save(path.toFile());
        }
        return path;
    }

    private static String extractPdfText(byte[] bytes) throws IOException {
        try (PDDocument document = Loader.loadPDF(bytes)) {
            return new PDFTextStripper().getText(document);
        }
    }

    // ── Images ───────────────────────────────────────────────────

    @Test
    void imageReturnsDataBlockWithBase64Source() throws Exception {
        Path image = writeBytes(workspace, "pixel.png", PNG_BYTES);

        ToolResultBlock result = tool(null).readFile(RT, image.toString(), null, null);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals(1, result.getOutput().size());
        DataBlock block = assertInstanceOf(DataBlock.class, result.getOutput().get(0));
        assertEquals("pixel.png", block.getName());
        Base64Source source = assertInstanceOf(Base64Source.class, block.getSource());
        assertEquals("image/png", source.getMediaType());
        assertEquals(Base64.getEncoder().encodeToString(PNG_BYTES), source.getData());
    }

    @Test
    void imageExtensionMappingCoversDefaultTypes() throws Exception {
        Map<String, String> expected =
                Map.of(
                        "a.jpg", "image/jpeg",
                        "a.jpeg", "image/jpeg",
                        "a.gif", "image/gif",
                        "a.webp", "image/webp");
        FilesystemTool tool = tool(null);
        for (Map.Entry<String, String> entry : expected.entrySet()) {
            Path image = writeBytes(workspace, entry.getKey(), PNG_BYTES);

            ToolResultBlock result = tool.readFile(RT, image.toString(), null, null);

            assertEquals(ToolResultState.SUCCESS, result.getState(), entry.getKey());
            DataBlock block = assertInstanceOf(DataBlock.class, result.getOutput().get(0));
            Base64Source source = assertInstanceOf(Base64Source.class, block.getSource());
            assertEquals(entry.getValue(), source.getMediaType(), entry.getKey());
        }
    }

    @Test
    void imageTypeRejectedWhenModelDoesNotAcceptIt() throws Exception {
        Path image = writeBytes(workspace, "bitmap.bmp", PNG_BYTES);

        ToolResultBlock result = tool(null).readFile(RT, image.toString(), null, null);

        assertEquals(ToolResultState.ERROR, result.getState());
        String text = textOf(result);
        assertTrue(text.contains("Unsupported image type image/bmp"), text);
        assertTrue(text.contains("image/gif, image/jpeg, image/png, image/webp"), text);
        assertErrorKind(result, ToolErrorKind.INVALID_ARGUMENT, image.toString());
    }

    @Test
    void imageGlobInputTypeAllowsConfiguredImageTypes() throws Exception {
        Path image = writeBytes(workspace, "bitmap.bmp", PNG_BYTES);

        ToolResultBlock result =
                tool(List.of("image/*")).readFile(RT, image.toString(), null, null);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        DataBlock block = assertInstanceOf(DataBlock.class, result.getOutput().get(0));
        Base64Source source = assertInstanceOf(Base64Source.class, block.getSource());
        assertEquals("image/bmp", source.getMediaType());
    }

    @Test
    void emptyModelInputTypesRejectsImages() throws Exception {
        Path image = writeBytes(workspace, "pixel.png", PNG_BYTES);

        ToolResultBlock result = tool(List.of()).readFile(RT, image.toString(), null, null);

        assertEquals(ToolResultState.ERROR, result.getState());
        assertTrue(textOf(result).contains("image reading is disabled"), textOf(result));
    }

    @Test
    void missingUnsupportedImageReturnsNotFound() {
        Path missing = workspace.resolve("missing.bmp");

        ToolResultBlock result = tool(null).readFile(RT, missing.toString(), null, null);

        assertEquals(ToolResultState.ERROR, result.getState());
        assertErrorKind(result, ToolErrorKind.NOT_FOUND, missing.toString());
    }

    @Test
    void tiffExtensionIsTreatedAsBinaryAndReadableWhenAllowed() throws Exception {
        byte[] tiffBytes = new byte[] {0x49, 0x49, 0x2A, 0x00, 0x08, 0x00};
        Path image = writeBytes(workspace, "scan.tiff", tiffBytes);

        ToolResultBlock result =
                tool(List.of("image/tiff")).readFile(RT, image.toString(), null, null);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        DataBlock block = assertInstanceOf(DataBlock.class, result.getOutput().get(0));
        Base64Source source = assertInstanceOf(Base64Source.class, block.getSource());
        assertEquals("image/tiff", source.getMediaType());
        assertEquals(Base64.getEncoder().encodeToString(tiffBytes), source.getData());
    }

    @Test
    void missingImageReturnsNotFound() {
        ToolResultBlock result =
                tool(null).readFile(RT, workspace.resolve("missing.png").toString(), null, null);

        assertEquals(ToolResultState.ERROR, result.getState());
        assertErrorKind(
                result, ToolErrorKind.NOT_FOUND, workspace.resolve("missing.png").toString());
    }

    // ── PDF text fallback ────────────────────────────────────────

    @Test
    void pdfFallsBackToTextPerPageByDefault() throws Exception {
        Path pdf =
                writePdf(
                        workspace,
                        "doc.pdf",
                        3,
                        List.of("Alpha content", "Beta content", "Gamma content"));

        ToolResultBlock result = tool(null).readFile(RT, pdf.toString(), null, null);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals(1, result.getOutput().size());
        assertInstanceOf(TextBlock.class, result.getOutput().get(0));
        String text = textOf(result);
        assertTrue(text.contains("--- Page 1/3 ---\nAlpha content"), text);
        assertTrue(text.contains("--- Page 2/3 ---\nBeta content"), text);
        assertTrue(text.contains("--- Page 3/3 ---\nGamma content"), text);
    }

    @Test
    void pdfPagesRangeSelectsRequestedPages() throws Exception {
        Path pdf =
                writePdf(workspace, "doc.pdf", 5, List.of("One", "Two", "Three", "Four", "Five"));

        ToolResultBlock result =
                tool(null).readFile(RT, pdf.toString(), null, null, null, null, "2-3");

        assertEquals(ToolResultState.SUCCESS, result.getState());
        String text = textOf(result);
        assertTrue(text.contains("--- Page 2/5 ---\nTwo"), text);
        assertTrue(text.contains("--- Page 3/5 ---\nThree"), text);
        assertFalse(text.contains("--- Page 1/5 ---"), text);
        assertFalse(text.contains("--- Page 4/5 ---"), text);
    }

    @Test
    void pdfSinglePageSelection() throws Exception {
        Path pdf =
                writePdf(workspace, "doc.pdf", 5, List.of("One", "Two", "Three", "Four", "Five"));

        ToolResultBlock result =
                tool(null).readFile(RT, pdf.toString(), null, null, null, null, "4");

        assertEquals(ToolResultState.SUCCESS, result.getState());
        String text = textOf(result);
        assertTrue(text.contains("--- Page 4/5 ---\nFour"), text);
        assertFalse(text.contains("--- Page 3/5 ---"), text);
    }

    @Test
    void pdfOverTenPagesRequiresPagesParameter() throws Exception {
        Path pdf = writePdf(workspace, "large.pdf", 11, List.of());

        ToolResultBlock result = tool(null).readFile(RT, pdf.toString(), null, null);

        assertEquals(ToolResultState.ERROR, result.getState());
        String text = textOf(result);
        assertTrue(text.contains("PDF has 11 pages, more than 10"), text);
        assertTrue(text.contains("pages parameter"), text);
        assertErrorKind(result, ToolErrorKind.INVALID_ARGUMENT, pdf.toString());

        ToolResultBlock ranged =
                tool(null).readFile(RT, pdf.toString(), null, null, null, null, "1-5");
        assertEquals(ToolResultState.SUCCESS, ranged.getState());
        assertTrue(textOf(ranged).contains("--- Page 5/11 ---"), textOf(ranged));
    }

    @Test
    void pdfRangeIsCappedAtTwentyPagesPerRead() throws Exception {
        Path pdf = writePdf(workspace, "huge.pdf", 25, List.of());

        ToolResultBlock tooMany =
                tool(null).readFile(RT, pdf.toString(), null, null, null, null, "1-21");
        assertEquals(ToolResultState.ERROR, tooMany.getState());
        assertTrue(textOf(tooMany).contains("at most 20 pages"), textOf(tooMany));

        ToolResultBlock twenty =
                tool(null).readFile(RT, pdf.toString(), null, null, null, null, "1-20");
        assertEquals(ToolResultState.SUCCESS, twenty.getState());
        String text = textOf(twenty);
        assertTrue(text.contains("--- Page 1/25 ---"), text);
        assertTrue(text.contains("--- Page 20/25 ---"), text);
    }

    @Test
    void pdfRangeEndIsClampedToTotalPages() throws Exception {
        Path pdf = writePdf(workspace, "doc.pdf", 12, List.of());

        ToolResultBlock result =
                tool(null).readFile(RT, pdf.toString(), null, null, null, null, "10-20");

        assertEquals(ToolResultState.SUCCESS, result.getState());
        String text = textOf(result);
        assertTrue(text.contains("--- Page 10/12 ---"), text);
        assertTrue(text.contains("--- Page 12/12 ---"), text);
    }

    @Test
    void pdfInvalidPagesAreRejected() throws Exception {
        Path pdf = writePdf(workspace, "doc.pdf", 12, List.of());

        for (String pages : List.of("abc", "0", "3-1", "13", "1-2-3")) {
            ToolResultBlock result =
                    tool(null).readFile(RT, pdf.toString(), null, null, null, null, pages);
            assertEquals(ToolResultState.ERROR, result.getState(), pages);
            assertTrue(textOf(result).contains("Invalid pages"), pages + " -> " + textOf(result));
            assertErrorKind(result, ToolErrorKind.INVALID_ARGUMENT, pdf.toString());
        }
    }

    @Test
    void malformedPdfReturnsError() throws Exception {
        Path pdf = writeBytes(workspace, "broken.pdf", "not a pdf".getBytes());

        ToolResultBlock result = tool(null).readFile(RT, pdf.toString(), null, null);

        assertEquals(ToolResultState.ERROR, result.getState());
        assertTrue(textOf(result).contains("Failed to read PDF"), textOf(result));
        assertErrorKind(result, ToolErrorKind.IO_ERROR, pdf.toString());
    }

    @Test
    void pdfTextFallbackRespectsCharPagination() throws Exception {
        Path pdf = writePdf(workspace, "long.pdf", 1, List.of("A".repeat(200)));

        ToolResultBlock result = tool(null).readFile(RT, pdf.toString(), null, null, 0, 50);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        String text = textOf(result);
        int marker = text.indexOf("\n[Output truncated.");
        assertTrue(marker > 0, text);
        String page = text.substring(0, marker);
        assertEquals(50, page.codePointCount(0, page.length()));
        assertTrue(text.contains("char_offset=50"), text);
        assertTrue(text.contains("same path and pages"), text);

        ToolResultBlock next = tool(null).readFile(RT, pdf.toString(), null, null, 50, 50);
        assertEquals(ToolResultState.SUCCESS, next.getState());
        String nextText = textOf(next);
        int nextMarker = nextText.indexOf("\n[Output truncated.");
        String nextPage = nextMarker >= 0 ? nextText.substring(0, nextMarker) : nextText;
        assertEquals(50, nextPage.codePointCount(0, nextPage.length()));
        assertTrue(nextPage.chars().allMatch(ch -> ch == 'A'), nextPage);
    }

    @Test
    void sandboxStyleMissingFileErrorIsClassifiedAsNotFound() {
        AbstractFilesystem mockFilesystem = mock(AbstractFilesystem.class);
        when(mockFilesystem.read(RT, "missing.txt", 0, 0))
                .thenReturn(ReadResult.fail("File 'missing.txt': file_not_found"));

        ToolResultBlock result =
                new FilesystemTool(mockFilesystem).readFile(RT, "missing.txt", null, null);

        assertEquals(ToolResultState.ERROR, result.getState());
        assertErrorKind(result, ToolErrorKind.NOT_FOUND, "missing.txt");
    }

    @Test
    void missingPdfReturnsNotFound() {
        ToolResultBlock result =
                tool(null).readFile(RT, workspace.resolve("missing.pdf").toString(), null, null);

        assertEquals(ToolResultState.ERROR, result.getState());
        assertErrorKind(
                result, ToolErrorKind.NOT_FOUND, workspace.resolve("missing.pdf").toString());
    }

    // ── Native PDF documents ─────────────────────────────────────

    @Test
    void nativePdfReturnsDocumentBlockTrimmedToRequestedPages() throws Exception {
        Path pdf =
                writePdf(
                        workspace,
                        "native.pdf",
                        2,
                        List.of("First native page", "Second native page"));

        ToolResultBlock result =
                tool(List.of("application/pdf"))
                        .readFile(RT, pdf.toString(), null, null, null, null, "2");

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals(1, result.getOutput().size());
        DocumentBlock block = assertInstanceOf(DocumentBlock.class, result.getOutput().get(0));
        assertEquals("native.pdf", block.getName());
        assertEquals("application/pdf", block.getMimeType());
        Base64Source source = assertInstanceOf(Base64Source.class, block.getSource());
        assertEquals("application/pdf", source.getMediaType());
        byte[] decoded = Base64.getDecoder().decode(source.getData());
        assertEquals(decoded.length, block.getSizeBytes());

        try (PDDocument document = Loader.loadPDF(decoded)) {
            assertEquals(1, document.getNumberOfPages());
        }
        assertTrue(extractPdfText(decoded).contains("Second native page"));
    }

    @Test
    void nativePdfPageSelectionPreservesInheritedImageResources() throws Exception {
        Path pdf = workspace.resolve("inherited.pdf");
        int red = 0xff3333;
        try (PDDocument source = new PDDocument()) {
            source.addPage(new PDPage());
            PDPage page = new PDPage();
            source.addPage(page);
            BufferedImage pixel = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
            pixel.setRGB(0, 0, red);
            try (PDPageContentStream content = new PDPageContentStream(source, page)) {
                content.drawImage(LosslessFactory.createFromImage(source, pixel), 72, 72, 24, 24);
            }
            source.getPages().getCOSObject().setItem(COSName.RESOURCES, page.getResources());
            page.getCOSObject().removeItem(COSName.RESOURCES);
            source.save(pdf.toFile());
        }
        try (PDDocument source = Loader.loadPDF(pdf.toFile())) {
            assertEquals(red, renderedPixel(source, 1));
        }

        ToolResultBlock result =
                tool(List.of("application/pdf"))
                        .readFile(RT, pdf.toString(), null, null, null, null, "2");

        DocumentBlock selected = assertInstanceOf(DocumentBlock.class, result.getOutput().get(0));
        Base64Source source = assertInstanceOf(Base64Source.class, selected.getSource());
        try (PDDocument trimmed = Loader.loadPDF(Base64.getDecoder().decode(source.getData()))) {
            assertEquals(1, trimmed.getNumberOfPages());
            assertEquals(red, renderedPixel(trimmed, 0));
        }
    }

    private static int renderedPixel(PDDocument document, int page) throws IOException {
        BufferedImage rendered = new PDFRenderer(document).renderImage(page);
        return rendered.getRGB(80, rendered.getHeight() - 80) & 0xffffff;
    }

    @Test
    void nativePdfWithoutPagesReturnsWholeDocument() throws Exception {
        Path pdf =
                writePdf(
                        workspace,
                        "native.pdf",
                        2,
                        List.of("First native page", "Second native page"));

        ToolResultBlock result =
                tool(List.of("application/pdf")).readFile(RT, pdf.toString(), null, null);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        DocumentBlock block = assertInstanceOf(DocumentBlock.class, result.getOutput().get(0));
        Base64Source source = assertInstanceOf(Base64Source.class, block.getSource());
        byte[] decoded = Base64.getDecoder().decode(source.getData());
        try (PDDocument document = Loader.loadPDF(decoded)) {
            assertEquals(2, document.getNumberOfPages());
        }
    }

    @Test
    void nativePdfStillRequiresPagesOverTenPages() throws Exception {
        Path pdf = writePdf(workspace, "native-large.pdf", 11, List.of());

        ToolResultBlock result =
                tool(List.of("application/pdf")).readFile(RT, pdf.toString(), null, null);

        assertEquals(ToolResultState.ERROR, result.getState());
        assertTrue(textOf(result).contains("more than 10"), textOf(result));
    }

    // ── Input-type gating and description ────────────────────────

    @Test
    void modelInputTypesGetterReturnsDeclarationWithoutTransportFiltering() {
        FilesystemTool tool =
                new FilesystemTool(
                        filesystem,
                        null,
                        FilesystemTool.DEFAULT_MAX_READ_CHARS,
                        null,
                        List.of("image/*", "application/pdf"),
                        mock(Model.class),
                        null);
        assertEquals(List.of("image/*", "application/pdf"), tool.getModelInputTypes());
        assertFalse(tool.readFileDescription().contains("read images ("));
        assertEquals(FilesystemTool.DEFAULT_MODEL_INPUT_TYPES, tool(null).getModelInputTypes());
    }

    @Test
    void readFileDescriptionGatesImagesAndPdfPresentation() {
        String defaultDescription = tool(null).readFileDescription();
        assertTrue(
                defaultDescription.contains(
                        "read images (image/gif, image/jpeg, image/png, image/webp)"),
                defaultDescription);
        assertTrue(defaultDescription.contains("Text is extracted per page"), defaultDescription);
        assertFalse(
                defaultDescription.contains("presented to you as a document"), defaultDescription);

        String nativePdfDescription = tool(List.of("application/pdf")).readFileDescription();
        assertFalse(nativePdfDescription.contains("read images ("), nativePdfDescription);
        assertTrue(
                nativePdfDescription.contains("presented to you as a document"),
                nativePdfDescription);

        String globDescription = tool(List.of("image/*")).readFileDescription();
        assertTrue(globDescription.contains("read images (image/bmp,"), globDescription);
        assertTrue(globDescription.contains("image/tiff"), globDescription);

        String noMediaDescription = tool(List.of()).readFileDescription();
        assertFalse(noMediaDescription.contains("read images ("), noMediaDescription);
        assertTrue(noMediaDescription.contains("Text is extracted per page"), noMediaDescription);
    }

    @Test
    void toolkitRegistrationUsesGatedDescriptionAndPagesSchema() {
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tool(List.of("image/png", "application/pdf")));

        AgentTool read = toolkit.getTool("read_file");
        String description = read.getDescription();
        assertTrue(description.contains("read images (image/png)"), description);
        assertFalse(description.contains("image/jpeg"), description);
        assertTrue(description.contains("presented to you as a document"), description);

        @SuppressWarnings("unchecked")
        Map<String, Object> properties =
                (Map<String, Object>) read.getParameters().get("properties");
        assertTrue(properties.containsKey("pages"));
        @SuppressWarnings("unchecked")
        List<String> required = (List<String>) read.getParameters().get("required");
        assertFalse(required.contains("pages"));
    }

    @Test
    void toolkitInvocationBindsPagesParameter() throws Exception {
        Path pdf =
                writePdf(workspace, "doc.pdf", 5, List.of("One", "Two", "Three", "Four", "Five"));
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(tool(null));
        ToolUseBlock use =
                ToolUseBlock.builder()
                        .id("read-pages")
                        .name("read_file")
                        .input(Map.of("path", pdf.toString(), "pages", "3"))
                        .build();

        ToolResultBlock result = toolkit.callTools(List.of(use), null, null, RT).block().get(0);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertTrue(textOf(result).contains("--- Page 3/5 ---\nThree"), textOf(result));
    }

    @Test
    void textReadPaginationRemainsUnchanged() throws Exception {
        Path textFile = workspace.resolve("notes.txt");
        Files.writeString(textFile, "line0\nline1\nline2\nline3");

        ToolResultBlock result = tool(List.of()).readFile(RT, textFile.toString(), 1, 2);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals("line1\nline2", textOf(result));
    }

    @Test
    void dotfileWithImageLikeNameIsReadAsText() throws Exception {
        Path dotfile = workspace.resolve(".png");
        Files.writeString(dotfile, "hidden text");

        ToolResultBlock result = tool(null).readFile(RT, dotfile.toString(), null, null);

        assertEquals(ToolResultState.SUCCESS, result.getState());
        assertEquals("hidden text", textOf(result));
    }
}
