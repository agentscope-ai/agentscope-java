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
package io.agentscope.extensions.mongodb.store;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_MONGO_URL", matches = ".+")
class MongoBaseStoreStandaloneIntegrationTest {

    @Test
    void legacyRootDocumentsKeepTheirAddressWithoutAliasingTheSingletonEmptySegment() {
        String databaseName =
                "agentscope_root_keys_" + UUID.randomUUID().toString().replace("-", "");
        try (MongoClient client = MongoClients.create(System.getenv("AGENTSCOPE_TEST_MONGO_URL"))) {
            MongoDatabase database = client.getDatabase(databaseName);
            try {
                database.getCollection("store")
                        .insertOne(
                                new Document("_id", "\u001Fk")
                                        .append("namespace", "\u001F")
                                        .append("key", "k")
                                        .append("value", new Document("content", "legacy"))
                                        .append("version", 1L));
                MongoBaseStore store = new MongoBaseStore(database, "store");

                store.put(List.of(""), "k", Map.of("content", "empty segment"));

                assertEquals(List.of("k"), store.listKeys(List.of(), "", 10, 0));
                assertEquals(Map.of("content", "legacy"), store.get(List.of(), "k").value());
                assertEquals(List.of("k"), store.listKeys(List.of(""), "", 10, 0));
                assertEquals(
                        Map.of("content", "empty segment"), store.get(List.of(""), "k").value());
                var batch = List.of("k", "missing", "k");
                var root = store.get(List.of(), "k");
                var emptySegment = store.get(List.of(""), "k");
                assertEquals(List.of(root, root), store.getMany(List.of(), batch));
                assertEquals(
                        List.of(emptySegment, emptySegment), store.getMany(List.of(""), batch));
            } finally {
                database.drop();
            }
        }
    }

    @Test
    void listKeysPagesThroughMaxCodePointKeysInTheExactNamespace() {
        String databaseName =
                "agentscope_list_keys_" + UUID.randomUUID().toString().replace("-", "");
        try (MongoClient client = MongoClients.create(System.getenv("AGENTSCOPE_TEST_MONGO_URL"))) {
            MongoDatabase database = client.getDatabase(databaseName);
            try {
                MongoBaseStore store = new MongoBaseStore(database, "store");
                List<String> namespace = List.of("ws");
                String prefix = "/memory/";
                String maxPrefix = prefix + "\uDBFF\uDFFF";
                String nestedKey = maxPrefix + "/nested";
                List<String> expected =
                        List.of(
                                prefix,
                                prefix + "\uE000",
                                prefix + "\uD800\uDC00",
                                maxPrefix,
                                nestedKey);
                for (int i = expected.size() - 1; i >= 0; i--) {
                    String key = expected.get(i);
                    store.put(namespace, key, Map.of("content", key));
                }
                store.put(namespace, "/memory0", Map.of());
                // This child's _id falls inside the parent's prefix range.
                store.put(List.of("ws", prefix + "child"), prefix + "foreign", Map.of());

                assertEquals(expected, store.listKeys(namespace, prefix, 10, 0));
                assertEquals(expected.subList(0, 3), store.listKeys(namespace, prefix, 3, 0));
                assertEquals(
                        List.of(maxPrefix, nestedKey), store.listKeys(namespace, prefix, 3, 3));
                assertEquals(List.of(maxPrefix), store.listKeys(namespace, maxPrefix, 1, 0));
                List<String> lastPage = store.listKeys(namespace, maxPrefix, 1, 1);
                assertEquals(List.of(nestedKey), lastPage);
                assertEquals(
                        Map.of("content", nestedKey),
                        store.get(namespace, lastPage.get(0)).value());
            } finally {
                database.drop();
            }
        }
    }
}
