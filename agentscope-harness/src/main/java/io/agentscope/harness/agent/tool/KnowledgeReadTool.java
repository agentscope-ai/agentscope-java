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

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.harness.agent.workspace.WorkspaceManager;

/** Reads text references from the internal knowledge namespace. */
public final class KnowledgeReadTool {
    private static final int PAGE_SIZE = 4_000;

    private final WorkspaceManager workspaceManager;

    public KnowledgeReadTool(WorkspaceManager workspaceManager) {
        this.workspaceManager = workspaceManager;
    }

    @Tool(
            name = "knowledge_read",
            description =
                    "Read a text reference from the knowledge catalog. Follow nextOffset for more"
                            + " text.",
            readOnly = true,
            evictable = false)
    public ToolResultBlock read(
            RuntimeContext runtimeContext,
            @ToolParam(name = "path", description = "Catalog path, e.g. knowledge/spec.md")
                    String path,
            @ToolParam(
                            name = "offset",
                            description = "Zero-based character offset (default 0)",
                            required = false)
                    Integer offset) {
        int start = offset == null ? 0 : offset;
        if (start < 0) {
            return ToolResultBlock.error("offset must be non-negative.");
        }
        String content;
        try {
            content = workspaceManager.readKnowledgeFile(runtimeContext, path);
        } catch (IllegalArgumentException | SecurityException invalid) {
            return ToolResultBlock.error("Expected an accessible text path under knowledge/.");
        }
        if (content == null) {
            return ToolResultBlock.error("Knowledge text file not found: " + path);
        }
        int length = content.codePointCount(0, content.length());
        if (start > length) {
            return ToolResultBlock.error("offset exceeds the file length.");
        }
        int end = start + Math.min(PAGE_SIZE, length - start);
        int fromIndex = content.offsetByCodePoints(0, start);
        String page =
                content.substring(fromIndex, content.offsetByCodePoints(fromIndex, end - start));
        return ToolResultBlock.success(page + (end < length ? "\n[nextOffset=" + end + "]" : ""));
    }
}
