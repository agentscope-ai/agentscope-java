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
package io.agentscope.core.tool.search;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agentscope.core.model.ToolSchema;
import java.util.List;
import org.junit.jupiter.api.Test;

class KeywordToolSearchStrategyTest {

    @Test
    void matchesCanonicalUnicodeInQueriesAndDescriptions() {
        var strategy = new KeywordToolSearchStrategy();
        var candidates =
                List.of(
                        ToolSchema.builder().name("coffee").description("Caf\u00e9 menu").build(),
                        ToolSchema.builder()
                                .name("archive")
                                .description("Cafe\u0301 reviews")
                                .build(),
                        ToolSchema.builder().name("lunch").description("Cafeteria hours").build());

        for (String query : List.of("CAF\u00c9", "CAFE\u0301")) {
            var result =
                    strategy.search(new ToolSearchRequest(candidates, List.of(), query, 5)).block();
            assertEquals(List.of("archive", "coffee"), result.toolNames(), query);
        }
    }

    @Test
    void matchesCanonicalUnicodeInNamesAndReturnsTheOriginalName() {
        String originalName = "cafe\u0301_menu";
        var candidates =
                List.of(
                        ToolSchema.builder().name(originalName).description("Menu").build(),
                        ToolSchema.builder().name("coffee").description("Caf\u00e9 menu").build());
        var strategy = new KeywordToolSearchStrategy();

        var result =
                strategy.search(new ToolSearchRequest(candidates, List.of(), "caf\u00e9", 1))
                        .block();

        assertEquals(List.of(originalName), result.toolNames());
    }
}
