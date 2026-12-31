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

import io.agentscope.harness.agent.tool.search.TavilyWebSearchProvider;
import io.agentscope.harness.agent.tool.search.WebSearchException;
import io.agentscope.harness.agent.tool.search.WebSearchProvider;
import io.agentscope.harness.agent.tool.search.WebSearchProviderFactory;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.function.Function;

/** Internal entry point for lazy web search provider discovery and selection. */
final class WebSearchProviderResolver {

    private static final Comparator<WebSearchProviderFactory> FACTORY_ORDER =
            Comparator.comparingInt(WebSearchProviderFactory::priority)
                    .thenComparing(WebSearchProviderFactory::id);

    private WebSearchProviderResolver() {}

    static WebSearchProvider lazy(HttpClient client, Function<String, String> envLookup) {
        Objects.requireNonNull(client, "client");
        Objects.requireNonNull(envLookup, "envLookup");
        return (query, maxResults) ->
                select(discoverFactories(), client, envLookup).search(query, maxResults);
    }

    static WebSearchProvider lazy(
            HttpClient client,
            Function<String, String> envLookup,
            List<WebSearchProviderFactory> factories) {
        Objects.requireNonNull(client, "client");
        Objects.requireNonNull(envLookup, "envLookup");
        List<WebSearchProviderFactory> ordered = mergeFactories(factories);
        return (query, maxResults) -> select(ordered, client, envLookup).search(query, maxResults);
    }

    /** Discovers and sorts all usable factories, always including the built-in Tavily factory. */
    static List<WebSearchProviderFactory> discoverFactories() {
        List<WebSearchProviderFactory> discovered = new ArrayList<>();
        ServiceLoader<WebSearchProviderFactory> loader =
                ServiceLoader.load(WebSearchProviderFactory.class);
        Iterator<WebSearchProviderFactory> iterator = loader.iterator();
        while (true) {
            boolean hasNext;
            try {
                hasNext = iterator.hasNext();
            } catch (ServiceConfigurationError | LinkageError e) {
                break;
            }
            if (!hasNext) {
                break;
            }
            try {
                discovered.add(iterator.next());
            } catch (ServiceConfigurationError | LinkageError e) {
                // 直接迭代时，无效声明由 next() 报错，后续工厂仍可加载。
            }
        }
        return mergeFactories(discovered);
    }

    private static List<WebSearchProviderFactory> mergeFactories(
            List<WebSearchProviderFactory> factories) {
        Objects.requireNonNull(factories, "factories");
        Map<String, WebSearchProviderFactory> byId = new LinkedHashMap<>();
        WebSearchProviderFactory tavily = new TavilyFactory();
        byId.put(tavily.id(), tavily);
        for (WebSearchProviderFactory factory : factories) {
            if (factory != null) {
                byId.putIfAbsent(factory.id(), factory);
            }
        }
        List<WebSearchProviderFactory> merged = new ArrayList<>(byId.values());
        merged.sort(FACTORY_ORDER);
        return List.copyOf(merged);
    }

    private static WebSearchProvider select(
            List<WebSearchProviderFactory> factories,
            HttpClient client,
            Function<String, String> envLookup) {
        for (WebSearchProviderFactory factory : factories) {
            Optional<WebSearchProvider> provider = factory.resolve(client, envLookup);
            if (provider != null && provider.isPresent()) {
                return provider.get();
            }
        }
        throw WebSearchException.configurationError(
                "No web search provider is configured. Set a dedicated search API key such as"
                        + " TAVILY_API_KEY, BOCHA_API_KEY, VOLCENGINE_SEARCH_API_KEY,"
                        + " DEEPSEEK_SEARCH_API_KEY, ZHIPU_SEARCH_API_KEY, or ZAI_SEARCH_API_KEY,"
                        + " or inject a WebSearchProvider explicitly.");
    }

    private static final class TavilyFactory implements WebSearchProviderFactory {
        @Override
        public String id() {
            return "tavily";
        }

        @Override
        public int priority() {
            return 100;
        }

        @Override
        public Optional<WebSearchProvider> resolve(
                HttpClient client, Function<String, String> envLookup) {
            String key = envLookup.apply(TavilyWebSearchProvider.API_KEY_ENV);
            if (key == null || key.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(
                    TavilyWebSearchProvider.builder().apiKey(key).httpClient(client).build());
        }
    }
}
