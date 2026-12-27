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
package io.ma.managed.server.durable;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableJson;
import java.util.List;
import java.util.Map;

/** Tool declarations used for both frozen workspace profiles and runtime registration. */
public record ManagedWorkspaceFileDefinition(
        String name, String description, Map<String, Object> properties, List<String> required) {
    private static final Map<String, Object> PATH =
            Map.of(
                    "type",
                    "string",
                    "description",
                    "NFC relative path, up to 256 UTF-8 bytes. Separate components with /. "
                            + "No empty, . or .. components, outer whitespace in a component, "
                            + "backslashes, colons or control characters.");
    public static final ManagedWorkspaceFileDefinition READ =
            new ManagedWorkspaceFileDefinition(
                    "workspace_read_file",
                    "Read the current committed text and version. A retried read may see a later"
                            + " write. Missing files have version 0.",
                    Map.of("path", PATH),
                    List.of("path"));
    private static final ManagedWorkspaceFileDefinition WRITE =
            new ManagedWorkspaceFileDefinition(
                    "workspace_write_file",
                    "Create or replace a text file if its current version matches"
                            + " expected_version.",
                    Map.of(
                            "path",
                            PATH,
                            "content",
                            Map.of("type", "string", "description", "UTF-8 text, up to 64 KiB."),
                            "expected_version",
                            Map.of(
                                    "anyOf",
                                    List.of(
                                            Map.of("type", "string"),
                                            Map.of("type", "integer", "enum", List.of(0))),
                                    "default",
                                    0,
                                    "description",
                                    "Echo the opaque version from a read or write. Omit or use"
                                            + " numeric zero to create.")),
                    List.of("path", "content"));

    public static List<String> names() {
        return List.of(READ.name(), WRITE.name());
    }

    public static ManagedWorkspaceFileDefinition named(String name) {
        if (READ.name().equals(name)) return READ;
        if (WRITE.name().equals(name)) return WRITE;
        throw new IllegalArgumentException("Unknown managed workspace tool: " + name);
    }

    public Map<String, Object> parameters() {
        return Map.of(
                "type",
                "object",
                "properties",
                properties,
                "required",
                required,
                "additionalProperties",
                false);
    }

    public JsonNode schema() {
        return DurableJson.value(
                Map.of("name", name, "description", description, "parameters", parameters()));
    }
}
