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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mongodb.MongoCommandException;
import com.mongodb.MongoWriteException;
import com.mongodb.ServerAddress;
import com.mongodb.WriteError;
import com.mongodb.client.FindIterable;
import com.mongodb.client.ListIndexesIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import com.mongodb.client.model.DeleteOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.result.DeleteResult;
import com.mongodb.client.result.UpdateResult;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.mockito.stubbing.Answer;

class MongoBaseStoreTest {

    @Mock private MongoDatabase mongoDatabase;
    @Mock private MongoCollection<Document> collection;

    @SuppressWarnings("rawtypes")
    @Mock
    private FindIterable findIterable;

    private AutoCloseable mocks;
    private MongoBaseStore store;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        mocks = MockitoAnnotations.openMocks(this);
        when(mongoDatabase.getCollection(anyString())).thenReturn(collection);
        mockIndexes(new Document("name", "_id_"));

        when(collection.find(any(Bson.class))).thenReturn(findIterable);
        when(findIterable.collation(any())).thenReturn(findIterable);
        when(findIterable.projection(any())).thenReturn(findIterable);
        when(findIterable.sort(any())).thenReturn(findIterable);
        when(findIterable.skip(anyInt())).thenReturn(findIterable);
        when(findIterable.limit(anyInt())).thenReturn(findIterable);
        when(findIterable.first()).thenReturn(null);
        when(findIterable.into(any())).thenReturn(new ArrayList<>());

        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.wasAcknowledged()).thenReturn(true);
        when(collection.updateOne(any(Bson.class), any(Bson.class), any()))
                .thenReturn(updateResult);
        when(collection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(updateResult);

        DeleteResult deleteResult = mock(DeleteResult.class);
        when(deleteResult.wasAcknowledged()).thenReturn(true);
        when(collection.deleteOne(any(Bson.class), any(DeleteOptions.class)))
                .thenReturn(deleteResult);

        store = new MongoBaseStore(mongoDatabase, "test_base");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (mocks != null) {
            mocks.close();
        }
    }

    @Test
    void constructorCreatesStore() {
        assertNotNull(store);
        verify(mongoDatabase).getCollection("test_base");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void simpleCollectionsDoNotGetRedundantIndexes(boolean explicitCollation) {
        Document idIndex = new Document("name", "_id_");
        if (explicitCollation) {
            idIndex.append("collation", new Document("locale", "simple"));
        }
        mockIndexes(idIndex);
        clearInvocations(collection);

        new MongoBaseStore(mongoDatabase, "test_base");

        verify(collection).listIndexes();
        verify(collection).createIndex(any(Bson.class), any(IndexOptions.class));
        verify(collection, never()).dropIndex(anyString());
    }

    @Test
    void nonSimpleCollectionsGetANonUniqueBinaryAddressIndex() {
        mockIndexes(
                new Document("name", "namespace_1_key_1"),
                new Document("name", "_id_")
                        .append("collation", new Document("locale", "en").append("strength", 2)));
        clearInvocations(collection);

        new MongoBaseStore(mongoDatabase, "test_base");

        ArgumentCaptor<Bson> keys = ArgumentCaptor.forClass(Bson.class);
        ArgumentCaptor<IndexOptions> options = ArgumentCaptor.forClass(IndexOptions.class);
        InOrder order = inOrder(collection);
        order.verify(collection).createIndex(keys.capture(), options.capture());
        order.verify(collection).listIndexes();
        order.verify(collection).createIndex(keys.capture(), options.capture());
        assertEquals(
                List.of(
                        new Document("namespace", 1).append("key", 1),
                        new Document("_id", 1).append("namespace", 1)),
                keys.getAllValues().stream()
                        .map(key -> Document.parse(key.toBsonDocument().toJson()))
                        .toList());
        assertNull(options.getAllValues().get(0).getCollation());
        var auxiliary = options.getAllValues().get(1);
        assertEquals("store_simple_id_namespace", auxiliary.getName());
        assertEquals("simple", auxiliary.getCollation().getLocale());
        assertFalse(auxiliary.isUnique());
        verify(collection, never()).dropIndex(anyString());
        verify(collection, never()).dropIndex(any(Bson.class));
    }

    @Test
    void auxiliaryIndexConflictsFailWithoutMigration() {
        String indexName = "store_simple_id_namespace";
        mockIndexes(
                new Document("name", "_id_")
                        .append("collation", new Document("locale", "en").append("strength", 2)));
        MongoCommandException conflict =
                new MongoCommandException(
                        new BsonDocument("code", new BsonInt32(85))
                                .append("errmsg", new BsonString("IndexOptionsConflict")),
                        new ServerAddress());
        when(collection.createIndex(any(Bson.class), any(IndexOptions.class)))
                .thenAnswer(
                        invocation -> {
                            IndexOptions options = invocation.getArgument(1);
                            if (indexName.equals(options.getName())) {
                                throw conflict;
                            }
                            return options.getName();
                        });

        assertSame(
                conflict,
                assertThrows(
                        MongoCommandException.class,
                        () -> new MongoBaseStore(mongoDatabase, "test_base")));
        verify(collection, never()).dropIndex(anyString());
        verify(collection, never()).dropIndex(any(Bson.class));
    }

    @Test
    void indexMetadataFailuresAreNotIgnored() {
        MongoCommandException denied =
                new MongoCommandException(
                        new BsonDocument("code", new BsonInt32(13))
                                .append("errmsg", new BsonString("Unauthorized")),
                        new ServerAddress());
        when(collection.listIndexes()).thenThrow(denied);

        assertSame(
                denied,
                assertThrows(
                        MongoCommandException.class,
                        () -> new MongoBaseStore(mongoDatabase, "test_base")));
    }

    @Test
    void missingIdIndexMetadataFailsExplicitly() {
        mockIndexes(new Document("name", "namespace_1_key_1"));

        assertThrows(
                IllegalStateException.class, () -> new MongoBaseStore(mongoDatabase, "test_base"));
    }

    @SuppressWarnings("unchecked")
    private void mockIndexes(Document... metadata) {
        ListIndexesIterable<Document> indexes = mock(ListIndexesIterable.class);
        when(collection.listIndexes()).thenReturn(indexes);
        when(indexes.iterator())
                .thenAnswer(
                        invocation -> {
                            var iterator = Arrays.asList(metadata).iterator();
                            MongoCursor<Document> cursor = mock(MongoCursor.class);
                            when(cursor.hasNext()).thenAnswer(ignored -> iterator.hasNext());
                            when(cursor.next()).thenAnswer(ignored -> iterator.next());
                            return cursor;
                        });
    }

    @Test
    void getReturnsNullWhenNotFound() {
        StoreItem item = store.get(List.of("ns"), "key");
        assertNull(item);
        ArgumentCaptor<Collation> collation = ArgumentCaptor.forClass(Collation.class);
        verify(findIterable).collation(collation.capture());
        assertEquals("simple", collation.getValue().getLocale());
    }

    @Test
    void getReturnsItemWhenFound() {
        Document doc =
                new Document()
                        .append("key", "mykey")
                        .append("value", new Document("data", "hello"))
                        .append("version", 3L);
        when(findIterable.first()).thenReturn(doc);

        StoreItem item = store.get(List.of("ns"), "mykey");
        assertNotNull(item);
        assertEquals("mykey", item.key());
        assertEquals(3L, item.version());
        assertEquals("hello", item.value().get("data"));
    }

    @Test
    void putStoresItem() {
        store.put(List.of("ns"), "key", Map.of("data", "value"));
        ArgumentCaptor<UpdateOptions> options = ArgumentCaptor.forClass(UpdateOptions.class);
        verify(collection).updateOne(any(Bson.class), any(Bson.class), options.capture());
        assertTrue(options.getValue().isUpsert());
        assertNotNull(options.getValue().getCollation());
        assertEquals("simple", options.getValue().getCollation().getLocale());
    }

    @Test
    void putRetriesOnDuplicateKey() {
        // First upsert hits a concurrent first-insert duplicate key; retry succeeds as an update.
        WriteError writeError =
                new WriteError(11000, "E11000 duplicate key error", new BsonDocument());
        UpdateResult updateResult = mock(UpdateResult.class);
        when(collection.updateOne(any(Bson.class), any(Bson.class), any()))
                .thenThrow(new MongoWriteException(writeError, new ServerAddress()))
                .thenReturn(updateResult);

        store.put(List.of("ns"), "key", Map.of("data", "v"));

        verify(collection, times(2)).updateOne(any(Bson.class), any(Bson.class), any());
    }

    @Test
    void putRetriesOnDuplicateKeyCommandException() {
        // Some MongoDB driver versions throw MongoCommandException instead of MongoWriteException
        // for duplicate-key errors; verify the retry logic handles both.
        BsonDocument response = new BsonDocument();
        response.append("code", new BsonInt32(11000));
        response.append("errmsg", new BsonString("E11000 duplicate key error"));
        UpdateResult updateResult = mock(UpdateResult.class);
        when(collection.updateOne(any(Bson.class), any(Bson.class), any()))
                .thenThrow(new MongoCommandException(response, new ServerAddress()))
                .thenReturn(updateResult);

        store.put(List.of("ns"), "key", Map.of("data", "v"));

        verify(collection, times(2)).updateOne(any(Bson.class), any(Bson.class), any());
    }

    @Test
    void putIfVersionReturnsFalseWhenVersionMismatch() {
        // findOneAndUpdate returns null when version filter doesn't match
        when(collection.findOneAndUpdate(
                        any(Bson.class), any(Bson.class), any(FindOneAndUpdateOptions.class)))
                .thenReturn(null);

        boolean result = store.putIfVersion(List.of("ns"), "key", Map.of("data", "v"), 5L);

        assertFalse(result);
        ArgumentCaptor<FindOneAndUpdateOptions> options =
                ArgumentCaptor.forClass(FindOneAndUpdateOptions.class);
        verify(collection).findOneAndUpdate(any(Bson.class), any(Bson.class), options.capture());
        assertNotNull(options.getValue().getCollation());
        assertEquals("simple", options.getValue().getCollation().getLocale());
        assertEquals(ReturnDocument.AFTER, options.getValue().getReturnDocument());
    }

    @Test
    void putIfVersionZeroCreatesWhenAbsent() {
        // insertOne succeeds -> new document created
        boolean result = store.putIfVersion(List.of("ns"), "key", Map.of("data", "v"), 0L);

        assertTrue(result);
        verify(collection).insertOne(any(Document.class));
    }

    @Test
    void putIfVersionZeroReturnsFalseWhenAlreadyExists() {
        // insertOne throws E11000 duplicate key -> document already exists
        WriteError writeError =
                new WriteError(11000, "E11000 duplicate key error", new BsonDocument());
        doThrow(new MongoWriteException(writeError, new ServerAddress()))
                .when(collection)
                .insertOne(any(Document.class));

        boolean result = store.putIfVersion(List.of("ns"), "key", Map.of("data", "v"), 0L);

        assertFalse(result);
    }

    @Test
    void putIfVersionZeroReturnsFalseOnCommandException() {
        // Some MongoDB driver versions throw MongoCommandException for duplicate key
        BsonDocument response = new BsonDocument();
        response.append("code", new BsonInt32(11000));
        response.append("errmsg", new BsonString("E11000 duplicate key error"));
        doThrow(new MongoCommandException(response, new ServerAddress()))
                .when(collection)
                .insertOne(any(Document.class));

        boolean result = store.putIfVersion(List.of("ns"), "key", Map.of("data", "v"), 0L);

        assertFalse(result);
    }

    @Test
    void putIfVersionZeroPropagatesNonDuplicateKeyError() {
        // insertOne throws a non-duplicate-key error -> should propagate
        WriteError writeError = new WriteError(12345, "some other error", new BsonDocument());
        doThrow(new MongoWriteException(writeError, new ServerAddress()))
                .when(collection)
                .insertOne(any(Document.class));

        assertThrows(
                MongoWriteException.class,
                () -> store.putIfVersion(List.of("ns"), "key", Map.of("data", "v"), 0L));
    }

    @Test
    void putIfVersionSuccessWhenVersionMatches() {
        // findOneAndUpdate returns doc with new version = expectedVersion + 1
        when(collection.findOneAndUpdate(
                        any(Bson.class), any(Bson.class), any(FindOneAndUpdateOptions.class)))
                .thenReturn(new Document("_id", "ns\0key").append("version", 3L));

        boolean result = store.putIfVersion(List.of("ns"), "key", Map.of("data", "v"), 2L);

        assertTrue(result);
    }

    @Test
    void searchReturnsEmptyList() {
        List<StoreItem> items = store.search(List.of("ns"), 10, 0);
        assertTrue(items.isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchReturnsItems() {
        Document doc1 =
                new Document()
                        .append("_id", "ns\u001fa")
                        .append("value", new Document("x", "1"))
                        .append("version", 1L);
        Document doc2 =
                new Document()
                        .append("_id", "ns\u001fb")
                        .append("value", new Document("x", "2"))
                        .append("version", 2L);
        ArrayList<Document> docs = new ArrayList<>(List.of(doc1, doc2));
        when(findIterable.into(any())).thenReturn(docs);

        List<StoreItem> items = store.search(List.of("ns"), 10, 0);
        assertEquals(2, items.size());
        assertEquals("a", items.get(0).key());
        assertEquals("b", items.get(1).key());

        // One namespace, exact match: a child namespace must not leak into the page.
        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(collection).find(filter.capture());
        String rendered = filter.getValue().toBsonDocument().toJson();
        assertTrue(rendered.contains("\"namespace\""), rendered);
        assertFalse(rendered.contains("$gte"), rendered);
        ArgumentCaptor<Collation> collation = ArgumentCaptor.forClass(Collation.class);
        verify(findIterable).collation(collation.capture());
        assertEquals("simple", collation.getValue().getLocale());
    }

    @Test
    void listKeysReturnsKeysFromIdPrefixRange() {
        ArrayList<Document> docs =
                new ArrayList<>(
                        List.of(
                                new Document("_id", "ws\u001f/memory/a.md"),
                                new Document("_id", "ws\u001f/memory/b.md")));
        when(findIterable.into(any())).thenReturn(docs);

        List<String> keys = store.listKeys(List.of("ws"), "/memory/", 100, 0);

        assertEquals(List.of("/memory/a.md", "/memory/b.md"), keys);
    }

    @ParameterizedTest
    @MethodSource("listKeysPrefixBounds")
    void listKeysUsesExactUtf8PrefixRange(
            List<String> namespace, String namespacePath, String prefix, String upper) {
        store.listKeys(namespace, prefix, 10, 0);

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(collection).find(filter.capture());
        Bson namespaceFilter = Filters.eq("namespace", namespacePath);
        Bson lower = Filters.gte("_id", namespacePath + (prefix == null ? "" : prefix));
        Bson expected =
                upper == null
                        ? Filters.and(namespaceFilter, lower)
                        : Filters.and(namespaceFilter, lower, Filters.lt("_id", upper));
        assertEquals(expected.toBsonDocument(), filter.getValue().toBsonDocument());

        ArgumentCaptor<Collation> collation = ArgumentCaptor.forClass(Collation.class);
        verify(findIterable).collation(collation.capture());
        assertEquals("simple", collation.getValue().getLocale());
    }

    private static Stream<Arguments> listKeysPrefixBounds() {
        String max = "\uDBFF\uDFFF";
        List<String> ns = List.of("ws");
        String nsPath = "ws\u001F";
        return Stream.of(
                Arguments.of(ns, nsPath, "/memory/", nsPath + "/memory0"),
                Arguments.of(ns, nsPath, "/memory/" + max + max, nsPath + "/memory0"),
                Arguments.of(ns, nsPath, "\uD7FF", nsPath + "\uE000"),
                Arguments.of(ns, nsPath, "\uFFFF", nsPath + "\uD800\uDC00"),
                Arguments.of(ns, nsPath, "\uD800\uDC00", nsPath + "\uD800\uDC01"),
                Arguments.of(ns, nsPath, max, "ws "),
                Arguments.of(List.of(), "\u001F", "", " "),
                Arguments.of(List.of(""), "", max + max, null),
                Arguments.of(List.of(""), "", "", null),
                Arguments.of(List.of(""), "", null, null));
    }

    @Test
    void getManyUsesExactNamespaceAndIds() {
        store.getMany(List.of("ws", "session"), List.of("a", "B"));

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(collection).find(filter.capture());
        String nsPath = "ws\u001Fsession\u001F";
        Bson expected = Filters.in("_id", List.of(nsPath + "a", nsPath + "B"));
        assertEquals(expected.toBsonDocument(), filter.getValue().toBsonDocument());

        ArgumentCaptor<Collation> collation = ArgumentCaptor.forClass(Collation.class);
        verify(findIterable).collation(collation.capture());
        assertEquals("simple", collation.getValue().getLocale());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "\u001F")
    void getManyRejectsInvalidKeyBeforeQuery(String key) {
        assertThrows(
                IllegalArgumentException.class,
                () -> store.getMany(List.of("ws"), Arrays.asList("valid", key)));
        verify(collection, never()).find(any(Bson.class));
    }

    @Test
    void getManyPreservesOrderAndDuplicatesAndSkipsMissing() {
        ArrayList<Document> docs =
                new ArrayList<>(
                        List.of(
                                new Document("_id", "ws\u001fa")
                                        .append("value", new Document("x", "1"))
                                        .append("version", 3L),
                                new Document("_id", "ws\u001fb")
                                        .append("value", new Document("x", "2"))
                                        .append("version", 4L)));
        when(findIterable.into(any())).thenReturn(docs);

        List<StoreItem> items = store.getMany(List.of("ws"), List.of("b", "missing", "a", "b"));

        assertEquals(List.of("b", "a", "b"), items.stream().map(StoreItem::key).toList());
        assertEquals(4L, items.get(0).version());
    }

    @Test
    void getManyBoundsAndDeduplicatesWireRequests() {
        var keys = new ArrayList<String>();
        for (int i = 0; i < 1001; i++) {
            keys.add("k" + i);
            keys.add("k" + i);
        }
        store.getMany(List.of("ns"), keys);
        var filter = ArgumentCaptor.forClass(Bson.class);
        verify(collection, times(3)).find(filter.capture());
        int transmitted = 0;
        for (var batch : filter.getAllValues()) {
            var ids = batch.toBsonDocument().getDocument("_id").getArray("$in");
            assertTrue(ids.size() <= 500);
            transmitted += ids.size();
        }
        assertEquals(1001, transmitted);
    }

    @Test
    void deleteRemovesItem() {
        store.delete(List.of("ns"), "key");
        ArgumentCaptor<DeleteOptions> options = ArgumentCaptor.forClass(DeleteOptions.class);
        verify(collection).deleteOne(any(Bson.class), options.capture());
        assertEquals("simple", options.getValue().getCollation().getLocale());
    }

    @Test
    void rejectsNullMongoDatabase() {
        assertThrows(NullPointerException.class, () -> new MongoBaseStore(null, "test"));
    }

    // ────────────────── Key escaping tests ──────────────────

    private Bson captureUpdateBson(Map<String, Object> value) {
        Bson[] captured = new Bson[1];
        doAnswer(
                        (Answer<Void>)
                                inv -> {
                                    captured[0] = inv.getArgument(1);
                                    return null;
                                })
                .when(collection)
                .updateOne(any(Bson.class), any(Bson.class), any());
        store.put(List.of("ns"), "k", value);
        return captured[0];
    }

    @Test
    void putEscapesDotInValueKeys() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("a.b", "val");
        Bson update = captureUpdateBson(value);
        String rendered = update.toString();
        // "a.b" → "a\Eb" (dot replaced by \E)
        assertTrue(rendered.contains("a\\Eb"), "Dot should be escaped: " + rendered);
    }

    @Test
    void putEscapesDollarInValueKeys() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("$meta", "val");
        Bson update = captureUpdateBson(value);
        String rendered = update.toString();
        // "$meta" → "\$meta" (dollar prefixed by backslash)
        assertTrue(rendered.contains("\\$meta"), "Dollar should be escaped: " + rendered);
    }

    @Test
    void putEscapesBackslashInValueKeys() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("a\\b", "val");
        Bson update = captureUpdateBson(value);
        String rendered = update.toString();
        // "a\b" → "a\\b" (backslash doubled)
        assertTrue(rendered.contains("a\\\\b"), "Backslash should be escaped: " + rendered);
    }

    @Test
    @SuppressWarnings("unchecked")
    void getUnescapesKeysRoundTrip() {
        // Simulate stored document with escaped keys: "a.b" stored as "a\Eb"
        Document escapedValue = new Document("a\\Eb", "hello").append("\\$field", "world");
        Document doc =
                new Document()
                        .append("key", "k")
                        .append("value", escapedValue)
                        .append("version", 1L);
        reset(collection, findIterable);
        mockIndexes(new Document("name", "_id_"));
        when(collection.createIndex(any(Bson.class), any())).thenReturn("_id_");
        when(collection.find(any(Bson.class))).thenReturn(findIterable);
        when(findIterable.collation(any())).thenReturn(findIterable);
        when(findIterable.projection(any())).thenReturn(findIterable);
        when(findIterable.first()).thenReturn(doc);
        when(collection.updateOne(any(Bson.class), any(Bson.class), any()))
                .thenReturn(mock(UpdateResult.class));
        when(collection.deleteOne(any(Bson.class), any(DeleteOptions.class)))
                .thenReturn(mock(DeleteResult.class));

        MongoBaseStore freshStore = new MongoBaseStore(mongoDatabase, "test_base");
        StoreItem item = freshStore.get(List.of("ns"), "k");
        assertNotNull(item, "Item should be found");
        assertEquals("hello", item.value().get("a.b"), "Escaped key should be unescaped on read");
        assertEquals("world", item.value().get("$field"), "Escaped dollar should be unescaped");
    }

    @Test
    void putEscapesNestedMapKeys() {
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("inner.key", "deep");
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("outer", nested);
        Bson update = captureUpdateBson(value);
        String rendered = update.toString();
        // "inner.key" → "inner\Ekey"
        assertTrue(rendered.contains("inner\\Ekey"), "Nested keys should be escaped: " + rendered);
    }

    @Test
    void putEscapesNullCharacterInValueKeys() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("a\0b", "val");
        Bson update = captureUpdateBson(value);
        String rendered = update.toString();
        // "a\0b" → "a\Nb" (null character replaced by \N)
        assertTrue(rendered.contains("a\\Nb"), "Null character should be escaped: " + rendered);
    }

    @Test
    void putSerializesJavaTimeTypes() {
        // The shared JsonCodec registers JavaTimeModule; a bare `new ObjectMapper()` would throw
        // InvalidDefinitionException when converting java.time types. With JavaTimeModule,
        // Instant serializes as epoch seconds (WRITE_DATES_AS_TIMESTAMPS defaults to true).
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("timestamp", Instant.parse("2026-09-10T10:00:00Z"));
        Bson update = captureUpdateBson(value);
        assertNotNull(update);
        assertTrue(
                update.toString().contains("1789034400"),
                "JavaTimeModule should serialize Instant: " + update);
    }
}
