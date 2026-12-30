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
package io.agentscope.extensions.hub.skill;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable listing metadata for a skill published on a {@link SkillHub}.
 *
 * <p>{@code id} addresses the card on its hub (for example {@code owner/slug} or a bare slug),
 * whereas {@code name} is the skill's directory-safe name. {@code markdown} is left {@code null}
 * during catalog browsing so listing a page requires a single upstream request, and is populated by
 * {@link SkillHub#getSkill(String)}.
 */
public record SkillCard(
        String hubId,
        String id,
        String name,
        String displayName,
        String description,
        List<String> tags,
        String version,
        Instant updatedAt,
        String author,
        String iconUrl,
        Integer installs,
        Integer downloads,
        String url,
        String markdown,
        Map<String, Object> metadata) {

    public SkillCard {
        Objects.requireNonNull(hubId, "hubId must not be null");
        if (hubId.isBlank()) {
            throw new IllegalArgumentException("hubId must not be blank");
        }
        Objects.requireNonNull(name, "name must not be null");
        if (name.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        id = (id == null || id.isBlank()) ? name : id;
        description = description == null ? "" : description;
        tags = tags == null ? List.of() : List.copyOf(tags);
        metadata =
                metadata == null || metadata.isEmpty()
                        ? Map.of()
                        : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    /** Returns a copy with {@code markdown} and fallback {@code description} populated. */
    public SkillCard withMarkdown(String markdownBody, String fallbackDescription) {
        String resolvedDescription =
                (this.description == null || this.description.isEmpty())
                                && fallbackDescription != null
                        ? fallbackDescription
                        : this.description;
        return new SkillCard(
                hubId,
                id,
                name,
                displayName,
                resolvedDescription,
                tags,
                version,
                updatedAt,
                author,
                iconUrl,
                installs,
                downloads,
                url,
                markdownBody,
                metadata);
    }
}
