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
package io.agentscope.core.model;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.agentscope.core.credential.ModelCard;
import io.agentscope.core.model.spi.ModelProvider;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One discovery pass over the direct children of {@code models/<providerId>/}. */
final class ModelCatalog {
    private static final Logger logger = LoggerFactory.getLogger(ModelCatalog.class);
    private static final ObjectReader YAML = reader(new YAMLMapper());
    private static final ObjectReader JSON = reader(new ObjectMapper());

    private final Map<String, ModelCard> cards = new TreeMap<>();
    private final Set<String> visited = new HashSet<>();
    private final String providerId;
    private final String prefix;
    private Map<String, Object> providerSchema = Map.of();

    private ModelCatalog(String providerId) {
        this.providerId = providerId;
        prefix = "models/" + providerId + "/";
    }

    private static ObjectReader reader(ObjectMapper mapper) {
        return mapper.registerModule(new JavaTimeModule())
                .readerFor(ModelCard.class)
                .with(
                        DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                        DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    }

    static List<ModelCard> load(
            String providerId, ClassLoader context, List<ModelProvider> providers) {
        return load(providerId, context, providers, null);
    }

    static List<ModelCard> load(
            String providerId,
            ClassLoader context,
            List<ModelProvider> providers,
            ClassLoader adapterLoader) {
        if (providerId == null || !providerId.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            return List.of();
        }
        ModelCatalog catalog = new ModelCatalog(providerId);
        Set<ClassLoader> loaders = new LinkedHashSet<>();
        loaders.add(context);
        for (ModelProvider provider : providers) {
            try {
                if (providerId.equals(provider.providerId())) {
                    loaders.add(provider.getClass().getClassLoader());
                    if (catalog.providerSchema.isEmpty()) {
                        Map<String, Object> schema = provider.parameterSchema();
                        if (schema != null) {
                            catalog.providerSchema = schema;
                        }
                    }
                }
            } catch (RuntimeException | LinkageError e) {
                logger.warn("Skipping invalid model provider {}", provider.getClass().getName(), e);
            }
        }
        loaders.add(adapterLoader);
        loaders.add(ModelCatalog.class.getClassLoader());
        for (ClassLoader loader : loaders) {
            if (loader != null) {
                catalog.discover(loader);
            }
        }
        return List.copyOf(catalog.cards.values());
    }

    private void discover(ClassLoader loader) {
        try {
            var roots = loader.getResources(prefix);
            while (roots.hasMoreElements()) {
                scan(roots.nextElement());
            }
            // A provider JAR may omit directory entries. Its SPI descriptor still identifies it.
            var services =
                    loader.getResources("META-INF/services/" + ModelProvider.class.getName());
            while (services.hasMoreElements()) {
                URL service = services.nextElement();
                if ("jar".equals(service.getProtocol())) {
                    scan(service);
                }
            }
        } catch (IOException e) {
            logger.warn("Cannot enumerate model catalog {}: {}", prefix, e.getMessage());
        }
    }

    private void scan(URL root) {
        try {
            if ("file".equals(root.getProtocol()) && visited.add(root.toExternalForm())) {
                try (var files = Files.list(Path.of(root.toURI()))) {
                    files.filter(Files::isRegularFile)
                            .filter(file -> isCard(file.getFileName().toString()))
                            .sorted()
                            .forEach(
                                    file ->
                                            read(
                                                    file.toString(),
                                                    () -> Files.newInputStream(file)));
                }
            } else if ("jar".equals(root.getProtocol())) {
                JarURLConnection connection = (JarURLConnection) root.openConnection();
                connection.setUseCaches(false);
                if (!visited.add(connection.getJarFileURL().toExternalForm())) {
                    return;
                }
                try (JarFile jar = connection.getJarFile()) {
                    jar.stream()
                            .filter(entry -> entry.getName().startsWith(prefix))
                            .filter(entry -> isCard(entry.getName().substring(prefix.length())))
                            .sorted(Comparator.comparing(JarEntry::getName))
                            .forEach(
                                    entry ->
                                            read(entry.getName(), () -> jar.getInputStream(entry)));
                }
            }
        } catch (IOException | URISyntaxException | RuntimeException e) {
            logger.warn("Cannot read model catalog {}: {}", root, e.getMessage());
        }
    }

    private static boolean isCard(String name) {
        return !name.contains("/")
                && (name.endsWith(".yaml") || name.endsWith(".yml") || name.endsWith(".json"));
    }

    private void read(String name, Source source) {
        try (InputStream input = source.open()) {
            ModelCard card = (name.endsWith(".json") ? JSON : YAML).readValue(input);
            if (card == null
                    || card.modelName() == null
                    || card.modelName().isBlank()
                    || card.contextSize() == null
                    || card.contextSize() <= 0
                    || (card.outputSize() != null && card.outputSize() <= 0)) {
                logger.warn(
                        "Skipping model card {}: expected a model name and positive token limits",
                        name);
                return;
            }
            cards.computeIfAbsent(
                    card.modelName(),
                    nameKey -> ModelCardParameters.synthesize(providerId, card, providerSchema));
        } catch (IOException | RuntimeException e) {
            logger.warn("Skipping invalid model card {}: {}", name, e.getMessage());
        }
    }

    @FunctionalInterface
    private interface Source {
        InputStream open() throws IOException;
    }
}
