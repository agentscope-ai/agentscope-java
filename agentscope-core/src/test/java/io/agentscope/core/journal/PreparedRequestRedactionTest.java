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
package io.agentscope.core.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

class PreparedRequestRedactionTest {

    private RuntimeContext context() {
        return RuntimeContext.builder().userId("u").sessionId("s").build();
    }

    private static class CaptureModel implements Model {
        List<List<Msg>> calls = new ArrayList<>();

        public String getModelName() {
            return "fake";
        }

        public Flux<ChatResponse> stream(
                List<Msg> msgs, List<ToolSchema> tools, GenerateOptions options) {
            calls.add(List.copyOf(msgs));
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("answer").build()))
                            .build());
        }
    }

    @Test
    void preparedRequestLogRedactsMediaButKeepsTextAndModelReceivesRealPayload() {
        var store = new InMemoryThreadJournalStore();
        var model = new CaptureModel();
        var agent =
                ReActAgent.builder().name("media").model(model).threadJournalStore(store).build();
        String base64 = "data:image/png;base64,SECRETBASE64PAYLOAD";
        String signedUrl = "https://cdn.example.test/img.png?token=SECRETTOKEN";
        agent.call(
                        List.of(
                                new UserMessage(
                                        TextBlock.builder().text("hello").build(),
                                        ImageBlock.builder()
                                                .source(
                                                        Base64Source.builder()
                                                                .mediaType("image/png")
                                                                .data(base64)
                                                                .build())
                                                .build(),
                                        ImageBlock.builder()
                                                .source(new URLSource(signedUrl, "image/png"))
                                                .build())),
                        context())
                .block(Duration.ofSeconds(10));

        // The model still receives the real media bytes and URL.
        Msg sent = model.calls.get(0).get(model.calls.get(0).size() - 1);
        List<ImageBlock> images = sent.getContentBlocks(ImageBlock.class);
        assertEquals(2, images.size());
        assertTrue(
                images.stream()
                        .anyMatch(
                                image ->
                                        image.getSource() instanceof Base64Source source
                                                && base64.equals(source.getData())));
        assertTrue(
                images.stream()
                        .anyMatch(
                                image ->
                                        image.getSource() instanceof URLSource source
                                                && signedUrl.equals(source.getUrl())));

        var events =
                store.open(new ThreadKey("u", "media", "s", "main"), context()).readAfter(0, 1000);
        var prepared =
                events.stream()
                        .filter(e -> e.type().equals("request/prepared"))
                        .findFirst()
                        .orElseThrow();
        String payload = prepared.payloadJson();
        assertFalse(payload.contains("SECRETBASE64PAYLOAD"), payload);
        assertFalse(payload.contains("SECRETTOKEN"), payload);
        assertTrue(payload.contains("hello"));
        assertTrue(payload.contains("redacted"));
        // Block types survive the projection so the logged request still shows two images.
        assertTrue(payload.contains("image"));
    }

    @Test
    void preparedRequestLogRedactsMediaNestedInToolResults() {
        var store = new InMemoryThreadJournalStore();
        ThreadJournal log = store.open(new ThreadKey("u", "tool", "s", "main"), context());
        var recorder = new InvocationRecorder(log, "turn-1");
        String base64 = "SECRETTOOLRESULTBASE64";
        Msg toolMessage =
                Msg.builder()
                        .role(MsgRole.TOOL)
                        .content(
                                ToolResultBlock.builder()
                                        .id("call-1")
                                        .name("screenshot")
                                        .output(
                                                List.of(
                                                        TextBlock.builder().text("ok").build(),
                                                        ImageBlock.builder()
                                                                .source(
                                                                        Base64Source.builder()
                                                                                .mediaType(
                                                                                        "image/png")
                                                                                .data(base64)
                                                                                .build())
                                                                .build()))
                                        .build())
                        .build();
        Model model =
                new Model() {
                    public String getModelName() {
                        return "fake";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return Flux.empty();
                    }
                };

        recorder.prepareModel(
                        new ModelCallInput(List.of(toolMessage), List.of(), null, model),
                        "call-1",
                        "REASONING",
                        AgentState.builder().sessionId("s").context(List.of()).build())
                .block(Duration.ofSeconds(5));

        var events = log.readAfter(0, 100);
        var prepared =
                events.stream()
                        .filter(e -> e.type().equals("request/prepared"))
                        .findFirst()
                        .orElseThrow();
        assertFalse(prepared.payloadJson().contains(base64), prepared.payloadJson());
        assertTrue(prepared.payloadJson().contains("redacted"));
        assertTrue(prepared.payloadJson().contains("ok"));
    }
}
