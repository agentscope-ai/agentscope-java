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
package io.agentscope.harness.agent.tool.search;

import java.net.http.HttpClient;
import java.util.Optional;
import java.util.function.Function;

/** Service-loaded factory for environment-based web search provider selection. */
public interface WebSearchProviderFactory {

    String id();

    /** Lower values are selected first; ties are broken by {@link #id()}. */
    int priority();

    /** The supplied HTTP client is borrowed. Factories and providers must not close it. */
    Optional<WebSearchProvider> resolve(HttpClient client, Function<String, String> envLookup);
}
