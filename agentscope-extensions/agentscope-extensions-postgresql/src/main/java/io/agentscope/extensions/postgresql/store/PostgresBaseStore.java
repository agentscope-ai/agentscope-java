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
package io.agentscope.extensions.postgresql.store;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.KeyBatches;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * PostgreSQL-backed {@link BaseStore}.
 *
 * <h2>Schema</h2>
 *
 * <pre>{@code
 * CREATE TABLE agentscope_store (
 *   namespace_path  VARCHAR(2048) NOT NULL,
 *   item_key        VARCHAR(255)  NOT NULL,
 *   value_json      TEXT          NOT NULL,
 *   version         BIGINT        NOT NULL,
 *   updated_at      BIGINT        NOT NULL,
 *   PRIMARY KEY (namespace_path, item_key)
 * )
 * }</pre>
 *
 * <p>Prefix queries use a separate B-tree index so they can restrict the scan even when
 * PostgreSQL reuses a generic prepared plan. The index does not change the table's primary
 * key or the existing {@code ORDER BY item_key} collation.
 *
 * <pre>{@code
 * CREATE INDEX CONCURRENTLY agentscope_store_key_prefix_idx
 *     ON agentscope_store (namespace_path, item_key COLLATE pg_catalog."C");
 * }</pre>
 *
 * <p>For a migration-managed deployment, create the index explicitly before rollout (using
 * the actual schema and table name). Run {@code CREATE INDEX CONCURRENTLY} outside a
 * transaction block and verify the index is valid if the build is interrupted. With
 * initialization disabled, an old table still works without the index, but may scan more rows.
 *
 * <p>The optional {@code Builder#initializeSchema(true)} flag creates the schema and table if
 * needed and also creates the index if missing, including on an existing table. If a compatible
 * index already exists, initialization does not issue DDL. Otherwise, ordinary
 * {@code CREATE INDEX} requires table ownership and can block writes; use the explicit migration
 * above for live tables.
 *
 * <h2>Namespace encoding</h2>
 *
 * <p>The namespace components are joined with the ASCII unit-separator {@code 0x1F} and stored
 * with a trailing separator, so {@code namespace_path = 'a<0x1F>b<0x1F>'} names exactly one
 * namespace and a child namespace is a different key. Segments containing {@code 0x1F} are
 * rejected.
 *
 * <h2>CAS</h2>
 *
 * <p>{@link #putIfVersion} uses a single-statement conditional {@code UPDATE} keyed on
 * {@code version}. The {@code expectedVersion == 0} case issues an {@code INSERT} and treats a
 * primary-key conflict as a failed CAS. Both paths are atomic without additional locking, so the
 * store is safe to share among multiple JVMs writing to the same database.
 */
public class PostgresBaseStore implements BaseStore {

    private static final Logger LOG = LoggerFactory.getLogger(PostgresBaseStore.class);

    /**
     * ASCII unit separator (U+001F) used between namespace segments inside {@code namespace_path}.
     * Picked because it does not collide with printable identifiers and is rare in JSON / user
     * input. Namespace segments containing it are rejected.
     */
    private static final String NS_SEPARATOR = "";

    /** Default table name used when the builder is not customised. */
    public static final String DEFAULT_TABLE_NAME = "agentscope_store";

    private static final Pattern VALID_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final int MAX_IDENTIFIER_LENGTH = 63;
    private static final String PREFIX_INDEX_SUFFIX = "_key_prefix_idx";

    private static final String CREATE_TABLE_SQL =
            """
            CREATE TABLE IF NOT EXISTS %s (
                namespace_path VARCHAR(2048) NOT NULL,
                item_key       VARCHAR(255)  NOT NULL,
                value_json     TEXT          NOT NULL,
                version        BIGINT        NOT NULL,
                updated_at     BIGINT        NOT NULL,
                PRIMARY KEY (namespace_path, item_key)
            )
            """;

    private static final String CREATE_PREFIX_INDEX_SQL =
            "CREATE INDEX IF NOT EXISTS \"%s\" ON %s"
                    + " (namespace_path, item_key COLLATE pg_catalog.\"C\")";

    private static final String TABLE_STATUS_SQL =
            """
            SELECT pg_catalog.to_regclass(?) IS NOT NULL,
                   pg_catalog.to_regnamespace(?) IS NOT NULL
            """;

    // Read pg_index directly: a name match says nothing about the index's definition or validity.
    private static final String PREFIX_INDEX_STATUS_SQL =
            """
            SELECT candidate.relname,
                   i.indrelid = t.oid AND am.amname = 'btree'
                   AND i.indisvalid AND i.indisready AND i.indislive
                   AND i.indpred IS NULL AND i.indnkeyatts = 2
                   AND i.indkey[0] = ns.attnum AND i.indkey[1] = k.attnum
                   AND i.indoption[0] = 0 AND i.indoption[1] = 0
                   AND i.indcollation[0] = ns.attcollation
                   AND i.indcollation[1] = (
                       SELECT oid FROM pg_catalog.pg_collation
                       WHERE collnamespace = 'pg_catalog'::pg_catalog.regnamespace
                         AND collname = 'C' AND collencoding = -1)
                   AND ns_ops.opcdefault AND key_ops.opcdefault
            FROM pg_catalog.pg_class t
            JOIN pg_catalog.pg_class candidate ON candidate.relnamespace = t.relnamespace
            LEFT JOIN pg_catalog.pg_index i ON i.indexrelid = candidate.oid
            LEFT JOIN pg_catalog.pg_am am ON am.oid = candidate.relam
            LEFT JOIN pg_catalog.pg_attribute ns
                   ON ns.attrelid = t.oid AND ns.attname = 'namespace_path'
            LEFT JOIN pg_catalog.pg_attribute k
                   ON k.attrelid = t.oid AND k.attname = 'item_key'
            LEFT JOIN pg_catalog.pg_opclass ns_ops ON ns_ops.oid = i.indclass[0]
            LEFT JOIN pg_catalog.pg_opclass key_ops ON key_ops.oid = i.indclass[1]
            WHERE t.oid = pg_catalog.to_regclass(?)
              AND (candidate.relname = ? OR i.indrelid = t.oid)
            """;

    private static final String SELECT_SQL =
            "SELECT value_json, version FROM %s WHERE namespace_path = ? AND item_key = ?";

    private static final String UPSERT_SQL =
            """
            INSERT INTO %s (namespace_path, item_key, value_json, version, updated_at)
            VALUES (?, ?, ?, 1, ?)
            ON CONFLICT (namespace_path, item_key) DO UPDATE SET
                value_json = EXCLUDED.value_json,
                version    = %1$s.version + 1,
                updated_at = EXCLUDED.updated_at
            """;

    private static final String INSERT_SQL =
            """
            INSERT INTO %s (namespace_path, item_key, value_json, version, updated_at)
            VALUES (?, ?, ?, 1, ?)
            """;

    private static final String CAS_UPDATE_SQL =
            """
            UPDATE %s SET
                value_json = ?,
                version    = version + 1,
                updated_at = ?
            WHERE namespace_path = ? AND item_key = ? AND version = ?
            """;

    private static final String DELETE_SQL =
            "DELETE FROM %s WHERE namespace_path = ? AND item_key = ?";

    private static final String SEARCH_SQL =
            """
            SELECT item_key, value_json, version FROM %s
            WHERE namespace_path = ?
            ORDER BY item_key
            LIMIT ? OFFSET ?
            """;

    private static final String LIST_KEYS_SQL =
            """
            SELECT item_key FROM %s
            WHERE namespace_path = ?%s
            ORDER BY item_key
            LIMIT ? OFFSET ?
            """;

    private static final String KEY_RANGE_PREDICATE =
            "\n"
                    + "AND item_key COLLATE pg_catalog.\"C\" >= ? AND item_key COLLATE"
                    + " pg_catalog.\"C\" < ?";

    private static final String KEY_LIKE_PREDICATE =
            "\nAND item_key COLLATE pg_catalog.\"C\" LIKE ? ESCAPE '!'";

    private static final String GET_MANY_SQL =
            """
            SELECT requested.ordinality, item.value_json, item.version
            FROM %s AS item
            JOIN unnest(?::varchar[]) WITH ORDINALITY AS requested(item_key, ordinality)
                ON item.item_key = requested.item_key
            WHERE item.namespace_path = ?
            """;

    private final DataSource dataSource;
    private final ObjectMapper objectMapper;
    private final String schemaName;
    private final String tableName;
    private final String qualifiedTableName;

    private final String selectSql;
    private final String upsertSql;
    private final String insertSql;
    private final String casUpdateSql;
    private final String deleteSql;
    private final String searchSql;
    private final String listKeysSql;
    private final String listKeysByRangeSql;
    private final String listKeysByLikeSql;

    private PostgresBaseStore(Builder b) {
        this.dataSource = b.dataSource;
        this.objectMapper = b.objectMapper != null ? b.objectMapper : new ObjectMapper();
        this.schemaName = b.schemaName;
        this.tableName = b.tableName;
        this.qualifiedTableName = getQualifiedTableName(schemaName, tableName);
        this.selectSql = String.format(SELECT_SQL, qualifiedTableName);
        this.upsertSql = String.format(UPSERT_SQL, qualifiedTableName);
        this.insertSql = String.format(INSERT_SQL, qualifiedTableName);
        this.casUpdateSql = String.format(CAS_UPDATE_SQL, qualifiedTableName);
        this.deleteSql = String.format(DELETE_SQL, qualifiedTableName);
        this.searchSql = String.format(SEARCH_SQL, qualifiedTableName);
        this.listKeysSql = LIST_KEYS_SQL.formatted(qualifiedTableName, "");
        this.listKeysByRangeSql = LIST_KEYS_SQL.formatted(qualifiedTableName, KEY_RANGE_PREDICATE);
        this.listKeysByLikeSql = LIST_KEYS_SQL.formatted(qualifiedTableName, KEY_LIKE_PREDICATE);
        if (b.initializeSchema) {
            initializeSchema();
        }
    }

    /** Creates a builder for {@link PostgresBaseStore}. */
    public static Builder builder(DataSource dataSource) {
        return new Builder(dataSource);
    }

    private void initializeSchema() {
        String indexName = prefixIndexName();
        try (Connection c = dataSource.getConnection()) {
            initializeTable(c);
            if (!hasPrefixIndex(c, indexName)) {
                try (Statement st = c.createStatement()) {
                    st.executeUpdate(
                            CREATE_PREFIX_INDEX_SQL.formatted(indexName, qualifiedTableName));
                }
                // IF NOT EXISTS can skip creation if another session took the name in the interim.
                if (!hasPrefixIndex(c, indexName)) {
                    throw new IllegalStateException(
                            "Could not verify prefix index \""
                                    + indexName
                                    + "\" for table "
                                    + qualifiedTableName);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Failed to initialize PostgresBaseStore schema for table " + qualifiedTableName,
                    e);
        }
    }

    private void initializeTable(Connection c) throws SQLException {
        boolean schemaExists;
        try (PreparedStatement ps = c.prepareStatement(TABLE_STATUS_SQL)) {
            ps.setString(1, qualifiedTableName);
            ps.setString(2, schemaName == null ? null : "\"" + schemaName + "\"");
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                if (rs.getBoolean(1)) {
                    return;
                }
                schemaExists = rs.getBoolean(2);
            }
        }
        try (Statement st = c.createStatement()) {
            if (schemaName != null && !schemaExists) {
                st.executeUpdate("CREATE SCHEMA IF NOT EXISTS \"" + schemaName + "\"");
            }
            st.executeUpdate(CREATE_TABLE_SQL.formatted(qualifiedTableName));
        }
    }

    private boolean hasPrefixIndex(Connection c, String indexName) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(PREFIX_INDEX_STATUS_SQL)) {
            ps.setString(1, qualifiedTableName);
            ps.setString(2, indexName);
            try (ResultSet rs = ps.executeQuery()) {
                boolean nameConflict = false;
                while (rs.next()) {
                    if (rs.getBoolean(2)) {
                        return true;
                    } else if (indexName.equals(rs.getString(1))) {
                        nameConflict = true;
                    }
                }
                if (nameConflict) {
                    throw new IllegalStateException(
                            "Prefix index \""
                                    + indexName
                                    + "\" for table "
                                    + qualifiedTableName
                                    + " conflicts with an incompatible or invalid relation"
                                    + " in the table's schema");
                }
                return false;
            }
        }
    }

    private String prefixIndexName() {
        String name = schemaName == null ? tableName.toLowerCase(Locale.ROOT) : tableName;
        if (name.length() + PREFIX_INDEX_SUFFIX.length() > MAX_IDENTIFIER_LENGTH) {
            // Derive the name from the actual relation name, not the truncated index name.
            name = name.substring(0, Math.min(name.length(), MAX_IDENTIFIER_LENGTH));
            name = "as_" + UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.US_ASCII));
        }
        return name + PREFIX_INDEX_SUFFIX;
    }

    private static String getQualifiedTableName(String schemaName, String tableName) {
        if (schemaName == null) {
            return tableName;
        }
        return "\"" + schemaName + "\".\"" + tableName + "\"";
    }

    @Override
    public StoreItem get(List<String> namespace, String key) {
        validateKey(key);
        String nsPath = namespacePath(namespace);
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(selectSql)) {
            ps.setString(1, nsPath);
            ps.setString(2, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String json = rs.getString(1);
                long version = rs.getLong(2);
                return new StoreItem(key, deserialize(json), version);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("PostgresBaseStore get failed", e);
        }
    }

    @Override
    public void put(List<String> namespace, String key, Map<String, Object> value) {
        validateKey(key);
        String nsPath = namespacePath(namespace);
        String json = serialize(value);
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(upsertSql)) {
            ps.setString(1, nsPath);
            ps.setString(2, key);
            ps.setString(3, json);
            ps.setLong(4, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("PostgresBaseStore put failed", e);
        }
    }

    @Override
    public boolean supportsAtomicJournalStorage() {
        return true;
    }

    @Override
    public boolean supportsNativeKeyListing() {
        return true;
    }

    @Override
    public boolean putIfVersion(
            List<String> namespace, String key, Map<String, Object> value, long expectedVersion) {
        validateKey(key);
        if (expectedVersion < 0) {
            throw new IllegalArgumentException("expectedVersion must be non-negative");
        }
        String nsPath = namespacePath(namespace);
        String json = serialize(value);
        long now = System.currentTimeMillis();

        if (expectedVersion == 0L) {
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps = c.prepareStatement(insertSql)) {
                ps.setString(1, nsPath);
                ps.setString(2, key);
                ps.setString(3, json);
                ps.setLong(4, now);
                ps.executeUpdate();
                return true;
            } catch (SQLException e) {
                if (isDuplicateKey(e)) {
                    return false;
                }
                throw new IllegalStateException(
                        "PostgresBaseStore putIfVersion (insert) failed", e);
            }
        }

        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(casUpdateSql)) {
            ps.setString(1, json);
            ps.setLong(2, now);
            ps.setString(3, nsPath);
            ps.setString(4, key);
            ps.setLong(5, expectedVersion);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("PostgresBaseStore putIfVersion (update) failed", e);
        }
    }

    @Override
    public List<StoreItem> search(List<String> namespace, int limit, int offset) {
        if (limit <= 0) {
            return List.of();
        }
        int safeOffset = Math.max(offset, 0);
        String nsPath = namespacePath(namespace);
        List<StoreItem> result = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(searchSql)) {
            ps.setString(1, nsPath);
            ps.setInt(2, limit);
            ps.setInt(3, safeOffset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String itemKey = rs.getString(1);
                    String json = rs.getString(2);
                    long version = rs.getLong(3);
                    result.add(new StoreItem(itemKey, deserialize(json), version));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("PostgresBaseStore search failed", e);
        }
        return result;
    }

    @Override
    public List<String> listKeys(List<String> namespace, String prefix, int limit, int offset) {
        if (limit <= 0) {
            return List.of();
        }
        String nsPath = namespacePath(namespace);
        boolean hasPrefix = prefix != null && !prefix.isEmpty();
        String upper = hasPrefix ? prefixUpperBound(prefix) : null;
        List<String> result = new ArrayList<>();
        try (Connection c = dataSource.getConnection()) {
            // ASCII successors work in every server encoding. Other scalar successors are
            // ordered and representable under C in UTF-8, but not necessarily in older encodings.
            boolean range = upper != null && (upper.charAt(upper.length() - 1) < 0x80 || isUtf8(c));
            String sql = range ? listKeysByRangeSql : hasPrefix ? listKeysByLikeSql : listKeysSql;
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                int i = 1;
                ps.setString(i++, nsPath);
                if (range) {
                    ps.setString(i++, prefix);
                    ps.setString(i++, upper);
                } else if (hasPrefix) {
                    ps.setString(i++, likeKeyPattern(prefix));
                }
                ps.setInt(i++, limit);
                ps.setInt(i, Math.max(offset, 0));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(rs.getString(1));
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("PostgresBaseStore listKeys failed", e);
        }
        return result;
    }

    @Override
    public List<StoreItem> getMany(List<String> namespace, List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        List<StoreItem> result = new ArrayList<>(keys.size());
        for (List<String> batch : KeyBatches.of(keys)) {
            result.addAll(readChunk(namespace, batch));
        }
        return result;
    }

    private List<StoreItem> readChunk(List<String> namespace, List<String> keys) {
        // Compare with the column's point-read collation, but identify rows by the request
        // position. A matching stored key can have a different spelling from the request.
        List<String> requested = new ArrayList<>(new LinkedHashSet<>(keys));
        String sql = String.format(GET_MANY_SQL, qualifiedTableName);
        Map<String, StoreItem> found = new HashMap<>();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            var requestArray = c.createArrayOf("varchar", requested.toArray(String[]::new));
            try {
                ps.setArray(1, requestArray);
                ps.setString(2, namespacePath(namespace));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String key = requested.get(rs.getInt(1) - 1);
                        found.put(
                                key,
                                new StoreItem(key, deserialize(rs.getString(2)), rs.getLong(3)));
                    }
                }
            } finally {
                requestArray.free();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("PostgresBaseStore getMany failed", e);
        }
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
        String nsPath = namespacePath(namespace);
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(deleteSql)) {
            ps.setString(1, nsPath);
            ps.setString(2, key);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("PostgresBaseStore delete failed", e);
        }
    }

    private String serialize(Map<String, Object> value) {
        try {
            return objectMapper.writeValueAsString(value == null ? Map.of() : value);
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to JSON-encode store value", e);
        }
    }

    private Map<String, Object> deserialize(String json) {
        if (json == null || json.isEmpty()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            throw new IllegalStateException("Failed to JSON-decode store value", e);
        }
    }

    private static String namespacePath(List<String> namespace) {
        Objects.requireNonNull(namespace, "namespace must not be null");
        StringBuilder sb = new StringBuilder();
        for (String segment : namespace) {
            if (segment == null) {
                throw new IllegalArgumentException("namespace segment must not be null");
            }
            if (segment.indexOf(NS_SEPARATOR.charAt(0)) >= 0) {
                throw new IllegalArgumentException(
                        "namespace segment must not contain the unit separator (0x1F)");
            }
            sb.append(segment).append(NS_SEPARATOR);
        }
        return sb.toString();
    }

    /** Finds the first UTF-8 bytewise key after the entire prefix range, if one exists. */
    private static String prefixUpperBound(String prefix) {
        for (int end = prefix.length(); end > 0; ) {
            int cp = prefix.codePointBefore(end);
            end -= Character.charCount(cp);
            if (cp == Character.MAX_CODE_POINT) {
                continue;
            }
            if (cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE) {
                return null;
            }
            int successor =
                    cp == Character.MIN_SURROGATE - 1 ? Character.MAX_SURROGATE + 1 : cp + 1;
            return new StringBuilder(end + 2)
                    .append(prefix, 0, end)
                    .appendCodePoint(successor)
                    .toString();
        }
        return null;
    }

    private static boolean isUtf8(Connection c) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SHOW server_encoding")) {
            return rs.next() && "UTF8".equals(rs.getString(1));
        }
    }

    /** Escapes a literal key prefix and appends the LIKE wildcard. */
    private static String likeKeyPattern(String prefix) {
        char esc = '!';
        StringBuilder sb = new StringBuilder(prefix.length() + 2);
        for (char ch : prefix.toCharArray()) {
            if (ch == esc || ch == '%' || ch == '_') {
                sb.append(esc);
            }
            sb.append(ch);
        }
        sb.append('%');
        return sb.toString();
    }

    private static void validateKey(String key) {
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("key must not be null or empty");
        }
    }

    private static boolean isDuplicateKey(SQLException e) {
        if (e instanceof SQLIntegrityConstraintViolationException) {
            return true;
        }
        String state = e.getSQLState();
        return state != null && state.startsWith("23");
    }

    /** Builder for {@link PostgresBaseStore}. */
    public static final class Builder {

        private final DataSource dataSource;
        private ObjectMapper objectMapper;
        private String schemaName;
        private String tableName = DEFAULT_TABLE_NAME;
        private boolean initializeSchema;

        private Builder(DataSource dataSource) {
            this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
        }

        /** Sets a custom Jackson {@link ObjectMapper} for value serialisation. */
        public Builder objectMapper(ObjectMapper objectMapper) {
            this.objectMapper = objectMapper;
            return this;
        }

        /**
         * Sets the PostgreSQL schema name to use. If not set, SQL uses the unqualified table name
         * for backwards compatibility.
         *
         * <p>The provided schema name must be non-null, non-blank, and match {@code [A-Za-z_][A-Za-z0-9_]*}.
         * The schema is created when {@link #initializeSchema(boolean)} is enabled.
         */
        public Builder schemaName(String schemaName) {
            this.schemaName = validateIdentifier(schemaName, "schemaName");
            return this;
        }

        /**
         * Overrides the table name. Identifiers must match the regex {@code [A-Za-z_][A-Za-z0-9_]*}.
         *
         * <p>Schema and table identifiers are embedded into SQL (identifier quoting is used when a
         * schema is configured), so validation here is the SQL-injection guard.
         */
        public Builder tableName(String tableName) {
            this.tableName = validateIdentifier(tableName, "tableName");
            return this;
        }

        /**
         * When {@code true}, creates the table and prefix index if missing during construction.
         * Defaults to {@code false}; production deployments should manage the schema and index
         * via migration tooling.
         */
        public Builder initializeSchema(boolean initializeSchema) {
            this.initializeSchema = initializeSchema;
            return this;
        }

        /** Builds the {@link PostgresBaseStore}. */
        public PostgresBaseStore build() {
            PostgresBaseStore store = new PostgresBaseStore(this);
            LOG.debug("PostgresBaseStore built: table={}", store.qualifiedTableName);
            return store;
        }

        private static String validateIdentifier(String identifier, String identifierName) {
            if (identifier == null
                    || identifier.isBlank()
                    || !VALID_IDENTIFIER.matcher(identifier).matches()) {
                throw new IllegalArgumentException(
                        identifierName + " must match [A-Za-z_][A-Za-z0-9_]*, got: " + identifier);
            }
            return identifier;
        }
    }
}
