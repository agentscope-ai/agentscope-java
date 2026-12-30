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

import com.fasterxml.jackson.core.type.TypeReference;
import com.mongodb.MongoCommandException;
import com.mongodb.MongoWriteException;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Collation;
import com.mongodb.client.model.DeleteOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Projections;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import io.agentscope.core.util.JsonCodec;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.mongodb.MongoIndexUtils;
import io.agentscope.extensions.mongodb.MongoKeyEscaper;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.bson.Document;
import org.bson.conversions.Bson;

/**
 * MongoDB-backed implementation of {@link BaseStore}.
 *
 * <p>Each item is stored as a separate MongoDB document. Namespace paths and keys are encoded
 * into a compound {@code _id} for uniqueness, using {@code \\u001F} (ASCII Unit Separator) as
 * the segment delimiter. A range on this immutable address provides binary prefix ordering.
 *
 * <p>Supports optimistic concurrency via a {@code version} field. Value serialization uses
 * {@link JsonCodec#convertValue} to avoid an intermediate JSON string round-trip.
 *
 * <p>Address comparisons use simple (binary) collation, independently of the collection default.
 * Existing non-simple unique indexes may still reject case aliases; the collation overrides do
 * not migrate stored data. A non-simple collection needs an auxiliary simple index on the
 * immutable address. Conflicts on that index fail initialization; the existing namespace/key
 * index retains its normal migration policy.
 */
public class MongoBaseStore implements BaseStore {

    private static final String FIELD_ID = "_id";
    private static final String FIELD_KEY = "key";
    private static final String FIELD_NAMESPACE = "namespace";
    private static final String FIELD_VALUE = "value";
    private static final String FIELD_VERSION = "version";

    private static final Collation SIMPLE_COLLATION = Collation.builder().locale("simple").build();
    private static final int MAX_BATCH_IDS = 500;
    private static final int BATCH_BYTE_BUDGET = 8 * 1024 * 1024;

    static final char NS_SEPARATOR = '\u001F';

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final MongoCollection<Document> collection;
    private final JsonCodec codec;
    private final boolean collatedCollection;

    /**
     * Creates a new instance using the shared {@link JsonUtils#getJsonCodec()}.
     *
     * @param database       the MongoDB database
     * @param collectionName the collection name
     */
    public MongoBaseStore(MongoDatabase database, String collectionName) {
        this(database, collectionName, JsonUtils.getJsonCodec());
    }

    /**
     * Creates a new instance with a custom {@link JsonCodec}.
     *
     * @param database       the MongoDB database
     * @param collectionName the collection name
     * @param codec          JSON codec for serializing values
     */
    public MongoBaseStore(MongoDatabase database, String collectionName, JsonCodec codec) {
        Objects.requireNonNull(database, "database");
        Objects.requireNonNull(collectionName, "collectionName");
        this.collection = database.getCollection(collectionName);
        this.codec = codec;
        this.collatedCollection = ensureIndexes();
    }

    @Override
    public StoreItem get(List<String> namespace, String key) {
        validateKey(key);
        String id = itemDocId(namespace, key);
        Document doc =
                collection
                        .find(Filters.eq(id))
                        .collation(SIMPLE_COLLATION)
                        .projection(Projections.include(FIELD_VALUE, FIELD_VERSION))
                        .first();
        if (doc == null) {
            return null;
        }
        return toItem(key, doc);
    }

    @Override
    public void put(List<String> namespace, String key, Map<String, Object> value) {
        validateKey(key);
        String id = itemDocId(namespace, key);
        String nsKey = namespacePath(namespace);
        Document valueDoc = toDocument(value);
        Bson setFields =
                Updates.combine(Updates.set(FIELD_VALUE, valueDoc), Updates.inc(FIELD_VERSION, 1L));
        Bson setOnInsert =
                Updates.combine(
                        Updates.setOnInsert(FIELD_ID, id),
                        Updates.setOnInsert(FIELD_KEY, key),
                        Updates.setOnInsert(FIELD_NAMESPACE, nsKey));
        // Retry a concurrent first insert once so the loser can update the existing _id.
        // A conflict from a non-simple unique index remains a duplicate-key error on retry.
        int attempt = 0;
        while (true) {
            try {
                collection.updateOne(
                        Filters.eq(id), Updates.combine(setFields, setOnInsert), upsert());
                return;
            } catch (MongoWriteException e) {
                if (e.getError().getCode() != 11000 || attempt > 0) {
                    throw e;
                }
            } catch (MongoCommandException e) {
                if (e.getErrorCode() != 11000 || attempt > 0) {
                    throw e;
                }
            }
            attempt++;
        }
    }

    @Override
    public boolean supportsAtomicJournalStorage() {
        return true;
    }

    @Override
    public boolean putIfVersion(
            List<String> namespace, String key, Map<String, Object> value, long expectedVersion) {
        validateKey(key);
        String id = itemDocId(namespace, key);
        String nsKey = namespacePath(namespace);
        Document valueDoc = toDocument(value);

        Document result;
        if (expectedVersion == 0) {
            Document doc =
                    new Document(FIELD_ID, id)
                            .append(FIELD_VALUE, valueDoc)
                            .append(FIELD_KEY, key)
                            .append(FIELD_NAMESPACE, nsKey)
                            .append(FIELD_VERSION, 1L);
            try {
                collection.insertOne(doc);
                return true;
            } catch (MongoWriteException e) {
                if (e.getError().getCode() == 11000) {
                    return false;
                }
                throw e;
            } catch (MongoCommandException e) {
                if (e.getErrorCode() == 11000) {
                    return false;
                }
                throw e;
            }
        } else {
            Bson filter = Filters.and(Filters.eq(id), Filters.eq(FIELD_VERSION, expectedVersion));
            Bson update =
                    Updates.combine(
                            Updates.set(FIELD_VALUE, valueDoc),
                            Updates.set(FIELD_KEY, key),
                            Updates.set(FIELD_NAMESPACE, nsKey),
                            Updates.inc(FIELD_VERSION, 1L));
            result =
                    collection.findOneAndUpdate(
                            filter,
                            update,
                            new FindOneAndUpdateOptions()
                                    .collation(SIMPLE_COLLATION)
                                    .returnDocument(ReturnDocument.AFTER));
        }

        return result != null;
    }

    /**
     * Searches for items in one namespace, by key order.
     *
     * <p>The namespace is matched exactly, so a child namespace is a different container and does
     * not leak into the result. Sorting by {@code key} can use the {@code (namespace, key)} index
     * when its collation matches.
     */
    @Override
    public List<StoreItem> search(List<String> namespace, int limit, int offset) {
        if (limit <= 0) {
            return List.of();
        }
        String nsKey = namespacePath(namespace);
        List<Document> docs =
                findPage(nsKey, null, limit, offset)
                        .projection(Projections.include(FIELD_ID, FIELD_VALUE, FIELD_VERSION))
                        .into(new ArrayList<>());
        List<StoreItem> result = new ArrayList<>(docs.size());
        for (Document doc : docs) {
            String key = doc.getString(FIELD_ID).substring(nsKey.length());
            result.add(toItem(key, doc));
        }
        return result;
    }

    @Override
    public boolean supportsNativeKeyListing() {
        return true;
    }

    @Override
    public List<String> listKeys(List<String> namespace, String prefix, int limit, int offset) {
        if (limit <= 0) {
            return List.of();
        }
        String nsKey = namespacePath(namespace);
        List<Document> docs =
                findPage(nsKey, prefix == null ? "" : prefix, limit, offset)
                        .projection(Projections.include(FIELD_ID))
                        .into(new ArrayList<>());
        return docs.stream().map(doc -> doc.getString(FIELD_ID).substring(nsKey.length())).toList();
    }

    private FindIterable<Document> findPage(String nsKey, String prefix, int limit, int offset) {
        Bson scope = Filters.eq(FIELD_NAMESPACE, nsKey);
        String sort = FIELD_KEY;
        if (collatedCollection || prefix != null) {
            String start = nsKey + (prefix == null ? "" : prefix);
            String end = prefixUpperBound(start);
            if (collatedCollection) {
                // Old collated CAS updates could change both address fields, but never _id.
                // Exclude descendants by checking for another delimiter after the namespace.
                var nextSeparator =
                        new Document(
                                "$indexOfBytes",
                                List.of(
                                        "$_id",
                                        String.valueOf(NS_SEPARATOR),
                                        nsKey.getBytes(StandardCharsets.UTF_8).length));
                scope = Filters.expr(new Document("$eq", List.of(nextSeparator, -1)));
            }
            Bson lower = Filters.gte(FIELD_ID, start);
            scope =
                    end == null
                            ? Filters.and(scope, lower)
                            : Filters.and(scope, lower, Filters.lt(FIELD_ID, end));
            sort = FIELD_ID;
        }
        return collection
                .find(scope)
                .collation(SIMPLE_COLLATION)
                .sort(Sorts.ascending(sort))
                .skip(Math.max(offset, 0))
                .limit(limit);
    }

    @Override
    public List<StoreItem> getMany(List<String> namespace, List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        String nsKey = namespacePath(namespace);
        var distinct = new LinkedHashSet<String>();
        for (String key : keys) {
            validateKey(key);
            distinct.add(key);
        }
        Map<String, StoreItem> found = new HashMap<>();
        List<String> ids = new ArrayList<>();
        long bytes = 0;
        for (String key : distinct) {
            String id = nsKey + key;
            // Upper bound for UTF-8 plus BSON element overhead. Leave room for command metadata.
            long size = 3L * id.length() + 16;
            if (!ids.isEmpty()
                    && (ids.size() == MAX_BATCH_IDS || bytes + size > BATCH_BYTE_BUDGET)) {
                readIds(nsKey, ids, found);
                ids = new ArrayList<>();
                bytes = 0;
            }
            ids.add(id);
            bytes += size;
        }
        readIds(nsKey, ids, found);
        List<StoreItem> result = new ArrayList<>(keys.size());
        for (String key : keys) {
            StoreItem item = found.get(key);
            if (item != null) {
                result.add(item);
            }
        }
        return result;
    }

    @Override
    public void delete(List<String> namespace, String key) {
        validateKey(key);
        String id = itemDocId(namespace, key);
        collection.deleteOne(Filters.eq(id), new DeleteOptions().collation(SIMPLE_COLLATION));
    }

    // ────────────────── Internal Helpers ──────────────────

    private void readIds(String nsKey, List<String> ids, Map<String, StoreItem> found) {
        var docs =
                collection
                        .find(Filters.in(FIELD_ID, ids))
                        .collation(SIMPLE_COLLATION)
                        .projection(Projections.include(FIELD_ID, FIELD_VALUE, FIELD_VERSION))
                        .into(new ArrayList<>());
        for (Document doc : docs) {
            String key = doc.getString(FIELD_ID).substring(nsKey.length());
            found.put(key, toItem(key, doc));
        }
    }

    private StoreItem toItem(String key, Document doc) {
        long version = doc.containsKey(FIELD_VERSION) ? doc.getLong(FIELD_VERSION) : 0L;
        return new StoreItem(key, parseValue(doc.get(FIELD_VALUE)), version);
    }

    private boolean ensureIndexes() {
        MongoIndexUtils.createIndexWithMigration(
                collection,
                Indexes.compoundIndex(
                        Indexes.ascending(FIELD_NAMESPACE), Indexes.ascending(FIELD_KEY)),
                new IndexOptions());
        try (MongoCursor<Document> indexes = collection.listIndexes().iterator()) {
            while (indexes.hasNext()) {
                Document index = indexes.next();
                if (!"_id_".equals(index.getString("name"))) {
                    continue;
                }
                Document collation = index.get("collation", Document.class);
                if (collation != null && !"simple".equals(collation.getString("locale"))) {
                    // A compound pattern avoids _id index restrictions. Do not migrate conflicts.
                    collection.createIndex(
                            Indexes.ascending(FIELD_ID, FIELD_NAMESPACE),
                            new IndexOptions()
                                    .name("store_simple_id_namespace")
                                    .collation(SIMPLE_COLLATION));
                    return true;
                }
                return false;
            }
        }
        throw new IllegalStateException(
                "Cannot determine store collection collation: missing _id_ index");
    }

    private static void validateKey(String key) {
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("key must not be null or empty");
        }
        if (key.indexOf(NS_SEPARATOR) >= 0) {
            throw new IllegalArgumentException("key must not contain the unit separator (0x1F)");
        }
    }

    private static String itemDocId(List<String> namespace, String key) {
        return namespacePath(namespace) + key;
    }

    /** Finds the first UTF-8 bytewise string after the entire prefix range, if one exists. */
    private static String prefixUpperBound(String prefix) {
        for (int end = prefix.length(); end > 0; ) {
            int codePoint = prefix.codePointBefore(end);
            end -= Character.charCount(codePoint);
            if (codePoint == Character.MAX_CODE_POINT) {
                continue;
            }
            int next = codePoint + 1;
            if (next == Character.MIN_SURROGATE) {
                next = Character.MAX_SURROGATE + 1;
            }
            return new StringBuilder(end + 2)
                    .append(prefix, 0, end)
                    .appendCodePoint(next)
                    .toString();
        }
        return null;
    }

    /**
     * Encodes a namespace path. Every segment is followed by the ASCII unit separator (0x1F).
     * Historically the root namespace and one empty segment shared the same encoding. Keep that
     * address for the root so existing documents remain readable. The singleton empty segment
     * uses the empty encoding, which no historical namespace could produce.
     *
     * @throws NullPointerException if namespace is null
     * @throws IllegalArgumentException if any segment is null or contains the separator char
     */
    private static String namespacePath(List<String> namespace) {
        Objects.requireNonNull(namespace, "namespace must not be null");
        if (namespace.isEmpty()) {
            return String.valueOf(NS_SEPARATOR);
        }
        if (namespace.size() == 1 && "".equals(namespace.get(0))) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String segment : namespace) {
            if (segment == null) {
                throw new IllegalArgumentException("namespace segment must not be null");
            }
            if (segment.indexOf(NS_SEPARATOR) >= 0) {
                throw new IllegalArgumentException(
                        "namespace segment must not contain the unit separator (0x1F)");
            }
            sb.append(segment).append(NS_SEPARATOR);
        }
        return sb.toString();
    }

    private Document toDocument(Map<String, Object> value) {
        Map<String, Object> map = codec.convertValue(value == null ? Map.of() : value, MAP_TYPE);
        return new Document(MongoKeyEscaper.escape(map));
    }

    private Map<String, Object> parseValue(Object raw) {
        if (raw instanceof Document doc) {
            return MongoKeyEscaper.unescape(doc);
        }
        if (raw instanceof String s) {
            Map<String, Object> parsed = codec.fromJson(s, MAP_TYPE);
            return parsed != null ? parsed : Map.of();
        }
        throw new IllegalStateException(
                "Unexpected store value type: "
                        + (raw == null ? "null" : raw.getClass().getName()));
    }

    private static UpdateOptions upsert() {
        return new UpdateOptions().upsert(true).collation(SIMPLE_COLLATION);
    }
}
