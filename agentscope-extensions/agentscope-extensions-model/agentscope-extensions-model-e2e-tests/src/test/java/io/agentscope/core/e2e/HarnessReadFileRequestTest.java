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
package io.agentscope.core.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.tool.ToolResultMessageBuilder;
import io.agentscope.extensions.model.anthropic.AnthropicChatModel;
import io.agentscope.extensions.model.gemini.GeminiChatModel;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.model.openaiofficial.OpenAIResponsesChatModel;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HarnessReadFileRequestTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String PDF_TEXT = "Harness PDF content";
    private static final String PNG =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";

    @TempDir Path workspace;

    @BeforeEach
    void createFiles() throws Exception {
        Files.write(workspace.resolve("pixel.png"), Base64.getDecoder().decode(PNG));
        try (PDDocument pdf = new PDDocument()) {
            PDPage page = new PDPage();
            pdf.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(pdf, page)) {
                stream.beginText();
                stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                stream.newLineAtOffset(72, 700);
                stream.showText(PDF_TEXT);
                stream.endText();
            }
            pdf.save(workspace.resolve("doc.pdf").toFile());
        }
    }

    @Test
    void anthropicReceivesNativePdfToolResult() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            Model model =
                    AnthropicChatModel.builder()
                            .apiKey("test-key")
                            .modelName("claude-sonnet-4")
                            .baseUrl(server.url("/").toString())
                            .stream(false)
                            .build();
            JsonNode request =
                    sendReadResult(
                            server,
                            model,
                            "doc.pdf",
                            """
                            {"id":"msg_test","type":"message","role":"assistant",
                             "model":"claude-sonnet-4","content":[{"type":"text","text":"done"}],
                             "stop_reason":"end_turn","usage":{"input_tokens":1,"output_tokens":1}}
                            """);
            JsonNode result = request.at("/messages/2/content/0");
            assertEquals("tool_result", result.path("type").asText(), request.toString());
            assertEquals("read-call", result.path("tool_use_id").asText());
            assertEquals("document", result.at("/content/0/type").asText());
            assertEquals("application/pdf", result.at("/content/0/source/media_type").asText());
            assertEquals(
                    Base64.getEncoder()
                            .encodeToString(Files.readAllBytes(workspace.resolve("doc.pdf"))),
                    result.at("/content/0/source/data").asText());
        }
    }

    @Test
    void geminiReceivesExtractedPdfText() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            Model model =
                    GeminiChatModel.builder()
                            .apiKey("test-key")
                            .modelName("gemini-2.5-flash")
                            .baseUrl(server.url("/").toString())
                            .streamEnabled(false)
                            .build();
            JsonNode request =
                    sendReadResult(
                            server,
                            model,
                            "doc.pdf",
                            """
                            {"candidates":[{"content":{"role":"model","parts":[{"text":"done"}]},
                             "finishReason":"STOP"}]}
                            """);
            JsonNode result = request.at("/contents/2/parts/0/functionResponse");
            assertEquals("read_file", result.path("name").asText(), request.toString());
            assertEquals("--- Page 1/1 ---\n" + PDF_TEXT, result.at("/response/output").asText());
        }
    }

    @Test
    void chatReceivesExtractedPdfTextAndClearImageError() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            Model model =
                    OpenAIChatModel.builder()
                            .apiKey("test-key")
                            .modelName("gpt-4o")
                            .baseUrl(server.url("/").toString())
                            .stream(false)
                            .build();
            String response =
                    """
                    {"id":"chatcmpl_test","object":"chat.completion","model":"gpt-4o",
                     "choices":[{"index":0,"message":{"role":"assistant","content":"done"},
                     "finish_reason":"stop"}]}
                    """;
            JsonNode request = sendReadResult(server, model, "doc.pdf", response);
            JsonNode result = request.at("/messages/2");
            assertEquals("tool", result.path("role").asText(), request.toString());
            assertEquals("read-call", result.path("tool_call_id").asText());
            assertEquals("--- Page 1/1 ---\n" + PDF_TEXT, result.path("content").asText());

            JsonNode imageError =
                    sendReadResult(server, model, "pixel.png", response).at("/messages/2/content");
            assertTrue(
                    imageError.asText().contains("cannot deliver images in tool results"),
                    imageError.toString());
        }
    }

    @Test
    void responsesSendsNativeImagesButUsesPdfText() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            Model model =
                    OpenAIResponsesChatModel.builder()
                            .apiKey("test-key")
                            .modelName("gpt-4o")
                            .baseUrl(server.url("/v1").toString())
                            .stream(false)
                            .build();
            String response =
                    """
                    {"id":"resp_test","object":"response","created_at":0,"model":"gpt-4o",
                     "status":"completed","output":[{"id":"msg_test","type":"message",
                     "role":"assistant","status":"completed","content":[{"type":"output_text",
                     "text":"done","annotations":[]}]}]}
                    """;
            JsonNode image = sendReadResult(server, model, "pixel.png", response).at("/input/2");
            assertEquals("function_call_output", image.path("type").asText(), image.toString());
            assertEquals("read-call", image.path("call_id").asText());
            assertEquals("input_image", image.at("/output/0/type").asText());
            assertEquals("data:image/png;base64," + PNG, image.at("/output/0/image_url").asText());

            JsonNode pdf = sendReadResult(server, model, "doc.pdf", response).at("/input/2");
            assertEquals("function_call_output", pdf.path("type").asText());
            assertEquals("--- Page 1/1 ---\n" + PDF_TEXT, pdf.path("output").asText());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"gpt-4o", "wire-model"})
    void responsesAgentLoopUsesNativeImageOnlyForTheDeclaredWireModel(String wireModel)
            throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            Model model =
                    OpenAIResponsesChatModel.builder()
                            .apiKey("test-key")
                            .modelName("gpt-4o")
                            .baseUrl(server.url("/v1").toString())
                            .stream(false)
                            .build();
            server.enqueue(
                    jsonResponse(
                            """
                            {"id":"resp_call","object":"response","created_at":0,"model":"%s",
                             "status":"completed","output":[{"id":"fc_test","type":"function_call",
                             "call_id":"read-call","name":"read_file","status":"completed",
                             "arguments":"{\\"path\\":\\"pixel.png\\"}"}]}
                            """
                                    .formatted(wireModel)));
            server.enqueue(
                    jsonResponse(
                            """
                            {"id":"resp_done","object":"response","created_at":0,"model":"%s",
                             "status":"completed","output":[{"id":"msg_test","type":"message",
                             "role":"assistant","status":"completed","content":[{"type":"output_text",
                             "text":"done","annotations":[]}]}]}
                            """
                                    .formatted(wireModel)));
            try (HarnessAgent agent =
                    HarnessAgent.builder()
                            .model(model)
                            .generateOptions(GenerateOptions.builder().modelName(wireModel).build())
                            .workspace(workspace)
                            .abstractFilesystem(new LocalFilesystem(workspace))
                            .stateStore(new InMemoryAgentStateStore())
                            .modelInputTypes(List.of("image/png"))
                            .build()) {
                RuntimeContext ctx =
                        RuntimeContext.builder().sessionId("wire-" + wireModel).build();
                assertEquals(
                        "done", agent.call("Read pixel.png", ctx).block(TIMEOUT).getTextContent());
            }
            JsonNode first = takeRequest(server);
            JsonNode second = takeRequest(server);
            assertEquals(wireModel, first.path("model").asText());
            assertEquals(wireModel, second.path("model").asText());
            JsonNode schema = findByField(first.path("tools"), "name", "read_file");
            JsonNode result =
                    findByField(
                                    second.path("input"),
                                    "call_id",
                                    "read-call",
                                    "function_call_output")
                            .path("output");
            if ("gpt-4o".equals(wireModel)) {
                assertTrue(schema.path("description").asText().contains("read images (image/png)"));
                assertEquals("input_image", result.at("/0/type").asText(), result.toString());
            } else {
                assertTrue(
                        result.asText().contains("cannot deliver images in tool results"),
                        result.toString());
                assertTrue(!schema.path("description").asText().contains("read images ("));
            }
        }
    }

    private static JsonNode findByField(
            JsonNode items, String field, String value, String... types) {
        for (JsonNode item : items) {
            if (value.equals(item.path(field).asText())
                    && (types.length == 0 || types[0].equals(item.path("type").asText()))) {
                return item;
            }
        }
        throw new AssertionError("Missing " + field + "=" + value + " in " + items);
    }

    private static MockResponse jsonResponse(String body) {
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(body);
    }

    private static JsonNode takeRequest(MockWebServer server) throws Exception {
        RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
        assertNotNull(request);
        return new ObjectMapper().readTree(request.getBody().readUtf8());
    }

    private JsonNode sendReadResult(
            MockWebServer server, Model model, String path, String stubResponse) throws Exception {
        server.enqueue(
                new MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setBody(stubResponse));
        RuntimeContext context = RuntimeContext.empty();
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .model(model)
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .modelInputTypes(List.of("image/*", "application/pdf"))
                        .build()) {
            ToolUseBlock call =
                    ToolUseBlock.builder()
                            .id("read-call")
                            .name("read_file")
                            .input(Map.of("path", path))
                            .build();
            ToolResultBlock result =
                    agent.getToolkit()
                            .callTools(List.of(call), null, null, context)
                            .block(TIMEOUT)
                            .get(0);
            List<Msg> history =
                    List.of(
                            Msg.builder().role(MsgRole.USER).textContent("Read the file").build(),
                            Msg.builder().role(MsgRole.ASSISTANT).content(call).build(),
                            ToolResultMessageBuilder.buildToolResultMsg(result, call, "agent"));
            assertTrue(!model.stream(history, null, null).collectList().block(TIMEOUT).isEmpty());
            RecordedRequest request = server.takeRequest(1, TimeUnit.SECONDS);
            assertNotNull(request);
            return new ObjectMapper().readTree(request.getBody().readUtf8());
        }
    }
}
