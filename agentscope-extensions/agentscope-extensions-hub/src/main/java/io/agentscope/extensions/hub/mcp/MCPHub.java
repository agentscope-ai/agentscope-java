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
package io.agentscope.extensions.hub.mcp;

import java.util.List;
import reactor.core.publisher.Mono;

/** Read-only discovery of MCP servers. Browsing a hub never connects to a listed server. */
public interface MCPHub {
    /**
     * Fetch one page, then filter it locally. A page with no matches can still have a next cursor.
     *
     * @param q optional case-insensitive substring of the name, display name or description
     * @param cursor opaque page cursor, or null for the first page
     * @param limit maximum number of entries requested before filtering
     */
    Mono<Page> listMcps(String q, String cursor, int limit);

    /** Fetch a single card by its registry ID; empty if absent or unsupported. */
    Mono<MCPCard> getMcp(String id);

    /** A single registry page. A null next cursor indicates the end of the catalog. */
    record Page(List<MCPCard> cards, String nextCursor) {
        public Page {
            cards = List.copyOf(cards);
        }
    }
}
