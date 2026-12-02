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

import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;

final class ModernMcpSchemaConverter {

    private ModernMcpSchemaConverter() {}

    static List<McpSchema.Tool> toLegacyTools(
            List<io.modelcontextprotocol.modern.McpSchema.Tool> tools) {
        return tools.stream().map(ModernMcpSchemaConverter::toLegacy).toList();
    }

    static McpSchema.Tool toLegacy(io.modelcontextprotocol.modern.McpSchema.Tool tool) {
        return McpSchema.Tool.builder()
                .name(tool.name())
                .title(tool.title())
                .description(tool.description())
                .inputSchema(tool.inputSchema())
                .outputSchema(tool.outputSchema())
                .annotations(toLegacy(tool.annotations()))
                .meta(tool.meta())
                .icons(toLegacyIcons(tool.icons()))
                .build();
    }

    static McpSchema.CallToolResult toLegacy(
            io.modelcontextprotocol.modern.McpSchema.CallToolResult result) {
        List<McpSchema.Content> content =
                result.content() == null
                        ? null
                        : result.content().stream()
                                .map(ModernMcpSchemaConverter::toLegacyContent)
                                .toList();
        return McpSchema.CallToolResult.builder()
                .content(content)
                .structuredContent(result.structuredContent())
                .isError(Boolean.TRUE.equals(result.isError()))
                .meta(result.meta())
                .build();
    }

    static McpSchema.ElicitFormRequest toLegacy(
            io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest request) {
        return new McpSchema.ElicitFormRequest(
                request.message(), request.requestedSchema(), request.meta());
    }

    static io.modelcontextprotocol.modern.McpSchema.ElicitResult toModern(
            McpSchema.ElicitResult result) {
        return new io.modelcontextprotocol.modern.McpSchema.ElicitResult(
                io.modelcontextprotocol.modern.McpSchema.ElicitResult.Action.valueOf(
                        result.action().name()),
                result.content());
    }

    private static McpSchema.Content toLegacyContent(
            io.modelcontextprotocol.modern.McpSchema.Content content) {
        if (content instanceof io.modelcontextprotocol.modern.McpSchema.TextContent text) {
            return new McpSchema.TextContent(
                    toLegacy(text.annotations()), text.text(), text.meta());
        }
        if (content instanceof io.modelcontextprotocol.modern.McpSchema.ImageContent image) {
            return new McpSchema.ImageContent(
                    toLegacy(image.annotations()), image.data(), image.mimeType(), image.meta());
        }
        if (content instanceof io.modelcontextprotocol.modern.McpSchema.AudioContent audio) {
            return new McpSchema.AudioContent(
                    toLegacy(audio.annotations()), audio.data(), audio.mimeType(), audio.meta());
        }
        if (content instanceof io.modelcontextprotocol.modern.McpSchema.ResourceLink link) {
            return new McpSchema.ResourceLink(
                    link.name(),
                    link.title(),
                    link.uri(),
                    link.description(),
                    link.mimeType(),
                    link.size(),
                    toLegacy(link.annotations()),
                    link.meta());
        }
        if (content
                instanceof
                io.modelcontextprotocol.modern.McpSchema.EmbeddedResource embeddedResource) {
            return new McpSchema.EmbeddedResource(
                    toLegacy(embeddedResource.annotations()),
                    toLegacyResource(embeddedResource.resource()),
                    embeddedResource.meta());
        }
        throw new IllegalArgumentException(
                "Unsupported modern MCP content type: " + content.getClass().getName());
    }

    private static McpSchema.ResourceContents toLegacyResource(
            io.modelcontextprotocol.modern.McpSchema.ResourceContents resource) {
        if (resource
                instanceof
                io.modelcontextprotocol.modern.McpSchema.TextResourceContents textResource) {
            return new McpSchema.TextResourceContents(
                    textResource.uri(),
                    textResource.mimeType(),
                    textResource.text(),
                    textResource.meta());
        }
        if (resource
                instanceof
                io.modelcontextprotocol.modern.McpSchema.BlobResourceContents blobResource) {
            return new McpSchema.BlobResourceContents(
                    blobResource.uri(),
                    blobResource.mimeType(),
                    blobResource.blob(),
                    blobResource.meta());
        }
        throw new IllegalArgumentException(
                "Unsupported modern MCP resource type: " + resource.getClass().getName());
    }

    private static McpSchema.ToolAnnotations toLegacy(
            io.modelcontextprotocol.modern.McpSchema.ToolAnnotations annotations) {
        if (annotations == null) {
            return null;
        }
        return new McpSchema.ToolAnnotations(
                annotations.title(),
                annotations.readOnlyHint(),
                annotations.destructiveHint(),
                annotations.idempotentHint(),
                annotations.openWorldHint(),
                null);
    }

    private static McpSchema.Annotations toLegacy(
            io.modelcontextprotocol.modern.McpSchema.Annotations annotations) {
        if (annotations == null) {
            return null;
        }
        List<McpSchema.Role> audience =
                annotations.audience() == null
                        ? null
                        : annotations.audience().stream()
                                .map(role -> McpSchema.Role.valueOf(role.name()))
                                .toList();
        return new McpSchema.Annotations(
                audience, annotations.priority(), annotations.lastModified());
    }

    private static List<McpSchema.Icon> toLegacyIcons(
            List<io.modelcontextprotocol.modern.McpSchema.Icon> icons) {
        if (icons == null) {
            return null;
        }
        return icons.stream()
                .map(
                        icon ->
                                new McpSchema.Icon(
                                        icon.src(), icon.mimeType(), icon.sizes(), icon.theme()))
                .toList();
    }
}
