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
package io.agentscope.core.tool.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ModernMcpSchemaConverterTest {

    @Test
    void convertsToolWithoutDroppingMetadata() {
        var annotations =
                new io.modelcontextprotocol.modern.McpSchema.ToolAnnotations(
                        "Echo", true, false, true, false);
        var icon =
                new io.modelcontextprotocol.modern.McpSchema.Icon(
                        "https://example.com/icon.svg", "image/svg+xml", List.of("any"), "light");
        var tool =
                io.modelcontextprotocol.modern.McpSchema.Tool.builder(
                                "echo", Map.of("type", "object"))
                        .title("Echo")
                        .description("Echo input")
                        .outputSchema(Map.of("type", "object"))
                        .annotations(annotations)
                        .icons(List.of(icon))
                        .meta(Map.of("key", "value"))
                        .build();

        McpSchema.Tool converted = ModernMcpSchemaConverter.toLegacy(tool);

        assertEquals("echo", converted.name());
        assertEquals("Echo", converted.title());
        assertEquals("Echo input", converted.description());
        assertEquals(Map.of("type", "object"), converted.inputSchema());
        assertEquals(Map.of("type", "object"), converted.outputSchema());
        assertTrue(converted.annotations().readOnlyHint());
        assertFalse(converted.annotations().destructiveHint());
        assertNull(converted.annotations().returnDirect());
        assertEquals("value", converted.meta().get("key"));
        assertEquals("https://example.com/icon.svg", converted.icons().get(0).src());
        assertEquals("light", converted.icons().get(0).theme());
    }

    @Test
    void convertsEverySupportedResultContentType() {
        var annotations =
                new io.modelcontextprotocol.modern.McpSchema.Annotations(
                        List.of(io.modelcontextprotocol.modern.McpSchema.Role.USER),
                        0.5,
                        "2026-12-02T00:00:00Z");
        var textResource =
                new io.modelcontextprotocol.modern.McpSchema.TextResourceContents(
                        "file:///text.txt", "text/plain", "resource text", Map.of("r", "t"));
        var result =
                io.modelcontextprotocol.modern.McpSchema.CallToolResult.builder()
                        .content(
                                List.of(
                                        new io.modelcontextprotocol.modern.McpSchema.TextContent(
                                                annotations, "text", Map.of("c", "text")),
                                        new io.modelcontextprotocol.modern.McpSchema.ImageContent(
                                                null, "aW1hZ2U=", "image/png", null),
                                        new io.modelcontextprotocol.modern.McpSchema.AudioContent(
                                                null, "YXVkaW8=", "audio/wav", null),
                                        new io.modelcontextprotocol.modern.McpSchema.ResourceLink(
                                                "resource",
                                                "Resource",
                                                "file:///resource.txt",
                                                "description",
                                                "text/plain",
                                                12L,
                                                annotations,
                                                Map.of("c", "link")),
                                        new io.modelcontextprotocol.modern.McpSchema
                                                .EmbeddedResource(null, textResource, null)))
                        .structuredContent(Map.of("ok", true))
                        .isError(false)
                        .meta(Map.of("trace", "trace-1"))
                        .build();

        McpSchema.CallToolResult converted = ModernMcpSchemaConverter.toLegacy(result);

        assertEquals(5, converted.content().size());
        McpSchema.TextContent text =
                assertInstanceOf(McpSchema.TextContent.class, converted.content().get(0));
        assertEquals("text", text.text());
        assertEquals(McpSchema.Role.USER, text.annotations().audience().get(0));
        assertEquals("2026-12-02T00:00:00Z", text.annotations().lastModified());
        assertInstanceOf(McpSchema.ImageContent.class, converted.content().get(1));
        assertInstanceOf(McpSchema.AudioContent.class, converted.content().get(2));
        McpSchema.ResourceLink link =
                assertInstanceOf(McpSchema.ResourceLink.class, converted.content().get(3));
        assertEquals("file:///resource.txt", link.uri());
        assertEquals("Resource", link.title());
        assertEquals(12L, link.size());
        McpSchema.EmbeddedResource embedded =
                assertInstanceOf(McpSchema.EmbeddedResource.class, converted.content().get(4));
        assertEquals(
                "resource text", ((McpSchema.TextResourceContents) embedded.resource()).text());
        assertEquals(Map.of("ok", true), converted.structuredContent());
        assertEquals("trace-1", converted.meta().get("trace"));
        assertFalse(converted.isError());
    }

    @Test
    void adaptsLegacyFormElicitationHandlers() {
        var modernRequest =
                new io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest(
                        "Confirm", Map.of("type", "object"), Map.of("key", "value"));

        McpSchema.ElicitFormRequest legacyRequest =
                ModernMcpSchemaConverter.toLegacy(modernRequest);
        var modernResult =
                ModernMcpSchemaConverter.toModern(
                        new McpSchema.ElicitResult(
                                McpSchema.ElicitResult.Action.ACCEPT, Map.of("approved", true)));

        assertEquals("Confirm", legacyRequest.message());
        assertEquals(Map.of("type", "object"), legacyRequest.requestedSchema());
        assertEquals("value", legacyRequest.meta().get("key"));
        assertEquals(
                io.modelcontextprotocol.modern.McpSchema.ElicitResult.Action.ACCEPT,
                modernResult.action());
        assertEquals(Map.of("approved", true), modernResult.content());
    }
}
