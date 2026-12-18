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
package io.agentscope.core.credential;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Directory and JAR discovery adapted from ModelCatalog in #4976 (fc284230a).
 * Speech cards have no chat token limits, so decode them with their own schema.
 */
final class SpeechCatalog<T> {
    private static final Logger logger = LoggerFactory.getLogger(SpeechCatalog.class);
    private static final YAMLMapper YAML = new YAMLMapper();
    private final String prefix;
    private final Set<String> visited = new HashSet<>();
    private final Map<String, T> cards = new TreeMap<>();
    private final Class<T> type;

    private SpeechCatalog(String provider, String family, Class<T> type) {
        this.prefix = "models/" + provider + "/" + family + "/";
        this.type = type;
    }

    static <T> List<T> load(String provider, String family, Class<T> type, ClassLoader adapter) {
        if (provider == null || !provider.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) return List.of();
        SpeechCatalog<T> catalog = new SpeechCatalog<>(provider, family, type);
        ClassLoader context = Thread.currentThread().getContextClassLoader();
        if (context != null) catalog.discover(context);
        if (adapter != null && adapter != context) catalog.discover(adapter);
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
        try (InputStream stream = source.open()) {
            var node = YAML.readTree(stream);
            if (node == null
                    || !node.path("name").isTextual()
                    || node.path("name").asText().isBlank()) return;
            cards.putIfAbsent(node.get("name").asText(), YAML.treeToValue(node, type));
        } catch (IOException | RuntimeException error) {
            logger.warn("Cannot load speech card {}", name, error);
        }
    }

    @FunctionalInterface
    private interface Source {
        InputStream open() throws IOException;
    }
}
