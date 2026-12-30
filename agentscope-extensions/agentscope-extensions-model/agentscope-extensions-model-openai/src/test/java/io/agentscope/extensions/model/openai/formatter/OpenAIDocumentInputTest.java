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
package io.agentscope.extensions.model.openai.formatter;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DocumentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekFormatter;
import io.agentscope.extensions.model.openai.dto.OpenAIRequest;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@Tag("unit")
class OpenAIDocumentInputTest {

    private static final byte[] PDF =
            "%PDF-1.4\n%\u00ff\u00fe\n%%EOF\n".getBytes(StandardCharsets.ISO_8859_1);
    private static final String ENCODED = Base64.getEncoder().encodeToString(PDF);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final OpenAIChatFormatter formatter = new OpenAIChatFormatter();

    @Test
    void base64PdfIsSentAsAFile() throws IOException {
        Msg msg =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(inline("application/pdf", ENCODED))
                        .build();
        OpenAIRequest request =
                OpenAIRequest.builder()
                        .model("test")
                        .messages(formatter.format(List.of(msg)))
                        .build();
        JsonNode parts =
                JSON.readTree(JsonUtils.getJsonCodec().toJson(request)).at("/messages/0/content");
        assertEquals(1, parts.size());
        assertPdf(parts.get(0), "report.pdf");
    }

    @Test
    void localPdfUsesBasenameAndPreservesTextOrder(@TempDir Path dir) throws IOException {
        Path path = Files.write(dir.resolve("local report.pdf"), PDF);
        JsonNode parts =
                userContent(
                        TextBlock.builder().text("Before").build(),
                        DocumentBlock.builder()
                                .source(new URLSource(path.toUri().toString()))
                                .build(),
                        TextBlock.builder().text("After").build());
        assertEquals(3, parts.size());
        assertEquals("Before", parts.get(0).path("text").asText());
        assertPdf(parts.get(1), "local report.pdf");
        assertEquals("After", parts.get(2).path("text").asText());
    }

    @Test
    void localPathInfersPdfMimeTypeWithoutConfiguration(@TempDir Path dir) throws IOException {
        Path path = Files.write(dir.resolve("local report.PDF"), PDF);
        DocumentBlock pdf = DocumentBlock.builder().source(new URLSource(path.toString())).build();
        assertPdf(userContent(pdf).get(0), "local report.PDF");
    }

    @Test
    void explicitPdfHintsSupportExtensionlessFiles(@TempDir Path dir) throws IOException {
        Path path = Files.write(dir.resolve("upload"), PDF);
        DocumentBlock named =
                DocumentBlock.builder()
                        .source(new URLSource(path.toString()))
                        .mimeType("application/pdf")
                        .name("folder/report.pdf")
                        .build();
        assertPdf(userContent(documentAt(path.toUri().toString())).get(0), "upload.pdf");
        assertPdf(userContent(named).get(0), "report.pdf");
    }

    @Test
    void missingEmptyAndUnsupportedLocalFilesKeepReferences(@TempDir Path dir) throws IOException {
        Path path = Files.write(dir.resolve("local.pdf"), PDF);
        var unsupported =
                DocumentBlock.builder()
                        .source(new URLSource(path.toString(), "text/plain"))
                        .build();
        assertReference(userContent(unsupported).get(0));
        assertReference(userContent(documentAt(dir.resolve("missing.pdf").toString())).get(0));
        assertReference(
                userContent(documentAt(Files.createFile(dir.resolve("empty.pdf")).toString()))
                        .get(0));
        assertReference(userContent(documentAt(dir.toString())).get(0));
    }

    @Test
    void aPdfHintAloneCannotSendAnUnrelatedLocalFile(@TempDir Path dir) throws IOException {
        Path path = Files.writeString(dir.resolve("notes"), "local notes");
        assertReference(userContent(documentAt(path.toString())).get(0));
    }

    @Test
    void remoteOrMalformedLocationsStayReferences() {
        assertReference(userContent(documentAt("https://example.invalid/report.pdf")).get(0));
        assertReference(userContent(documentAt("file://host/report.pdf")).get(0));
        assertReference(userContent(documentAt("file:///%xx.pdf")).get(0));
        assertReference(userContent(documentAt("//host/share/report.pdf")).get(0));
    }

    @Test
    void localPdfStaysAReferenceOnNonBlockingThreads(@TempDir Path dir) throws IOException {
        Path path = Files.write(dir.resolve("local.pdf"), PDF);
        DocumentBlock pdf = documentAt(path.toUri().toString());
        JsonNode parts =
                Mono.fromCallable(() -> userContent(pdf))
                        .subscribeOn(Schedulers.parallel())
                        .block(Duration.ofSeconds(5));
        assertReference(parts.get(0));
    }

    @Test
    void unnamedInlinePdfUsesDefaultFilename() {
        DocumentBlock pdf =
                DocumentBlock.builder()
                        .source(new Base64Source("Application/PDF", ENCODED))
                        .build();
        assertPdf(userContent(pdf).get(0), "document.pdf");
    }

    @Test
    void unsupportedOrInvalidInputsKeepTextReferences() {
        assertReference(userContent(inline("text/plain", ENCODED)).get(0));
        assertReference(userContent(inline("application/pdf", "invalid!")).get(0));
        assertReference(userContent(inline("application/pdf", "")).get(0));
        DocumentBlock conflict =
                DocumentBlock.builder()
                        .mimeType("text/plain")
                        .source(new Base64Source("application/pdf", ENCODED))
                        .build();
        assertReference(userContent(conflict).get(0));
    }

    @Test
    void oversizedLocalPdfKeepsTextReference(@TempDir Path dir) throws IOException {
        Path path = dir.resolve("large.pdf");
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "rw")) {
            file.write(PDF);
            file.setLength(50_000_000L);
        }
        assertReference(userContent(documentAt(path.toUri().toString())).get(0));
    }

    @Test
    void fileLimitSpansUserTurns(@TempDir Path dir) throws IOException {
        Path path = dir.resolve("second.pdf");
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "rw")) {
            file.write(PDF);
            // Individually allowed, but one byte too large after the first message.
            file.setLength(50_000_000L - PDF.length + 1);
        }
        Msg first =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(inline("application/pdf", ENCODED))
                        .build();
        Msg second =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(documentAt(path.toUri().toString()))
                        .build();
        var result = formatter.format(List.of(first, second));
        assertPdf(JSON.valueToTree(result.get(0).getContent()).get(0), "report.pdf");
        assertReference(JSON.valueToTree(result.get(1).getContent()).get(0));
    }

    @Test
    void plainTextRemainsAString() {
        JsonNode content = userContent(TextBlock.builder().text("Hello").build());
        assertTrue(content.isTextual());
        assertEquals("Hello", content.textValue());
    }

    @Test
    void deepSeekKeepsDocumentReferences(@TempDir Path dir) throws IOException {
        Path path = Files.write(dir.resolve("local.pdf"), PDF);
        var msg =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(inline("application/pdf", ENCODED), documentAt(path.toString()))
                        .build();
        var messages = new DeepSeekFormatter().format(List.of(msg));
        JsonNode parts = JSON.valueToTree(messages.get(0).getContent());
        assertEquals(2, parts.size());
        assertReference(parts.get(0));
        assertReference(parts.get(1));
    }

    @Test
    void mixedToolResultsKeepPdfReferences() {
        var image =
                ImageBlock.builder()
                        .source(new URLSource("https://example.invalid/image.png"))
                        .build();
        var result =
                ToolResultBlock.of(
                        "call-1", "report", List.of(image, inline("application/pdf", ENCODED)));
        var msg = Msg.builder().role(MsgRole.TOOL).content(result).build();
        JsonNode parts = JSON.valueToTree(formatter.format(List.of(msg)).get(0).getContent());
        assertEquals(2, parts.size());
        assertReference(parts.get(1));
    }

    private JsonNode userContent(ContentBlock... blocks) {
        Msg msg = Msg.builder().role(MsgRole.USER).content(blocks).build();
        return JSON.valueToTree(formatter.format(List.of(msg)).get(0).getContent());
    }

    private static DocumentBlock inline(String mimeType, String data) {
        return DocumentBlock.builder()
                .name("report.pdf")
                .source(new Base64Source(mimeType, data))
                .build();
    }

    private static DocumentBlock documentAt(String url) {
        return DocumentBlock.builder().source(new URLSource(url, "application/pdf")).build();
    }

    private static void assertPdf(JsonNode part, String filename) {
        assertEquals("file", part.path("type").asText());
        assertEquals(filename, part.at("/file/filename").asText());
        String data = part.at("/file/file_data").asText();
        String prefix = "data:application/pdf;base64,";
        assertTrue(data.startsWith(prefix));
        assertArrayEquals(PDF, Base64.getDecoder().decode(data.substring(prefix.length())));
    }

    private static void assertReference(JsonNode part) {
        assertEquals("text", part.path("type").asText());
        assertTrue(part.path("text").asText().startsWith("[document: "));
        assertFalse(part.has("file"));
        assertFalse(part.toString().contains(ENCODED));
    }
}
