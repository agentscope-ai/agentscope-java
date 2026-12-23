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
import io.agentscope.harness.agent.filesystem.remote.store.KeyPrefixes;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.journal.JdbcJournalKeys;
import io.agentscope.harness.agent.journal.StoreJournalStorage;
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
import java.util.Map;
import java.util.Objects;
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
 * <p>To speed up prefix queries on an existing table, create the index explicitly (using
 * the actual schema and table name). Run {@code CREATE INDEX CONCURRENTLY} outside a
 * transaction block and verify the index is valid if the build is interrupted. An existing
 * table still works without the index, but prefix queries may scan more rows.
 *
 * <p>{@link Builder#initializeSchema(boolean) Schema initialization} creates the schema if
 * needed and installs the index only on a table it creates. It does not change an existing
 * table or require that the runtime role own it.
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
public class PostgresBaseStore implements BaseStore, StoreJournalStorage.BoundedKeys {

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
    private static final String CREATE_TABLE_SQL =
            """
            CREATE TABLE %s (
                namespace_path VARCHAR(2048) NOT NULL,
                item_key       VARCHAR(255)  NOT NULL,
                value_json     TEXT          NOT NULL,
                version        BIGINT        NOT NULL,
                updated_at     BIGINT        NOT NULL,
                PRIMARY KEY (namespace_path, item_key)
            )
            """;

    private static final String CREATE_PREFIX_INDEX_SQL =
            "CREATE INDEX ON %s (namespace_path, item_key COLLATE pg_catalog.\"C\")";

    private static final String TABLE_STATUS_SQL =
            """
            WITH store_table AS (
                SELECT CASE WHEN ? THEN pg_catalog.quote_ident(pg_catalog.current_schema())
                    || '.' || ? ELSE ? END AS table_name
            ), resolved AS (
                SELECT table_name, pg_catalog.to_regclass(table_name) AS relation FROM store_table
            )
            SELECT relation IS NOT NULL,
                   pg_catalog.to_regnamespace(?) IS NOT NULL,
                   (
                       SELECT a.atttypid IN ('pg_catalog.varchar'::pg_catalog.regtype,
                                             'pg_catalog.text'::pg_catalog.regtype)
                       FROM pg_catalog.pg_attribute AS a
                       WHERE a.attrelid = relation AND a.attname = 'item_key'
                         AND NOT a.attisdropped
                   ),
                   table_name
            FROM resolved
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
                    + "AND item_key::text COLLATE pg_catalog.\"C\" >= ? AND item_key::text COLLATE"
                    + " pg_catalog.\"C\" < ?";

    private static final String KEY_LIKE_PREDICATE =
            "\nAND item_key::text COLLATE pg_catalog.\"C\" LIKE ? ESCAPE '!'";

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
    // The data source must keep resolving the store to the same relation and key type.
    private volatile Boolean batchSupported;
    private final JdbcJournalKeys journalKeys;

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
        journalKeys = new JdbcJournalKeys(dataSource, qualifiedTableName);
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
            initializeStore();
        }
    }

    /** Creates a builder for {@link PostgresBaseStore}. */
    public static Builder builder(DataSource dataSource) {
        return new Builder(dataSource);
    }

    private void initializeStore() {
        try (Connection c = dataSource.getConnection()) {
            Boolean supported = initializeTable(c);
            // For an unqualified table, operation lookup can also see a temporary table.
            if (schemaName != null) {
                batchSupported = supported;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Failed to initialize PostgresBaseStore schema for table " + qualifiedTableName,
                    e);
        }
    }

    private Boolean initializeTable(Connection c) throws SQLException {
        for (int attempt = 0; ; attempt++) {
            boolean autoCommit = c.getAutoCommit();
            // Even the catalog lookup can abort a borrowed transaction (e.g. missing schema USAGE).
            var savepoint = autoCommit ? null : c.setSavepoint();
            boolean creatingTable = false;
            boolean ownTransaction = false;
            try {
                TableStatus status = readTableStatus(c, schemaName == null);
                if (status.exists()) {
                    if (!autoCommit) {
                        c.releaseSavepoint(savepoint);
                    }
                    return status.batchSupported();
                }
                if (autoCommit) {
                    c.setAutoCommit(false);
                    ownTransaction = true;
                }
                creatingTable = true;
                try (Statement st = c.createStatement()) {
                    if (schemaName != null && !status.schemaExists()) {
                        st.executeUpdate("CREATE SCHEMA IF NOT EXISTS \"" + schemaName + "\"");
                    }
                    // Plain CREATE guarantees this transaction owns the new table before indexing
                    // it.
                    String target =
                            status.tableName() == null ? qualifiedTableName : status.tableName();
                    st.executeUpdate(CREATE_TABLE_SQL.formatted(target));
                    creatingTable = false;
                    st.executeUpdate(CREATE_PREFIX_INDEX_SQL.formatted(target));
                }
                if (autoCommit) {
                    c.commit();
                } else {
                    c.releaseSavepoint(savepoint);
                }
            } catch (SQLException e) {
                try {
                    if (ownTransaction) {
                        c.rollback();
                        c.setAutoCommit(true);
                    } else if (!autoCommit) {
                        c.rollback(savepoint);
                        c.releaseSavepoint(savepoint);
                    }
                } catch (SQLException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                    throw e;
                }
                // A concurrent schema/table creator can win either a relation-name or catalog
                // uniqueness check. Recheck after rollback rather than assuming which name won.
                if (attempt != 0 || !creatingTable || !isSchemaOrTableConflict(e)) {
                    throw e;
                }
                continue;
            }

            if (autoCommit) {
                c.setAutoCommit(true);
            }
            return true;
        }
    }

    private record TableStatus(
            boolean exists, boolean schemaExists, Boolean batchSupported, String tableName) {}

    private TableStatus readTableStatus(Connection connection, boolean inCreationSchema)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(TABLE_STATUS_SQL)) {
            ps.setBoolean(1, inCreationSchema);
            ps.setString(2, qualifiedTableName);
            ps.setString(3, qualifiedTableName);
            ps.setString(4, schemaName == null ? null : "\"" + schemaName + "\"");
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("Cannot inspect store table " + qualifiedTableName);
                }
                return new TableStatus(
                        rs.getBoolean(1),
                        rs.getBoolean(2),
                        rs.getObject(3, Boolean.class),
                        rs.getString(4));
            }
        }
    }

    private static boolean isSchemaOrTableConflict(SQLException e) {
        String state = e.getSQLState();
        return "42P06".equals(state) || "42P07".equals(state) || "23505".equals(state);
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
    public boolean hasJournalKey(List<String> namespace, String key) {
        return journalKeys.exists(namespacePath(namespace), key);
    }

    @Override
    public boolean fitsFlatJournalKey(String key) {
        return journalKeys.fits(key);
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
        String upper = hasPrefix ? KeyPrefixes.upperBound(prefix) : null;
        List<String> result = new ArrayList<>();
        try (Connection c = dataSource.getConnection()) {
            // ASCII successors work in every server encoding. Other scalar successors are
            // ordered and representable under C only when both server and client encodings are
            // UTF-8, not necessarily in older encodings.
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
        for (String key : keys) {
            validateKey(key);
        }
        // An array join can select a different equality operator than a point parameter.
        if (!supportsBatchKeyType()) {
            return BaseStore.super.getMany(namespace, keys);
        }
        List<StoreItem> result = new ArrayList<>(keys.size());
        for (List<String> batch : KeyBatches.of(keys)) {
            result.addAll(readChunk(namespace, batch));
        }
        return result;
    }

    private boolean supportsBatchKeyType() {
        Boolean detected = batchSupported;
        if (detected == null) {
            // A separately managed table may not exist at construction. Resolve the type only
            // once a batch actually needs it; a failed lookup must not cache a type.
            try (Connection c = dataSource.getConnection()) {
                TableStatus status = readTableStatus(c, false);
                if (!status.exists()) {
                    throw new SQLException(
                            "Store table does not exist: " + qualifiedTableName, "42P01");
                }
                detected = status.batchSupported();
                if (detected == null) {
                    throw new SQLException(
                            "Store table has no item_key: " + qualifiedTableName, "42703");
                }
            } catch (SQLException e) {
                throw new IllegalStateException("PostgresBaseStore getMany failed", e);
            }
            batchSupported = detected;
        }
        return detected;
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

    private static boolean isUtf8(Connection c) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs =
                        st.executeQuery(
                                "SELECT current_setting('server_encoding') = 'UTF8'"
                                        + " AND current_setting('client_encoding') = 'UTF8'")) {
            return rs.next() && rs.getBoolean(1);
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
         * When {@code true}, creates a missing table with its prefix index during construction.
         * Existing tables are left unchanged. Defaults to {@code false}; use an explicit
         * {@code CREATE INDEX CONCURRENTLY} migration to index an existing table.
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
