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

import java.util.List;
import reactor.core.publisher.Mono;

/**
 * Discovery and archive-download contract for public or shared skill registries.
 *
 * <p>Browsing via {@link #listSkills} issues a single catalog/search request per page without
 * fetching per-card {@code SKILL.md} files. Use {@link #getSkill} for full Markdown details and
 * {@link #download} combined with {@link SkillArchiveInstaller} to install a skill into an {@link
 * io.agentscope.core.skill.repository.AgentSkillRepository} or filesystem directory consumed by
 * Harness {@code MarketplaceStager}.
 */
public interface SkillHub {

    /** Default page size for {@link #listSkills(String, String)}. */
    int DEFAULT_PAGE_LIMIT = 20;

    /** Browse or search one page using {@link #DEFAULT_PAGE_LIMIT}. */
    default Mono<Page> listSkills(String q, String cursor) {
        return listSkills(q, cursor, DEFAULT_PAGE_LIMIT);
    }

    /**
     * Browse or search one page of skill cards.
     *
     * @param q optional search keyword; {@code null} or blank browses the catalog
     * @param cursor opaque pagination cursor from a previous {@link Page}, or {@code null}
     * @param limit maximum number of cards to return
     * @return one page of cards and an optional continuation cursor
     */
    Mono<Page> listSkills(String q, String cursor, int limit);

    /**
     * Fetch a single skill card with its {@code SKILL.md} body populated, or empty if not found.
     *
     * @param cardId hub-scoped card identifier (for example {@code owner/slug} or {@code slug})
     * @return matching {@link SkillCard}, or empty when the registry has no matching entry
     */
    Mono<SkillCard> getSkill(String cardId);

    /** Open the latest version of a skill archive for streaming download. */
    default Mono<SkillArchive> download(String cardId) {
        return download(cardId, null);
    }

    /**
     * Open a skill archive for streaming download, or empty if the skill does not exist.
     *
     * @param cardId hub-scoped card identifier
     * @param version optional version string; {@code null} downloads the latest version
     * @return {@link SkillArchive} whose format is resolved from headers before streaming bytes
     */
    Mono<SkillArchive> download(String cardId, String version);

    /** A single page of skill cards. A {@code null} {@code nextCursor} marks the final page. */
    record Page(List<SkillCard> cards, String nextCursor) {
        public Page {
            cards = cards == null ? List.of() : List.copyOf(cards);
        }
    }
}
