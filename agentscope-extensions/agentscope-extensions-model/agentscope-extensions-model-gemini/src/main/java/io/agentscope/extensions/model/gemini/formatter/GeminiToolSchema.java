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
package io.agentscope.extensions.model.gemini.formatter;

import io.agentscope.core.util.ToolSchemaFlattener;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Lossless simplifications for the native Gemini parametersJsonSchema field. */
final class GeminiToolSchema {
    private static final Set<String> NUMERIC_TYPES = Set.of("number", "integer");

    private GeminiToolSchema() {}

    static Map<String, Object> normalize(Map<String, Object> schema) {
        return ToolSchemaFlattener.flattenFully(schema)
                .map(root -> normalizeNode(root, true))
                .orElse(schema);
    }

    // Only visit schema positions. Property names and object-valued defaults, consts and
    // enum members can themselves look like JSON Schema keywords.
    private static Map<String, Object> normalizeNode(Map<String, Object> schema, boolean root) {
        Map<String, Object> result = new LinkedHashMap<>(schema);
        result.replaceAll(GeminiToolSchema::normalizeKeyword);

        // ToolValidator uses JSON Schema 2020-12. OpenAPI's nullable annotation does
        // not relax a type constraint; explicit null types and anyOf alternatives still do.
        if (result.get("nullable") instanceof Boolean) {
            result.remove("nullable");
        }
        // Gemini requires a top-level object and can ignore union branches alongside properties.
        if (!root
                && !result.containsKey("properties")
                && !result.containsKey("anyOf")
                && result.get("oneOf") instanceof List<?> alternatives
                && disjoint(alternatives)) {
            result.put("anyOf", result.remove("oneOf"));
        }
        if (result.get("prefixItems") instanceof List<?> prefix && !prefix.isEmpty()) {
            simplifyTuple(result, prefix);
        }
        if (result.get("allOf") instanceof List<?> branches && !branches.isEmpty()) {
            Map<String, Object> merged = new LinkedHashMap<>();
            for (Object branch : branches) {
                if (!merge(merged, branch)) {
                    return result;
                }
            }
            Map<String, Object> siblings = new LinkedHashMap<>(result);
            siblings.remove("allOf");
            if (merge(merged, siblings)) {
                return merged;
            }
        }
        return result;
    }

    private static Object normalizeKeyword(String key, Object value) {
        return switch (key) {
            case "properties", "patternProperties", "dependentSchemas" -> {
                if (!(value instanceof Map<?, ?> children)) {
                    yield value;
                }
                Map<String, Object> normalized = new LinkedHashMap<>();
                children.forEach(
                        (name, child) -> normalized.put(name.toString(), normalizeChild(child)));
                yield normalized;
            }
            case "items",
                    "additionalProperties",
                    "contains",
                    "unevaluatedProperties",
                    "unevaluatedItems",
                    "contentSchema",
                    "not",
                    "if",
                    "then",
                    "else",
                    "propertyNames" ->
                    normalizeChild(value);
            case "allOf", "oneOf", "anyOf", "prefixItems" ->
                    value instanceof List<?> children
                            ? children.stream().map(GeminiToolSchema::normalizeChild).toList()
                            : value;
            default -> value;
        };
    }

    @SuppressWarnings("unchecked")
    private static Object normalizeChild(Object value) {
        return value instanceof Map ? normalizeNode((Map<String, Object>) value, false) : value;
    }

    // A union of positional schemas would also permit the elements in the wrong order.
    private static void simplifyTuple(Map<String, Object> schema, List<?> prefix) {
        Object item = prefix.get(0);
        if (item == null || !prefix.stream().allMatch(item::equals)) {
            return;
        }
        Object tail = schema.get("items");
        boolean bounded =
                schema.get("maxItems") instanceof Number max
                        && new BigDecimal(max.toString())
                                        .compareTo(BigDecimal.valueOf(prefix.size()))
                                <= 0;
        if (Boolean.FALSE.equals(tail)) {
            if (!bounded) {
                schema.put("maxItems", prefix.size());
            }
        } else if (!bounded && !item.equals(tail)) {
            return;
        }
        schema.remove("prefixItems");
        schema.put("items", item);
    }

    // oneOf and anyOf are equivalent only if an instance can match at most one branch.
    private static boolean disjoint(List<?> alternatives) {
        for (int i = 0; i < alternatives.size(); i++) {
            if (!(alternatives.get(i) instanceof Map<?, ?> left)) {
                return false;
            }
            for (int j = 0; j < i; j++) {
                Map<?, ?> right = (Map<?, ?>) alternatives.get(j);
                if (!(left.get("type") instanceof String a)
                        || !(right.get("type") instanceof String b)) {
                    return false;
                }
                if (!a.equals(b) && !(NUMERIC_TYPES.contains(a) && NUMERIC_TYPES.contains(b))) {
                    continue;
                }
                if (!"object".equals(a) || !differentTags(left, right)) {
                    return false;
                }
            }
        }
        return !alternatives.isEmpty();
    }

    private static boolean differentTags(Map<?, ?> left, Map<?, ?> right) {
        if (!(left.get("required") instanceof List<?> a)
                || !(right.get("required") instanceof List<?> b)
                || !(left.get("properties") instanceof Map<?, ?> p)
                || !(right.get("properties") instanceof Map<?, ?> q)) {
            return false;
        }
        for (Object name : a) {
            if (b.contains(name)
                    && tag(p.get(name)) instanceof String first
                    && tag(q.get(name)) instanceof String second
                    && !first.equals(second)) {
                return true;
            }
        }
        return false;
    }

    private static Object tag(Object schema) {
        if (schema instanceof Map<?, ?> property) {
            if (property.get("enum") instanceof List<?> values && values.size() == 1) {
                return values.get(0);
            }
            return property.get("const");
        }
        return null;
    }

    // Only merge constraints whose conjunction can be expressed exactly. In particular,
    // moving properties across additionalProperties boundaries can change which keys are legal.
    private static boolean merge(Map<String, Object> target, Object branch) {
        if (!(branch instanceof Map<?, ?> map)) {
            return Boolean.TRUE.equals(branch);
        }
        for (var entry : map.entrySet()) {
            String key = entry.getKey().toString();
            Object value = entry.getValue();
            Object previous = target.get(key);
            switch (key) {
                case "properties" -> {
                    if (!(value instanceof Map<?, ?> fields)) {
                        return false;
                    }
                    Map<String, Object> properties = mergeProperties(previous, fields);
                    if (properties == null) {
                        return false;
                    }
                    value = properties;
                }
                case "required" -> {
                    if (previous instanceof List<?> a && value instanceof List<?> b) {
                        Set<Object> required = new LinkedHashSet<>(a);
                        required.addAll(b);
                        value = new ArrayList<>(required);
                    }
                }
                case "enum" -> {
                    if (previous instanceof List<?> a && value instanceof List<?> b) {
                        if (!a.stream().allMatch(String.class::isInstance)
                                || !b.stream().allMatch(String.class::isInstance)) {
                            return false;
                        }
                        List<?> common = a.stream().filter(b::contains).toList();
                        if (common.isEmpty()) {
                            return false;
                        }
                        value = common;
                    }
                }
                case "minimum",
                        "minLength",
                        "minItems",
                        "minProperties",
                        "maximum",
                        "maxLength",
                        "maxItems",
                        "maxProperties" -> {
                    if (previous instanceof Number a && value instanceof Number b) {
                        int comparison =
                                new BigDecimal(a.toString())
                                        .compareTo(new BigDecimal(b.toString()));
                        if (key.startsWith("min") ? comparison > 0 : comparison < 0) {
                            value = previous;
                        }
                    }
                }
                case "type",
                        "format",
                        "pattern",
                        "const",
                        "items",
                        "title",
                        "description",
                        "default" -> {
                    if (target.containsKey(key) && !Objects.equals(previous, value)) {
                        return false;
                    }
                }
                default -> {
                    return false;
                }
            }
            target.put(key, value);
        }
        return true;
    }

    private static Map<String, Object> mergeProperties(Object previous, Map<?, ?> fields) {
        Map<String, Object> properties = new LinkedHashMap<>();
        if (previous instanceof Map<?, ?> existing) {
            existing.forEach((name, field) -> properties.put(name.toString(), field));
        }
        for (var field : fields.entrySet()) {
            String name = field.getKey().toString();
            if (!properties.containsKey(name)
                    || Objects.equals(properties.get(name), field.getValue())) {
                properties.put(name, field.getValue());
                continue;
            }
            Map<String, Object> combined = new LinkedHashMap<>();
            if (!merge(combined, properties.get(name)) || !merge(combined, field.getValue())) {
                return null;
            }
            properties.put(name, combined);
        }
        return properties;
    }
}
