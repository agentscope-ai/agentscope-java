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
package io.agentscope.spring.boot.agui.mvc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agui.AguiException;
import io.agentscope.core.agui.encoder.AguiEventEncoder;
import io.agentscope.core.agui.event.AguiEvent;
import io.agentscope.core.agui.model.AguiMessage;
import io.agentscope.core.agui.model.RunAgentInput;
import io.agentscope.core.agui.processor.AguiRequestProcessor;
import io.agentscope.core.agui.runtime.AguiRuntimeContextRequest;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotWritableException;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.publisher.Flux;

class AguiMvcControllerStreamingJsonTest {

    private static final AguiEventEncoder ENCODER = new AguiEventEncoder();

    @Test
    void streamedToolCallResultFramesMatchLegacySseBytes() throws Exception {
        List<AguiEvent> events =
                List.of(
                        new AguiEvent.RunStarted("thread-1", "run-1"),
                        new AguiEvent.ToolCallResult(
                                "thread-1",
                                "run-1",
                                "call-1",
                                "中文 🚀 \"quoted\"\nline " + "内容".repeat(40_000),
                                "tool",
                                null),
                        new AguiEvent.RunFinished("thread-1", "run-1"));

        byte[] legacy = render(events, false);
        byte[] streamed = render(events, true);

        assertArrayEquals(legacy, streamed);
        assertArrayEquals(expectedFrames(events), streamed);
    }

    @Test
    void concatFramesStaySeparatedAcrossMultipleToolCallResults() throws Exception {
        List<AguiEvent> events =
                List.of(
                        new AguiEvent.ToolCallResult(
                                "thread-1", "run-1", "call-1", "first", "tool", null),
                        new AguiEvent.ToolCallResult(
                                "thread-1", "run-1", "call-2", "second", "tool", null));
        byte[] streamed = render(events, true);

        assertArrayEquals(expectedFrames(events), streamed);
        String text = new String(streamed, StandardCharsets.UTF_8);
        assertEquals(2, text.split("data:", -1).length - 1);
    }

    @Test
    void wrappedConverterFailureIsReportedAsEncodingFailure() throws Exception {
        AguiMvcController controller = controllerForSendEventTest();
        try {
            SseEmitter emitter = mock(SseEmitter.class);
            doThrow(
                            new IllegalStateException(
                                    "Failed to send", new HttpMessageNotWritableException("boom")))
                    .when(emitter)
                    .send(any(SseEmitter.SseEventBuilder.class));
            AguiEvent.ToolCallResult event =
                    new AguiEvent.ToolCallResult(
                            "thread-1", "run-1", "call-1", "payload", "tool", null);

            AguiException.EncodingException thrown =
                    assertThrows(
                            AguiException.EncodingException.class,
                            () -> invokeSendEvent(controller, emitter, event, true));
            assertTrue(causeChainContains(thrown, HttpMessageNotWritableException.class));
        } finally {
            shutdown(controller);
        }
    }

    @Test
    void plainSendFailuresRemainDisconnects() throws Exception {
        AguiMvcController controller = controllerForSendEventTest();
        try {
            AguiEvent event =
                    new AguiEvent.ToolCallResult(
                            "thread-1", "run-1", "call-1", "payload", "tool", null);
            SseEmitter completed = mock(SseEmitter.class);
            doThrow(new IllegalStateException("ResponseBodyEmitter has already completed"))
                    .when(completed)
                    .send(any(SseEmitter.SseEventBuilder.class));
            assertFalse((Boolean) invokeSendEvent(controller, completed, event, false));

            SseEmitter disconnected = mock(SseEmitter.class);
            doThrow(new IOException("client gone"))
                    .when(disconnected)
                    .send(any(SseEmitter.SseEventBuilder.class));
            assertFalse((Boolean) invokeSendEvent(controller, disconnected, event, true));
        } finally {
            shutdown(controller);
        }
    }

    private static AguiMvcController controllerForSendEventTest() {
        return AguiMvcController.builder()
                .requestProcessor(mock(AguiRequestProcessor.class))
                .streamToolCallResultJson(true)
                .build();
    }

    private static void shutdown(AguiMvcController controller) {
        ((ExecutorService) ReflectionTestUtils.getField(controller, "executorService"))
                .shutdownNow();
    }

    private static Object invokeSendEvent(
            AguiMvcController controller,
            SseEmitter emitter,
            AguiEvent event,
            boolean streamRawToolCallResultJson)
            throws Exception {
        Method method =
                AguiMvcController.class.getDeclaredMethod(
                        "sendEvent", SseEmitter.class, AguiEvent.class, boolean.class);
        method.setAccessible(true);
        try {
            return method.invoke(controller, emitter, event, streamRawToolCallResultJson);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw e;
        }
    }

    private static boolean causeChainContains(
            Throwable error, Class<? extends Throwable> expected) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (expected.isInstance(current)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] expectedFrames(List<AguiEvent> events) {
        StringBuilder expected = new StringBuilder();
        for (AguiEvent event : events) {
            expected.append("data:").append(ENCODER.encodeToJson(event)).append("\n\n");
        }
        return expected.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] render(List<AguiEvent> events, boolean streamToolCallResultJson)
            throws Exception {
        AguiRequestProcessor processor = mock(AguiRequestProcessor.class);
        when(processor.process(any(AguiRuntimeContextRequest.class)))
                .thenReturn(
                        new AguiRequestProcessor.ProcessResult(
                                mock(Agent.class),
                                Flux.fromIterable(events),
                                RuntimeContext.empty()));
        AguiMvcController controller =
                AguiMvcController.builder()
                        .requestProcessor(processor)
                        .streamToolCallResultJson(streamToolCallResultJson)
                        .build();
        MockMvc mockMvc =
                MockMvcBuilders.standaloneSetup(new RunEndpoint(controller))
                        .setMessageConverters(
                                new RawSseJsonHttpMessageConverter(),
                                new StringHttpMessageConverter(StandardCharsets.UTF_8))
                        .build();
        try {
            MvcResult pending =
                    mockMvc.perform(post("/run")).andExpect(request().asyncStarted()).andReturn();
            MvcResult completed =
                    mockMvc.perform(asyncDispatch(pending)).andExpect(status().isOk()).andReturn();
            return completed.getResponse().getContentAsByteArray();
        } finally {
            ((ExecutorService) ReflectionTestUtils.getField(controller, "executorService"))
                    .shutdownNow();
        }
    }

    @RestController
    private static final class RunEndpoint {

        private final AguiMvcController controller;

        private RunEndpoint(AguiMvcController controller) {
            this.controller = controller;
        }

        @PostMapping(value = "/run", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        SseEmitter run() {
            RunAgentInput input =
                    RunAgentInput.builder()
                            .threadId("thread-1")
                            .runId("run-1")
                            .messages(List.of(AguiMessage.userMessage("message-1", "hello")))
                            .build();
            return controller.handle(input, null);
        }
    }
}
