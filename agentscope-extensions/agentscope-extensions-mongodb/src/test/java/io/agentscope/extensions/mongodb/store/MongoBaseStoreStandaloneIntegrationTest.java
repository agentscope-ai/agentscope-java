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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCommandException;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import com.mongodb.client.model.CollationStrength;
import com.mongodb.client.model.CreateCollectionOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Sorts;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@EnabledIfEnvironmentVariable(named = "AGENTSCOPE_TEST_MONGO_URL", matches = ".+")
class MongoBaseStoreStandaloneIntegrationTest {

    @Test
    void collatedStoreQueriesUseIndexesAndReopeningPreservesLegacyIndexesAndDocuments() {
        String databaseName =
                "agentscope_n1_owned_" + UUID.randomUUID().toString().replace("-", "");
        List<Document> queries = new ArrayList<>();
        MongoClientSettings settings =
                MongoClientSettings.builder()
                        .applyConnectionString(
                                new ConnectionString(System.getenv("AGENTSCOPE_TEST_MONGO_URL")))
                        .addCommandListener(
                                new CommandListener() {
                                    @Override
                                    public void commandStarted(CommandStartedEvent event) {
                                        if ("find".equals(event.getCommandName())) {
                                            Document query =
                                                    Document.parse(event.getCommand().toJson());
                                            query.remove("$db");
                                            query.remove("lsid");
                                            queries.add(query);
                                        }
                                    }
                                })
                        .build();
        try (MongoClient client = MongoClients.create(settings)) {
            MongoDatabase database = client.getDatabase(databaseName);
            try {
                createCollatedCollection(database);
                var collection = database.getCollection("store");
                collection.createIndex(new Document("namespace", 1).append("key", 1));
                collection.createIndex(
                        new Document("legacy", 1),
                        new IndexOptions().name("legacy_unique").unique(true).sparse(true));
                List<Document> oldIndexes = collection.listIndexes().into(new ArrayList<>());
                List<Document> documents = new ArrayList<>();
                for (int i = 0; i < 5000; i++) {
                    documents.add(storeDocument("noise" + i + "\u001F", "/other/" + i));
                }
                for (int i = 0; i < 20; i++) {
                    documents.add(storeDocument("ws\u001F", String.format("/memory/%03d", i)));
                    documents.add(storeDocument("ws\u001F", String.format("/other/%03d", i)));
                }
                documents.add(storeDocument("ws\u001F/memory/child\u001F", "/memory/001"));
                collection.insertMany(documents);
                MongoBaseStore store = new MongoBaseStore(database, "store");
                assertTrue(store.supportsNativeKeyListing());

                List<String> namespace = List.of("ws");
                var point = store.get(namespace, "/memory/001");
                assertEquals(Map.of("content", "/memory/001"), point.value());
                assertNull(store.get(namespace, "/missing"));
                assertEquals(
                        List.of(
                                point,
                                new StoreItem("/memory/003", Map.of("content", "/memory/003"), 1L),
                                point),
                        store.getMany(
                                namespace,
                                List.of("/memory/001", "/missing", "/memory/003", "/memory/001")));
                List<String> page =
                        List.of(
                                "/memory/003",
                                "/memory/004",
                                "/memory/005",
                                "/memory/006",
                                "/memory/007");
                assertEquals(page, store.listKeys(namespace, "/memory/", 5, 3));
                assertEquals(
                        page,
                        store.search(namespace, 5, 3).stream().map(item -> item.key()).toList());
                assertEquals(5, queries.size());
                List<String> names = List.of("point", "missing", "batch", "prefix", "search");
                List<Integer> maxDocs = List.of(1, 0, 2, 8, 8);
                List<Integer> maxKeys = List.of(1, 1, 6, 12, 8);
                for (int i = 0; i < queries.size(); i++) {
                    assertIndexedQuery(
                            database, names.get(i), queries.get(i), maxDocs.get(i), maxKeys.get(i));
                }

                List<Document> indexes = collection.listIndexes().into(new ArrayList<>());
                assertEquals(oldIndexes.size() + 1, indexes.size());
                assertTrue(indexes.containsAll(oldIndexes));
                Document auxiliary =
                        indexes.stream()
                                .filter(
                                        index ->
                                                "store_simple_id_namespace"
                                                        .equals(index.getString("name")))
                                .findFirst()
                                .orElseThrow();
                assertFalse(auxiliary.getBoolean("unique", false));
                assertFalse(auxiliary.containsKey("collation"));
                List<Document> before = nativeDocuments(database);
                MongoBaseStore reopened = new MongoBaseStore(database, "store");
                assertEquals(indexes, collection.listIndexes().into(new ArrayList<>()));
                assertEquals(before, nativeDocuments(database));
                assertEquals(point, reopened.get(namespace, "/memory/001"));
                MongoWriteException conflict =
                        assertThrows(
                                MongoWriteException.class,
                                () -> reopened.put(namespace, "/MEMORY/001", Map.of()));
                assertEquals(11000, conflict.getError().getCode());
                assertEquals(before, nativeDocuments(database));
            } finally {
                database.drop();
            }
        }
    }

    @Test
    void auxiliaryNameConflictsFailWithoutDroppingAnyExistingIndex() {
        String name = "store_simple_id_namespace";
        String databaseName =
                "agentscope_n1_conflict_" + UUID.randomUUID().toString().replace("-", "");
        try (MongoClient client = MongoClients.create(System.getenv("AGENTSCOPE_TEST_MONGO_URL"))) {
            MongoDatabase database = client.getDatabase(databaseName);
            try {
                createCollatedCollection(database);
                var collection = database.getCollection("store");
                collection.createIndex(new Document("namespace", 1).append("key", 1));
                collection.createIndex(
                        new Document("legacy", 1),
                        new IndexOptions().name(name).unique(true).sparse(true));
                List<Document> before = collection.listIndexes().into(new ArrayList<>());

                assertThrows(
                        MongoCommandException.class, () -> new MongoBaseStore(database, "store"));

                assertTrue(collection.listIndexes().into(new ArrayList<>()).containsAll(before));
            } finally {
                database.drop();
            }
        }
    }

    private static Document storeDocument(String namespace, String key) {
        return new Document("_id", namespace + key)
                .append("namespace", namespace)
                .append("key", key)
                .append("value", new Document("content", key))
                .append("version", 1L);
    }

    private static void assertIndexedQuery(
            MongoDatabase database, String name, Document query, int maxDocs, int maxKeys) {
        Document explain =
                database.runCommand(
                        new Document("explain", query).append("verbosity", "executionStats"));
        Document plan =
                explain.get("queryPlanner", Document.class).get("winningPlan", Document.class);
        Document stats = explain.get("executionStats", Document.class);
        String detail = name + ": " + plan.toJson() + "; " + stats.toJson();
        System.out.println(
                "N1 "
                        + name
                        + " docs="
                        + stats.get("totalDocsExamined")
                        + " keys="
                        + stats.get("totalKeysExamined")
                        + " returned="
                        + stats.get("nReturned"));
        assertTrue(hasStage(plan, "IXSCAN"), detail);
        assertFalse(hasStage(plan, "COLLSCAN"), detail);
        assertFalse(hasStage(plan, "SORT"), detail);
        assertTrue(((Number) stats.get("totalDocsExamined")).longValue() <= maxDocs, detail);
        assertTrue(((Number) stats.get("totalKeysExamined")).longValue() <= maxKeys, detail);
    }

    private static boolean hasStage(Object node, String stage) {
        if (node instanceof Map<?, ?> map) {
            return stage.equals(map.get("stage"))
                    || map.values().stream().anyMatch(value -> hasStage(value, stage));
        }
        if (node instanceof Iterable<?> values) {
            for (Object value : values) {
                if (hasStage(value, stage)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Test
    void pointAndBatchReadsUseTheSameExactKeysWithACollectionCollation() {
        String databaseName =
                "agentscope_collation_" + UUID.randomUUID().toString().replace("-", "");
        try (MongoClient client = MongoClients.create(System.getenv("AGENTSCOPE_TEST_MONGO_URL"))) {
            MongoDatabase database = client.getDatabase(databaseName);
            try {
                MongoBaseStore store = createCollatedStore(database);
                List<String> namespace = List.of("ws");
                store.put(namespace, "a", Map.of("content", "lower"));
                var point = store.get(namespace, "A");
                assertEquals(
                        point == null ? List.of() : List.of(point),
                        store.getMany(namespace, List.of("A")));
                assertNull(point);
                assertNull(store.get(List.of("WS"), "a"));
                assertEquals(List.of(), store.getMany(List.of("WS"), List.of("a")));
                assertEquals(List.of("a"), store.listKeys(namespace, "", 10, 0));
                assertEquals(List.of(), store.listKeys(List.of("WS"), "", 10, 0));
                assertEquals(
                        List.of(store.get(namespace, "a")), store.getMany(namespace, List.of("a")));
            } finally {
                database.drop();
            }
        }
    }

    @Test
    void mutationsDoNotChangeCaseAliasesWithACollectionCollation() {
        String databaseName =
                "agentscope_collation_writes_" + UUID.randomUUID().toString().replace("-", "");
        try (MongoClient client = MongoClients.create(System.getenv("AGENTSCOPE_TEST_MONGO_URL"))) {
            MongoDatabase database = client.getDatabase(databaseName);
            try {
                MongoBaseStore store = createCollatedStore(database);
                List<String> namespace = List.of("ws");
                store.put(namespace, "a", Map.of("content", "lower"));
                List<Document> lower = nativeDocuments(database);
                // The inherited _id index rejects aliases even when the update matches exactly.
                MongoWriteException keyConflict =
                        assertThrows(
                                MongoWriteException.class,
                                () -> store.put(namespace, "A", Map.of("content", "upper")));
                assertEquals(11000, keyConflict.getError().getCode());
                assertEquals(lower, nativeDocuments(database));
                MongoWriteException namespaceConflict =
                        assertThrows(
                                MongoWriteException.class,
                                () -> store.put(List.of("WS"), "a", Map.of("content", "other")));
                assertEquals(11000, namespaceConflict.getError().getCode());
                assertEquals(lower, nativeDocuments(database));
                assertEquals("lower", store.get(namespace, "a").value().get("content"));
                assertNull(store.get(namespace, "A"));
                assertNull(store.get(List.of("WS"), "a"));
                assertEquals(List.of("a"), store.listKeys(namespace, "", 10, 0));
                store.put(namespace, "b", Map.of("content", "keep"));
                List<Document> before = nativeDocuments(database);
                assertFalse(store.putIfVersion(namespace, "B", Map.of(), 1L));
                assertEquals(before, nativeDocuments(database));
                store.delete(namespace, "A");
                assertEquals(before, nativeDocuments(database));
                assertNull(store.get(namespace, "A"));
                assertEquals("lower", store.get(namespace, "a").value().get("content"));
                assertEquals("keep", store.get(namespace, "b").value().get("content"));
            } finally {
                database.drop();
            }
        }
    }

    @Test
    void compareAndSetDoesNotChangeKeyOrNamespaceAliasesWithACollectionCollation() {
        String databaseName =
                "agentscope_collation_cas_" + UUID.randomUUID().toString().replace("-", "");
        try (MongoClient client = MongoClients.create(System.getenv("AGENTSCOPE_TEST_MONGO_URL"))) {
            MongoDatabase database = client.getDatabase(databaseName);
            try {
                MongoBaseStore store = createCollatedStore(database);
                List<String> namespace = List.of("ws");
                store.put(namespace, "b", Map.of("content", "keep"));
                store.put(List.of("WS"), "c", Map.of("content", "other"));
                List<Document> before = nativeDocuments(database);

                assertFalse(store.putIfVersion(namespace, "B", Map.of("content", "alias"), 1L));
                assertEquals(before, nativeDocuments(database));
                assertFalse(store.putIfVersion(List.of("WS"), "b", Map.of("content", "alias"), 1L));
                assertEquals(before, nativeDocuments(database));

                assertFalse(store.putIfVersion(namespace, "B", Map.of("content", "upper"), 0L));
                assertEquals(before, nativeDocuments(database));
                assertFalse(store.putIfVersion(List.of("WS"), "b", Map.of("content", "other"), 0L));
                assertEquals(before, nativeDocuments(database));
                List<Document> otherNamespace =
                        nativeDocuments(database).stream()
                                .filter(doc -> !"ws\u001Fb".equals(doc.getString("_id")))
                                .toList();
                assertTrue(store.putIfVersion(namespace, "b", Map.of("content", "updated"), 1L));
                assertTrue(nativeDocuments(database).containsAll(otherNamespace));
                assertEquals("updated", store.get(namespace, "b").value().get("content"));
                assertEquals(2L, store.get(namespace, "b").version());
                List<Document> updated = nativeDocuments(database);
                assertFalse(store.putIfVersion(namespace, "b", Map.of("content", "stale"), 1L));
                assertEquals(updated, nativeDocuments(database));
            } finally {
                database.drop();
            }
        }
    }

    @Test
    void deleteDoesNotChangeKeyOrNamespaceAliasesWithACollectionCollation() {
        String databaseName =
                "agentscope_collation_delete_" + UUID.randomUUID().toString().replace("-", "");
        try (MongoClient client = MongoClients.create(System.getenv("AGENTSCOPE_TEST_MONGO_URL"))) {
            MongoDatabase database = client.getDatabase(databaseName);
            try {
                MongoBaseStore store = createCollatedStore(database);
                List<String> namespace = List.of("ws");
                store.put(namespace, "b", Map.of("content", "keep"));
                store.put(List.of("WS"), "c", Map.of("content", "other"));
                List<Document> before = nativeDocuments(database);

                store.delete(namespace, "B");
                assertEquals(before, nativeDocuments(database));
                store.delete(List.of("WS"), "b");
                assertEquals(before, nativeDocuments(database));

                List<Document> otherNamespace =
                        nativeDocuments(database).stream()
                                .filter(doc -> !"ws\u001Fb".equals(doc.getString("_id")))
                                .toList();
                store.delete(namespace, "b");
                assertEquals(otherNamespace, nativeDocuments(database));
                assertNull(store.get(namespace, "b"));
            } finally {
                database.drop();
            }
        }
    }

    @Test
    void searchUsesExactNamespaceAndBinaryKeyOrderWithACollectionCollation() {
        String databaseName =
                "agentscope_collation_search_" + UUID.randomUUID().toString().replace("-", "");
        try (MongoClient client = MongoClients.create(System.getenv("AGENTSCOPE_TEST_MONGO_URL"))) {
            MongoDatabase database = client.getDatabase(databaseName);
            try {
                MongoBaseStore store = createCollatedStore(database);
                List<String> namespace = List.of("ws");
                store.put(namespace, "a", Map.of("content", "lower"));
                assertEquals(List.of(), store.search(List.of("WS"), 10, 0));
                assertTrue(store.putIfVersion(namespace, "Z", Map.of("content", "upper"), 0L));
                assertTrue(store.putIfVersion(namespace, "b", Map.of("content", "lower b"), 0L));
                assertTrue(
                        store.putIfVersion(
                                List.of("WS"), "foreign", Map.of("content", "other"), 0L));
                assertEquals(
                        List.of("Z", "a", "b"),
                        store.search(namespace, 10, 0).stream().map(item -> item.key()).toList());
                assertEquals(List.of(store.get(namespace, "a")), store.search(namespace, 1, 1));
                assertEquals(List.of("Z", "a", "b"), store.listKeys(namespace, "", 10, 0));
                assertEquals(
                        List.of(store.get(List.of("WS"), "foreign")),
                        store.search(List.of("WS"), 10, 0));
            } finally {
                database.drop();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ws", "WS"})
    void oldCollatedCasMetadataDoesNotRenameThePointAddress(String casNamespace) {
        String name = "agentscope_legacy_cas_" + UUID.randomUUID().toString().replace("-", "");
        try (MongoClient client = MongoClients.create(System.getenv("AGENTSCOPE_TEST_MONGO_URL"))) {
            MongoDatabase database = client.getDatabase(name);
            try {
                createCollatedCollection(database);
                var collection = database.getCollection("store");
                collection.insertOne(storeDocument("ws\u001f", "Note"));
                // The old CAS matched _id under the collection collation and set both fields.
                var updated =
                        collection.findOneAndUpdate(
                                new Document("_id", casNamespace + "\u001fnote")
                                        .append("version", 1L),
                                new Document(
                                                "$set",
                                                new Document("namespace", casNamespace + "\u001f")
                                                        .append("key", "note"))
                                        .append("$inc", new Document("version", 1L)));
                assertEquals("ws\u001fNote", updated.getString("_id"));
                MongoBaseStore store = new MongoBaseStore(database, "store");
                var ns = List.of("ws");
                var point = store.get(ns, "Note");
                assertEquals(2, point.version());
                assertEquals(List.of("Note"), store.listKeys(ns, "N", 1, 0));
                assertEquals(List.of(), store.listKeys(ns, "n", 1, 0));
                assertEquals(
                        List.of(point, point), store.getMany(ns, List.of("Note", "note", "Note")));
                assertEquals(List.of(point), store.search(ns, 10, 0));
                assertEquals(List.of(), store.search(List.of("WS"), 10, 0));
            } finally {
                database.drop();
            }
        }
    }

    @Test
    void repeatedLongKeysDoNotInflateTheFindCommand() {
        String name = "agentscope_large_batch_" + UUID.randomUUID().toString().replace("-", "");
        try (var client = MongoClients.create(System.getenv("AGENTSCOPE_TEST_MONGO_URL"))) {
            var database = client.getDatabase(name);
            try {
                var store = new MongoBaseStore(database, "store");
                var ns = List.of("ws");
                String key = "k".repeat(32 * 1024);
                store.put(ns, key, Map.of("v", 1));
                var point = store.get(ns, key);
                var requested = Collections.nCopies(600, key);
                assertEquals(Collections.nCopies(600, point), store.getMany(ns, requested));
                var distinct = new ArrayList<String>();
                String prefix = "\u754c".repeat(20_000);
                for (int i = 0; i < 300; i++) {
                    distinct.add(prefix + i);
                }
                String last = distinct.get(distinct.size() - 1);
                store.put(ns, last, Map.of("v", 2));
                distinct.add(0, key);
                distinct.add(key);
                assertEquals(
                        List.of(point, store.get(ns, last), point), store.getMany(ns, distinct));
            } finally {
                database.drop();
            }
        }
    }

    private static MongoBaseStore createCollatedStore(MongoDatabase database) {
        createCollatedCollection(database);
        return new MongoBaseStore(database, "store");
    }

    private static void createCollatedCollection(MongoDatabase database) {
        database.createCollection(
                "store",
                new CreateCollectionOptions()
                        .collation(
                                Collation.builder()
                                        .locale("en")
                                        .collationStrength(CollationStrength.SECONDARY)
                                        .build()));
    }

    private static List<Document> nativeDocuments(MongoDatabase database) {
        return database.getCollection("store")
                .find()
                .collation(Collation.builder().locale("simple").build())
                .sort(Sorts.ascending("_id"))
                .into(new ArrayList<>());
    }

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
