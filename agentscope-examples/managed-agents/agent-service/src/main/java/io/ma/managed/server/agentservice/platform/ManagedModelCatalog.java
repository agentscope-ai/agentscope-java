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
package io.ma.managed.server.agentservice.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.store.RecordStore;
import io.ma.managed.server.durable.ManagedModelBinding;
import io.ma.managed.server.web.managed.service.VaultCrypto;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import org.springframework.web.reactive.function.client.WebClient;

/** Agent Service projection. A session freezes the routing data and a credential
 * reference. The API key is only decrypted on the execution side. */
final class ManagedModelCatalog implements Function<String, String> {
    private static final String STORE = "platform:model-catalog";
    private static final String PREFIX = "MANAGED_MODEL_CATALOG_";
    private final RecordStore records;
    private final VaultCrypto crypto;
    private final JsonNode deployed;

    ManagedModelCatalog(JsonNode deployed, RecordStore records, VaultCrypto crypto) {
        if (!deployed.isObject() || deployed.isEmpty())
            throw new IllegalArgumentException("Managed model catalog required");
        deployed.elements().forEachRemaining(ManagedModelBinding::validate);
        this.deployed = deployed.deepCopy();
        this.records = records;
        this.crypto = crypto;
    }

    private static String reference(JsonNode provider) {
        return PREFIX
                + DurableJson.hash(
                                List.of(
                                        provider.required("id"),
                                        provider.required("api"),
                                        provider.required("baseUrl")))
                        .toUpperCase(Locale.ROOT);
    }

    @Override
    public String apply(String name) {
        if (!name.startsWith(PREFIX)) return System.getenv(name);
        var sealed = records.snapshot(STORE, tx -> tx.get(name));
        return sealed == null ? null : crypto.decrypt(sealed.asText());
    }

    private String checkedKey(JsonNode provider) {
        String endpoint = provider.required("baseUrl").asText();
        boolean trusted = false;
        for (var binding : deployed)
            if (endpoint.equals(binding.path("baseUrl").asText())) trusted = true;
        if (!trusted && !endpoint.startsWith("https://"))
            throw new IllegalArgumentException("HTTPS required");
        String key = crypto.decrypt(provider.required("sealed").asText());
        if (key.isBlank()) throw new IllegalArgumentException("Provider key missing");
        return key;
    }

    // Called by the admin operation on boundedElastic. Only IDs leave the execution side.
    List<String> discover(JsonNode provider) {
        String key = checkedKey(provider);
        String base = provider.required("baseUrl").asText();
        boolean anthropic = "anthropic-messages".equals(provider.required("api").asText());
        String path = anthropic && !base.endsWith("/v1") ? "/v1/models" : "/models";
        try {
            var client =
                    WebClient.builder()
                            .codecs(c -> c.defaultCodecs().maxInMemorySize(1 << 20))
                            .build();
            var request = client.get().uri(URI.create(base + path));
            if (anthropic) {
                request.header("x-api-key", key).header("anthropic-version", "2023-06-01");
            } else {
                request.headers(h -> h.setBearerAuth(key));
            }
            // The default Reactor Netty client does not follow redirects.
            var body = request.retrieve().bodyToMono(String.class).block(Duration.ofSeconds(5));
            var data = DurableJson.parse(body).path("data");
            var ids = new ArrayList<String>();
            if (data.isArray()) {
                for (var item : data) {
                    if (item.path("id").isTextual() && item.get("id").asText().length() <= 256)
                        ids.add(item.get("id").asText());
                }
            }
            return ids;
        } catch (RuntimeException unavailable) {
            // Listing is optional. Do not expose a provider's response or credentials in errors.
            return List.of();
        }
    }

    private ObjectNode compile(JsonNode document) {
        var providers = new LinkedHashMap<String, JsonNode>();
        for (var p : document.required("providers")) {
            checkedKey(p);
            providers.put(p.required("id").asText(), p);
        }
        var result =
                DurableJson.value(
                        Map.of(
                                "revision",
                                document.required("revision"),
                                "defaultAlias",
                                document.required("defaultAlias")));
        var bindings = ((ObjectNode) result).putObject("bindings");
        var scopes = ((ObjectNode) result).putObject("scopes");
        for (var m : document.required("models")) {
            String alias = m.required("alias").asText();
            var provider = providers.get(m.required("provider").asText());
            if (provider == null || deployed.has(alias) || bindings.has(alias))
                throw new IllegalArgumentException("Model alias conflict");
            ObjectNode binding = ((ObjectNode) m.deepCopy()).without(List.of("alias", "scopes"));
            binding.set("api", provider.required("api"));
            binding.set("baseUrl", provider.required("baseUrl"));
            binding.put("credentialEnv", reference(provider));
            ManagedModelBinding.validate(binding);
            bindings.set(alias, binding);
            if (m.path("scopes").size() > 0) scopes.set(alias, m.get("scopes"));
        }
        String alias = result.path("defaultAlias").asText();
        if (scopes.has(alias)
                || !alias.equals("default") && !deployed.has(alias) && !bindings.has(alias))
            throw new IllegalArgumentException("Default model unavailable");
        return (ObjectNode) result;
    }

    void update(JsonNode document, boolean save) {
        var next = compile(document);
        if (!save) return;
        records.transaction(
                STORE,
                tx -> {
                    var current = tx.get("catalog");
                    if (current != null
                            && current.path("revision").asLong() >= next.path("revision").asLong())
                        return null;
                    for (var p : document.required("providers"))
                        tx.put(reference(p), p.required("sealed"));
                    tx.put("catalog", next);
                    return null;
                });
    }

    JsonNode snapshot() {
        JsonNode current =
                records == null ? null : records.snapshot(STORE, tx -> tx.get("catalog"));
        return current == null ? DurableJson.value(Map.of("revision", 0)) : current;
    }

    private static boolean visible(
            JsonNode snapshot, String alias, String tenant, String namespace) {
        var scopes = snapshot.path("scopes").path(alias);
        if (scopes.isMissingNode()) return true;
        for (var scope : scopes) if (scope.asText().equals(tenant + "/" + namespace)) return true;
        return false;
    }

    JsonNode resolve(JsonNode snapshot, String tenant, String namespace, String name) {
        String alias =
                name == null || name.isBlank() || name.equals("default")
                        ? snapshot.path("defaultAlias").asText("default")
                        : name;
        if (!visible(snapshot, alias, tenant, namespace))
            throw new SecurityException("Model not available in this namespace");
        var binding =
                deployed.has(alias) ? deployed.get(alias) : snapshot.path("bindings").get(alias);
        if (binding == null)
            throw new IllegalArgumentException("Agent model alias is not configured");
        return binding;
    }

    Object options(String tenant, String namespace) {
        var snapshot = snapshot();
        var items = new ArrayList<Object>();
        for (var source : List.of(deployed, snapshot.path("bindings"))) {
            source.fields()
                    .forEachRemaining(
                            entry -> {
                                String alias = entry.getKey();
                                if (!visible(snapshot, alias, tenant, namespace)) return;
                                var value = entry.getValue();
                                items.add(
                                        Map.of(
                                                "alias",
                                                alias,
                                                "provider",
                                                value.required("provider"),
                                                "id",
                                                value.required("id"),
                                                "deployed",
                                                source == deployed));
                            });
        }
        return Map.of(
                "revision",
                snapshot.path("revision"),
                "defaultAlias",
                snapshot.path("defaultAlias").asText("default"),
                "items",
                items);
    }

    JsonNode testBinding(String alias) {
        var current = snapshot();
        var binding =
                deployed.has(alias) ? deployed.get(alias) : current.path("bindings").get(alias);
        if (binding == null) throw new IllegalArgumentException("Unknown model");
        return binding;
    }
}
