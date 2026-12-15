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

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    private static final Logger log = LoggerFactory.getLogger(OpenAISchemaFlattener.class);

    private static final Object MISSING = new Object();

    private static final Set<String> SCHEMA_MAP_KEYWORDS =
            Set.of("properties", "patternProperties", "dependentSchemas", "dependencies");

    private static final Set<String> INSTANCE_VALUE_KEYWORDS =
            Set.of("default", "const", "enum", "example", "examples");

    // dependentRequired maps property names to string arrays, not schemas; a property may legally
    // be named "$defs", so its keys must never be interpreted as schema keywords.
    private static boolean isVerbatimKeyword(String key) {
        return INSTANCE_VALUE_KEYWORDS.contains(key) || "dependentRequired".equals(key);
    }

    private static final Set<String> ANNOTATION_KEYWORDS =
            Set.of("title", "description", "default", "example", "examples");

    private static final Pattern BAD_PERCENT = Pattern.compile("%(?![0-9A-Fa-f]{2})");
    private static final Pattern BAD_TILDE = Pattern.compile("~(?![01])");
    private static final Pattern ARRAY_INDEX = Pattern.compile("0|[1-9][0-9]*");

    private OpenAISchemaFlattener() {}

    /**
     * Returns a flattened copy of the schema, or the input unchanged when there is nothing to
     * resolve or named resources must be preserved.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> flatten(Map<String, Object> schema) {
        if (schema == null || !canFlatten(schema)) {
            return schema;
        }
        Object result = resolve(schema, schema, Set.of());
        return result instanceof Map ? (Map<String, Object>) result : schema;
    }

    private static boolean canFlatten(Map<String, Object> schema) {
        boolean[] hasDefs = {false};
        return scan(schema, hasDefs) && hasDefs[0];
    }

    private static boolean scan(Object node, boolean[] hasDefs) {
        if (node instanceof Map<?, ?> map) {
            if (map.containsKey("$id")
                    || map.containsKey("$anchor")
                    || map.containsKey("$dynamicAnchor")
                    || map.containsKey("$recursiveAnchor")
                    || map.containsKey("$dynamicRef")
                    || map.containsKey("$recursiveRef")) {
                return false;
            }
            if (map.get("$defs") instanceof Map || map.get("definitions") instanceof Map) {
                hasDefs[0] = true;
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (isVerbatimKeyword(key) || "discriminator".equals(key)) {
                    continue;
                }
                Object value = entry.getValue();
                boolean namedMap =
                        SCHEMA_MAP_KEYWORDS.contains(key)
                                || "$defs".equals(key)
                                || "definitions".equals(key);
                if (namedMap && value instanceof Map<?, ?> sub) {
                    for (Object child : sub.values()) {
                        if (!scan(child, hasDefs)) {
                            return false;
                        }
                    }
                } else if (!scan(value, hasDefs)) {
                    return false;
                }
            }
        } else if (node instanceof List<?> list) {
            for (Object item : list) {
                if (!scan(item, hasDefs)) {
                    return false;
                }
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static Object resolve(Object obj, Map<String, Object> root, Set<List<String>> visited) {
        if (obj instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(resolve(item, root, visited));
            }
            return out;
        }
        if (!(obj instanceof Map<?, ?> map)) {
            return obj;
        }

        Map<String, Object> resolved = Map.of();
        Map<String, Object> siblings = new LinkedHashMap<>();
        List<String> tokens = pointerTokens(map.get("$ref"));
        Object target = tokens != null ? lookupPointer(root, tokens) : MISSING;
        if (target != MISSING) {
            if (visited.contains(tokens)) {
                String refName = tokens.isEmpty() ? "#" : tokens.get(tokens.size() - 1);
                log.warn("Circular reference detected for '{}' in tool schema", refName);
                Map<String, Object> fallback = new LinkedHashMap<>();
                fallback.put("type", "object");
                fallback.put("description", "(circular: " + refName + ")");
                return fallback;
            }
            Set<List<String>> next = new HashSet<>(visited);
            next.add(tokens);
            Object r = resolve(target, root, next);
            if (Boolean.TRUE.equals(r)) {
                resolved = new LinkedHashMap<>();
            } else if (!(r instanceof Map)) {
                return r;
            } else {
                resolved = (Map<String, Object>) r;
            }
        } else if (map.containsKey("$ref")) {
            siblings.put("$ref", map.get("$ref"));
        }

        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Object value = entry.getValue();
            if ("$ref".equals(key) || "$defs".equals(key) || "definitions".equals(key)) {
                continue;
            }
            if (isVerbatimKeyword(key)) {
                siblings.put(key, value);
            } else if ("discriminator".equals(key) && value instanceof Map<?, ?> disc) {
                if (!discriminatorPointsIntoDefs(disc, root)) {
                    siblings.put(key, value);
                }
            } else if (SCHEMA_MAP_KEYWORDS.contains(key) && value instanceof Map<?, ?> sub) {
                Map<String, Object> out = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : sub.entrySet()) {
                    out.put(String.valueOf(e.getKey()), resolve(e.getValue(), root, visited));
                }
                siblings.put(key, out);
            } else {
                siblings.put(key, resolve(value, root, visited));
            }
        }

        if (resolved.isEmpty()) {
            return siblings;
        }
        return merge(resolved, siblings);
    }

    private static Map<String, Object> merge(
            Map<String, Object> resolved, Map<String, Object> siblings) {
        Set<String> targetKeys = new HashSet<>(resolved.keySet());
        targetKeys.removeAll(ANNOTATION_KEYWORDS);
        Set<String> siblingKeys = new HashSet<>(siblings.keySet());
        siblingKeys.removeAll(ANNOTATION_KEYWORDS);
        if (Objects.equals(resolved.get("type"), siblings.get("type"))) {
            siblingKeys.remove("type");
        }
        Set<String> overlap = new HashSet<>(targetKeys);
        overlap.retainAll(siblingKeys);
        Set<String> targetConstraints = new HashSet<>(targetKeys);
        targetConstraints.removeAll(Set.of("type", "$ref"));
        Set<String> siblingConstraints = new HashSet<>(siblingKeys);
        siblingConstraints.remove("type");
        if (!overlap.isEmpty() || (!targetConstraints.isEmpty() && !siblingConstraints.isEmpty())) {
            // Adjacent applicators can interact even when their keys differ; keep both via allOf.
            List<Object> allOf = new ArrayList<>();
            if (siblings.get("allOf") instanceof List<?> existing) {
                allOf.addAll(existing);
            }
            allOf.add(resolved);
            siblings.put("allOf", allOf);
            return siblings;
        }
        Map<String, Object> merged = new LinkedHashMap<>(resolved);
        merged.putAll(siblings);
        return merged;
    }

    private static boolean discriminatorPointsIntoDefs(Map<?, ?> disc, Map<String, Object> root) {
        if (!(disc.get("mapping") instanceof Map<?, ?> mapping)) {
            return false;
        }
        for (Object ref : mapping.values()) {
            List<String> tokens = pointerTokens(ref);
            if (tokens != null
                    && pointsIntoDefinitionBlock(tokens)
                    && lookupPointer(root, tokens) != MISSING) {
                return true;
            }
        }
        return false;
    }

    private static List<String> pointerTokens(Object ref) {
        if (!(ref instanceof String s) || !s.startsWith("#")) {
            return null;
        }
        if (BAD_PERCENT.matcher(s).find()) {
            return null;
        }
        String fragment;
        try {
            fragment = percentDecode(s.substring(1));
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (fragment.isEmpty()) {
            return List.of();
        }
        if (!fragment.startsWith("/") || BAD_TILDE.matcher(fragment).find()) {
            return null;
        }
        String[] raw = fragment.substring(1).split("/", -1);
        List<String> tokens = new ArrayList<>(raw.length);
        for (String r : raw) {
            tokens.add(r.replace("~1", "/").replace("~0", "~"));
        }
        return tokens;
    }

    private static String percentDecode(String s) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') {
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                bytes.write((hi << 4) | lo);
                i += 2;
            } else if (Character.isHighSurrogate(c)
                    && i + 1 < s.length()
                    && Character.isLowSurrogate(s.charAt(i + 1))) {
                bytes.writeBytes(
                        new String(new char[] {c, s.charAt(i + 1)})
                                .getBytes(StandardCharsets.UTF_8));
                i++;
            } else {
                bytes.writeBytes(String.valueOf(c).getBytes(StandardCharsets.UTF_8));
            }
        }
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes.toByteArray()))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static Object lookupPointer(Object root, List<String> tokens) {
        Object node = root;
        for (String token : tokens) {
            if (node instanceof Map<?, ?> map && map.containsKey(token)) {
                node = map.get(token);
            } else if (node instanceof List<?> list
                    && ARRAY_INDEX.matcher(token).matches()
                    && token.length() <= String.valueOf(list.size()).length()
                    && Long.parseLong(token) < list.size()) {
                node = list.get((int) Long.parseLong(token));
            } else {
                return MISSING;
            }
        }
        return node;
    }

    private static boolean pointsIntoDefinitionBlock(List<String> tokens) {
        for (int i = 0; i < tokens.size(); i++) {
            String key = tokens.get(i);
            if (SCHEMA_MAP_KEYWORDS.contains(key)) {
                i++;
            } else if (isVerbatimKeyword(key) || "discriminator".equals(key)) {
                return false;
            } else if ("$defs".equals(key) || "definitions".equals(key)) {
                return true;
            }
        }
        return false;
    }
}
