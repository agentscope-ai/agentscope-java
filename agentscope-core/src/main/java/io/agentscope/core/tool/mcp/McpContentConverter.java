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

import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.util.JsonUtils;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Utility class for converting between MCP content types and AgentScope content blocks.
 * This converter handles the translation of MCP protocol data structures to AgentScope's
 * internal representation.
 *
 * <p>Supported conversions:
 * <ul>
 *   <li>MCP TextContent → AgentScope TextBlock</li>
 *   <li>MCP ImageContent → AgentScope ImageBlock</li>
 *   <li>MCP AudioContent → AgentScope AudioBlock</li>
 *   <li>MCP CallToolResult → AgentScope ToolResultBlock</li>
 *   <li>MCP CallToolResult.structuredContent → AgentScope TextBlock (JSON)</li>
 * </ul>
 */
public class McpContentConverter {

    /**
     * Private constructor to prevent instantiation.
     */
    private McpContentConverter() {
        throw new UnsupportedOperationException("Utility class cannot be instantiated");
    }

    /**
     * Converts an MCP CallToolResult to an AgentScope ToolResultBlock.
     *
     * @param mcpResult the MCP tool call result
     * @return the converted ToolResultBlock
     */
    public static ToolResultBlock convertCallToolResult(McpSchema.CallToolResult mcpResult) {
        if (mcpResult == null) {
            return ToolResultBlock.error("MCP tool returned null result");
        }

        // Check if the result is an error
        if (Boolean.TRUE.equals(mcpResult.isError())) {
            String errorMsg = extractErrorMessage(mcpResult.content());
            return ToolResultBlock.error(errorMsg);
        }

        // Convert successful result: content blocks + structured content (if present).
        // Skip structuredContent when a non-blank TextBlock already carries the
        // human-readable rendering, otherwise the same payload is duplicated.
        List<ContentBlock> contentBlocks = new ArrayList<>(convertContentList(mcpResult.content()));
        boolean hasTextBlock =
                contentBlocks.stream()
                        .anyMatch(
                                block ->
                                        block instanceof TextBlock textBlock
                                                && textBlock.getText() != null
                                                && !textBlock.getText().isBlank());
        if (mcpResult.structuredContent() != null && !hasTextBlock) {
            contentBlocks.add(
                    TextBlock.builder().text(toJson(mcpResult.structuredContent())).build());
        }

        return ToolResultBlock.of(contentBlocks);
    }

    /**
     * Converts a list of MCP Content to AgentScope ContentBlocks.
     *
     * @param mcpContents the list of MCP content
     * @return list of converted ContentBlocks
     */
    public static List<ContentBlock> convertContentList(List<McpSchema.Content> mcpContents) {
        if (mcpContents == null || mcpContents.isEmpty()) {
            return List.of(TextBlock.builder().text("").build());
        }

        List<ContentBlock> blocks = new ArrayList<>();

        for (McpSchema.Content content : mcpContents) {
            ContentBlock block = convertContent(content);
            if (block != null) {
                blocks.add(block);
            }
        }

        return blocks.isEmpty() ? List.of(TextBlock.builder().text("").build()) : blocks;
    }

    /**
     * Converts a single MCP Content to an AgentScope ContentBlock.
     *
     * @param content the MCP content
     * @return the converted ContentBlock, or null if conversion is not supported
     */
    public static ContentBlock convertContent(McpSchema.Content content) {
        if (content == null) {
            return null;
        }

        if (content instanceof McpSchema.TextContent textContent) {
            return convertTextContent(textContent);
        } else if (content instanceof McpSchema.ImageContent imageContent) {
            return convertImageContent(imageContent);
        } else if (content instanceof McpSchema.AudioContent audioContent) {
            return convertAudioContent(audioContent);
        } else if (content instanceof McpSchema.EmbeddedResource embeddedResource) {
            return convertEmbeddedResource(embeddedResource);
        }

        return TextBlock.builder()
                .text("[Unsupported content type: " + content.getClass().getSimpleName() + "]")
                .build();
    }

    /**
     * Converts MCP TextContent to AgentScope TextBlock.
     *
     * @param textContent the MCP text content
     * @return the converted TextBlock
     */
    private static TextBlock convertTextContent(McpSchema.TextContent textContent) {
        return TextBlock.builder()
                .text(textContent.text() != null ? textContent.text() : "")
                .build();
    }

    /**
     * Converts MCP ImageContent to AgentScope ImageBlock.
     *
     * @param imageContent the MCP image content
     * @return the converted ImageBlock
     */
    private static ImageBlock convertImageContent(McpSchema.ImageContent imageContent) {
        String data = imageContent.data();
        String mimeType = imageContent.mimeType();

        if (data == null || data.isEmpty()) {
            return null;
        }

        if (data.startsWith("http://")
                || data.startsWith("https://")
                || data.startsWith("file://")) {
            return new ImageBlock(new URLSource(data, mimeType));
        }

        Base64Source source = new Base64Source(mimeType, data);
        return new ImageBlock(source);
    }

    /**
     * Converts MCP AudioContent to AgentScope AudioBlock.
     *
     * @param audioContent the MCP audio content
     * @return the converted AudioBlock
     */
    private static AudioBlock convertAudioContent(McpSchema.AudioContent audioContent) {
        String data = audioContent.data();
        String mimeType = audioContent.mimeType();

        if (data == null || data.isEmpty()) {
            return null;
        }

        if (data.startsWith("http://")
                || data.startsWith("https://")
                || data.startsWith("file://")) {
            return new AudioBlock(new URLSource(data, mimeType));
        }

        return new AudioBlock(new Base64Source(mimeType, data));
    }

    /**
     * Serializes an MCP structuredContent value to a JSON string for inclusion
     * as a TextBlock in the tool result.
     */
    private static String toJson(Object structuredContent) {
        try {
            return JsonUtils.getJsonCodec().toJson(structuredContent);
        } catch (Exception e) {
            return String.valueOf(structuredContent);
        }
    }

    /**
     * Converts MCP EmbeddedResource to AgentScope ContentBlock.
     *
     * @param embeddedResource the MCP embedded resource
     * @return the converted ContentBlock
     */
    private static ContentBlock convertEmbeddedResource(
            McpSchema.EmbeddedResource embeddedResource) {
        McpSchema.ResourceContents resource = embeddedResource.resource();

        if (resource instanceof McpSchema.TextResourceContents textResource) {
            return TextBlock.builder().text(textResource.text()).build();
        } else if (resource instanceof McpSchema.BlobResourceContents blobResource) {
            // Preserve the binary payload for every MIME type instead of
            // degrading non-image blobs to placeholder text.
            String mimeType =
                    blobResource.mimeType() != null
                            ? blobResource.mimeType()
                            : "application/octet-stream";
            String blob = blobResource.blob();
            if (blob == null || blob.isEmpty()) {
                return TextBlock.builder()
                        .text(
                                "[Binary resource: "
                                        + mimeType
                                        + ", URI: "
                                        + blobResource.uri()
                                        + "]")
                        .build();
            }
            Base64Source source = new Base64Source(mimeType, blob);
            if (mimeType.startsWith("image/")) {
                return new ImageBlock(source);
            } else if (mimeType.startsWith("audio/")) {
                return new AudioBlock(source);
            } else if (mimeType.startsWith("video/")) {
                return new VideoBlock(source);
            }
            return DataBlock.builder().source(source).name(blobResource.uri()).build();
        }

        return TextBlock.builder().text("[Unknown resource type]").build();
    }

    /**
     * Extracts error message from MCP content list.
     *
     * @param contents the list of MCP content
     * @return the extracted error message
     */
    private static String extractErrorMessage(List<McpSchema.Content> contents) {
        if (contents == null || contents.isEmpty()) {
            return "Unknown error";
        }

        return contents.stream()
                .filter(c -> c instanceof McpSchema.TextContent)
                .map(c -> ((McpSchema.TextContent) c).text())
                .collect(Collectors.joining("\n"));
    }
}
