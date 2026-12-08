/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.chat.completions.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Unit tests for {@link ChatMessage}.
 */
@DisplayName("ChatMessage Tests")
class ChatMessageTest {

    @Nested
    @DisplayName("Constructor Tests")
    class ConstructorTests {

        @Test
        @DisplayName("Should create message with default constructor")
        void shouldCreateMessageWithDefaultConstructor() {
            ChatMessage message = new ChatMessage();

            assertNull(message.getRole());
            assertNull(message.getContent());
            assertNull(message.getToolCalls());
            assertNull(message.getToolCallId());
            assertNull(message.getName());
        }

        @Test
        @DisplayName("Should create message with role and content")
        void shouldCreateMessageWithRoleAndContent() {
            ChatMessage message = new ChatMessage("user", "Hello world");

            assertEquals("user", message.getRole());
            assertEquals("Hello world", message.getContent());
            assertNull(message.getToolCalls());
            assertNull(message.getToolCallId());
        }
    }

    @Nested
    @DisplayName("JSON Deserialization")
    class JsonDeserializationTests {

        private final ObjectMapper mapper = new ObjectMapper();

        @Test
        @DisplayName("Should keep string content unchanged")
        void shouldKeepStringContent() throws Exception {
            ChatMessage message =
                    mapper.readValue(
                            "{\"role\": \"user\", \"content\": \"Hello\"}", ChatMessage.class);

            assertEquals("Hello", message.getContent());
            assertNull(message.getContentParts());
        }

        @Test
        @DisplayName("Should accept OpenAI content part array")
        void shouldAcceptContentPartArray() throws Exception {
            ChatMessage message =
                    mapper.readValue(
                            """
                            {"role": "user", "content": [
                              {"type": "text", "text": "first"},
                              {"type": "image_url", "image_url": {
                                "url": "https://example.com/cat.png", "detail": "low"}},
                              {"type": "image_url", "image_url": {
                                "url": "data:image/png;base64,iVBORw0KGgo="}},
                              {"type": "text", "text": "second"}
                            ]}
                            """,
                            ChatMessage.class);

            assertEquals("first\nsecond", message.getContent());
            assertEquals(
                    List.of(
                            new ChatContentPart.Text("first"),
                            new ChatContentPart.RemoteImage("https://example.com/cat.png"),
                            new ChatContentPart.InlineImage("image/png", "iVBORw0KGgo="),
                            new ChatContentPart.Text("second")),
                    message.getContentParts());
        }

        @Test
        @DisplayName("Should drop content parts when content is set as a string")
        void shouldDropContentPartsWhenContentIsSet() throws Exception {
            ChatMessage message =
                    mapper.readValue(
                            "{\"role\": \"user\", \"content\": [{\"type\": \"text\", \"text\":"
                                    + " \"first\"}]}",
                            ChatMessage.class);

            message.setContent("replaced");

            assertEquals("replaced", message.getContent());
            assertNull(message.getContentParts());
        }

        @Test
        @DisplayName("Should not expose content parts as a JSON property")
        void shouldNotSerializeContentParts() throws Exception {
            ChatMessage message =
                    mapper.readValue(
                            "{\"role\": \"user\", \"content\": [{\"type\": \"text\", \"text\":"
                                    + " \"first\"}]}",
                            ChatMessage.class);

            assertEquals(
                    "{\"role\":\"user\",\"content\":\"first\"}",
                    mapper.writeValueAsString(message));
        }

        static Stream<Arguments> unsupportedContents() {
            return Stream.of(
                    Arguments.of(
                            "[{\"type\": \"input_audio\", \"input_audio\": {\"data\": \"AAAA\","
                                    + " \"format\": \"wav\"}}]",
                            "Unsupported content part type 'input_audio'"),
                    Arguments.of("[{\"type\": \"text\"}]", "requires a string 'text' field"),
                    Arguments.of(
                            "[{\"type\": \"image_url\", \"image_url\":"
                                    + " \"https://example.com/cat.png\"}]",
                            "requires an 'image_url' object"),
                    Arguments.of(
                            "[{\"type\": \"image_url\", \"image_url\": {\"url\": \"/etc/hosts\"}}]",
                            "must be an http(s) URL or a base64 data URL"),
                    Arguments.of(
                            "[{\"type\": \"image_url\", \"image_url\": {\"url\":"
                                    + " \"file:///etc/hosts\"}}]",
                            "must be an http(s) URL or a base64 data URL"),
                    Arguments.of(
                            "[{\"type\": \"image_url\", \"image_url\": {\"url\":"
                                    + " \"data:image/svg+xml,%3Csvg%3E\"}}]",
                            "must be an http(s) URL or a base64 data URL"),
                    Arguments.of("[\"hello\"]", "content part must be a JSON object"),
                    Arguments.of("42", "content must be a string or an array"));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("unsupportedContents")
        @DisplayName("Should reject unsupported content")
        void shouldRejectUnsupportedContent(String content, String expectedMessage) {
            String json = "{\"role\": \"user\", \"content\": " + content + "}";

            JsonMappingException e =
                    assertThrows(
                            JsonMappingException.class,
                            () -> mapper.readValue(json, ChatMessage.class));

            IllegalArgumentException cause =
                    assertInstanceOf(IllegalArgumentException.class, e.getCause());
            assertTrue(
                    cause.getMessage().contains(expectedMessage),
                    () -> "Unexpected message: " + cause.getMessage());
        }
    }

    @Nested
    @DisplayName("Static Factory Methods")
    class StaticFactoryMethods {

        @Test
        @DisplayName("Should create assistant message with tool calls")
        void shouldCreateAssistantMessageWithToolCalls() {
            ToolCall toolCall = new ToolCall("call-1", "get_weather", "{\"city\":\"Beijing\"}");
            ChatMessage message =
                    ChatMessage.assistantWithToolCalls("Checking weather", List.of(toolCall));

            assertEquals("assistant", message.getRole());
            assertEquals("Checking weather", message.getContent());
            assertNotNull(message.getToolCalls());
            assertEquals(1, message.getToolCalls().size());
            assertEquals("call-1", message.getToolCalls().get(0).getId());
        }

        @Test
        @DisplayName("Should create assistant message with null content and tool calls")
        void shouldCreateAssistantMessageWithNullContentAndToolCalls() {
            ToolCall toolCall = new ToolCall("call-1", "calculate", "{}");
            ChatMessage message = ChatMessage.assistantWithToolCalls(null, List.of(toolCall));

            assertEquals("assistant", message.getRole());
            assertNull(message.getContent());
            assertNotNull(message.getToolCalls());
        }

        @Test
        @DisplayName("Should create tool result message")
        void shouldCreateToolResultMessage() {
            ChatMessage message = ChatMessage.toolResult("call-123", "get_weather", "25°C sunny");

            assertEquals("tool", message.getRole());
            assertEquals("25°C sunny", message.getContent());
            assertEquals("call-123", message.getToolCallId());
            assertEquals("get_weather", message.getName());
        }
    }

    @Nested
    @DisplayName("Setter Tests")
    class SetterTests {

        @Test
        @DisplayName("Should set and get all properties")
        void shouldSetAndGetAllProperties() {
            ChatMessage message = new ChatMessage();

            message.setRole("assistant");
            message.setContent("Hello");
            message.setToolCalls(List.of(new ToolCall("id-1", "func", "{}")));
            message.setToolCallId("call-id");
            message.setName("tool-name");

            assertEquals("assistant", message.getRole());
            assertEquals("Hello", message.getContent());
            assertNotNull(message.getToolCalls());
            assertEquals(1, message.getToolCalls().size());
            assertEquals("call-id", message.getToolCallId());
            assertEquals("tool-name", message.getName());
        }
    }

    @Nested
    @DisplayName("Role Variations")
    class RoleVariations {

        @Test
        @DisplayName("Should handle user role")
        void shouldHandleUserRole() {
            ChatMessage message = new ChatMessage("user", "What is the weather?");
            assertEquals("user", message.getRole());
        }

        @Test
        @DisplayName("Should handle system role")
        void shouldHandleSystemRole() {
            ChatMessage message = new ChatMessage("system", "You are a helpful assistant.");
            assertEquals("system", message.getRole());
        }

        @Test
        @DisplayName("Should handle assistant role")
        void shouldHandleAssistantRole() {
            ChatMessage message = new ChatMessage("assistant", "I can help with that.");
            assertEquals("assistant", message.getRole());
        }

        @Test
        @DisplayName("Should handle tool role")
        void shouldHandleToolRole() {
            ChatMessage message = ChatMessage.toolResult("call-1", "my_tool", "Result");
            assertEquals("tool", message.getRole());
        }
    }
}
