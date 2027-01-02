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

import io.agentscope.core.util.ToolSchemaFlattener;
import java.util.Map;

/**
 * Inlines local {@code $ref} references in tool parameter schemas before they are sent to
 * OpenAI-compatible endpoints.
 *
 * <p>Schema generators (Pydantic, Jackson/victools) emit shared types as {@code $defs} /
 * {@code definitions} blocks referenced via {@code {"$ref": "#/$defs/Type"}}. Many endpoints reject
 * or misread such schemas. When a schema contains definition blocks, this flattener substitutes
 * every resolvable local reference with its definition and drops the definition blocks, keeping the
 * schema self-contained; schemas without definition blocks are returned unchanged.
 *
 * <p>Behavior mirrors the Python implementation ({@code _flatten_json_schema}) with one fix:
 * {@code dependentRequired} maps property names to string arrays and is kept verbatim (the Python
 * reference misreads it as schemas). Circular references degrade to a plain object schema,
 * instance-valued keywords ({@code default/const/enum/example/examples}) are kept verbatim,
 * discriminators whose mapping points into removed definition blocks are dropped. Schemas
 * with a root or nested {@code $id}, anchors, or dynamic or recursive references are left
 * untouched so named resources keep resolving.
 */
public final class OpenAISchemaFlattener {

    private OpenAISchemaFlattener() {}

    /** Returns the schema with local references inlined where possible. */
    public static Map<String, Object> flatten(Map<String, Object> schema) {
        return ToolSchemaFlattener.flatten(schema);
    }
}
