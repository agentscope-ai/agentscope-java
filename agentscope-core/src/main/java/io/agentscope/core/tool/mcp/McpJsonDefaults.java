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
package io.agentscope.core.tool.mcp;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.McpJsonMapperSupplier;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.json.schema.JsonSchemaValidatorSupplier;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Supplier;

/**
 * Loads the default MCP JSON components using a class loader that can see their providers.
 *
 * <p>Worker threads in executable JARs may use a context class loader that cannot access nested
 * dependencies. In that case, fall back to the AgentScope class loader.
 */
final class McpJsonDefaults {

    private static final Map<ClassLoader, Set<Class<?>>> MISSING_PROVIDERS = new WeakHashMap<>();
    private static final Map<ClassLoader, Map<Class<?>, WeakReference<Object>>> LOADED_PROVIDERS =
            new WeakHashMap<>();

    private McpJsonDefaults() {}

    static McpJsonMapper jsonMapper() {
        return loadSupplier(McpJsonMapperSupplier.class, () -> DefaultSuppliers.MCP_JSON_MAPPER);
    }

    static JsonSchemaValidator jsonSchemaValidator() {
        return loadSupplier(
                JsonSchemaValidatorSupplier.class, () -> DefaultSuppliers.JSON_SCHEMA_VALIDATOR);
    }

    private static <T extends Supplier<R>, R> R loadSupplier(
            Class<T> serviceType, Supplier<T> defaultSupplier) {
        ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
        ClassLoader agentScopeClassLoader = McpJsonDefaults.class.getClassLoader();
        if (contextClassLoader == null || contextClassLoader == agentScopeClassLoader) {
            return getWithClassLoader(defaultSupplier.get(), agentScopeClassLoader);
        }

        Optional<T> supplier = loadFirst(serviceType, contextClassLoader);
        if (supplier.isPresent()) {
            return supplier.get().get();
        }
        return getWithClassLoader(defaultSupplier.get(), agentScopeClassLoader);
    }

    private static <T extends Supplier<?>> T loadDefaultSupplier(
            Class<T> serviceType, String displayName) {
        ClassLoader agentScopeClassLoader = McpJsonDefaults.class.getClassLoader();
        return loadFirst(serviceType, agentScopeClassLoader)
                .orElseThrow(
                        () ->
                                new IllegalStateException(
                                        "No default " + displayName + " implementation found"));
    }

    private static <R> R getWithClassLoader(Supplier<R> supplier, ClassLoader classLoader) {
        Thread thread = Thread.currentThread();
        ClassLoader contextClassLoader = thread.getContextClassLoader();
        if (contextClassLoader == classLoader) {
            return supplier.get();
        }
        try {
            thread.setContextClassLoader(classLoader);
            return supplier.get();
        } finally {
            thread.setContextClassLoader(contextClassLoader);
        }
    }

    private static <T> Optional<T> loadFirst(Class<T> serviceType, ClassLoader classLoader) {
        if (classLoader == null) {
            return Optional.empty();
        }

        synchronized (MISSING_PROVIDERS) {
            if (MISSING_PROVIDERS.getOrDefault(classLoader, Set.of()).contains(serviceType)) {
                return Optional.empty();
            }

            WeakReference<Object> cachedReference =
                    LOADED_PROVIDERS.getOrDefault(classLoader, Map.of()).get(serviceType);
            if (cachedReference != null) {
                Object cachedProvider = cachedReference.get();
                if (cachedProvider != null) {
                    return Optional.of(serviceType.cast(cachedProvider));
                }
            }

            Optional<T> supplier;
            try {
                supplier = ServiceLoader.load(serviceType, classLoader).findFirst();
            } catch (java.util.ServiceConfigurationError | LinkageError e) {
                supplier = Optional.empty();
            }
            if (supplier.isEmpty()) {
                MISSING_PROVIDERS
                        .computeIfAbsent(classLoader, ignored -> new HashSet<>())
                        .add(serviceType);
            } else {
                LOADED_PROVIDERS
                        .computeIfAbsent(classLoader, ignored -> new HashMap<>())
                        .put(serviceType, new WeakReference<>(supplier.get()));
            }
            return supplier;
        }
    }

    private static final class DefaultSuppliers {
        private static final McpJsonMapperSupplier MCP_JSON_MAPPER =
                loadDefaultSupplier(McpJsonMapperSupplier.class, "McpJsonMapper");
        private static final JsonSchemaValidatorSupplier JSON_SCHEMA_VALIDATOR =
                loadDefaultSupplier(JsonSchemaValidatorSupplier.class, "JsonSchemaValidator");
    }
}
