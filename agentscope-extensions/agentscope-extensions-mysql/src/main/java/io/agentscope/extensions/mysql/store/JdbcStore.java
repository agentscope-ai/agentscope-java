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
package io.agentscope.extensions.mysql.store;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.KeyBatches;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.journal.JdbcJournalKeys;
import io.agentscope.harness.agent.journal.StoreJournalStorage.BoundedKeys;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * JDBC-backed {@link BaseStore}. Supports MySQL, PostgreSQL, SQLite, and H2 out of the box via
 * {@link JdbcStoreDialect}.
 *
 * <h2>Schema</h2>
 *
 * <pre>{@code
 * CREATE TABLE agentscope_store (
 *   namespace_path  -- VARCHAR (PG/MySQL/H2) or TEXT (SQLite), joined namespace + trailing 0x1F
 *   item_key        -- VARCHAR or TEXT, item key
 *   value_json      -- TEXT / LONGTEXT / CLOB, Jackson-serialised Map<String, Object>
 *   version         -- BIGINT, monotonically increasing per row
 *   updated_at      -- BIGINT, epoch millis of the last write
 *   PRIMARY KEY (namespace_path, item_key)
 * )
 * }</pre>
 *
 * <p>The optional {@code Builder#initializeSchema(true)} flag runs the dialect's
 * {@code CREATE TABLE IF NOT EXISTS} on construction.
 *
 * <h2>Namespace encoding</h2>
 *
 * <p>The namespace components are joined with the ASCII unit-separator {@code 0x1F} and stored
 * with a trailing separator, so one namespace is one exact {@code namespace_path} value and a
 * child namespace is a different key. Segments containing {@code 0x1F} are rejected.
 *
 * <h2>CAS</h2>
 *
 * <p>{@link #putIfVersion} runs a single-statement conditional UPDATE keyed on {@code version}.
 * The {@code expectedVersion == 0} case (create-if-absent) issues an INSERT instead and treats a
 * primary-key violation as a failed CAS. Both paths are atomic without additional locking, so the
 * store is safe to share among multiple JVMs writing to the same database.
 */
public class JdbcStore implements BaseStore, BoundedKeys {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcStore.class);

    /**
     * ASCII unit separator (U+001F) used between namespace segments inside {@code namespace_path}.
     * Picked because it does not collide with printable identifiers and is rare in JSON / user
     * input. Namespace segments containing it are rejected.
     */
    private static final String NS_SEPARATOR = "";

    /** Default table name used when the builder is not customised. */
    public static final String DEFAULT_TABLE_NAME = "agentscope_store";

    static final Pattern VALID_TABLE_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private final DataSource dataSource;
    private final JdbcStoreDialect dialect;
    private final ObjectMapper objectMapper;
    private final String tableName;
    private volatile Boolean pointReadsForBatch;
    private final JdbcJournalKeys journalKeys;

    // Pre-resolved SQL (table name substituted in once)
    private final String selectSql;
    private final String upsertSql;
    private final String insertSql;
    private final String casUpdateSql;
    private final String deleteSql;
    private final String searchSql;

    private JdbcStore(Builder b) {
        this.dataSource = b.dataSource;
        this.dialect = b.dialect != null ? b.dialect : JdbcStoreDialect.from(b.dataSource);
        this.objectMapper = b.objectMapper != null ? b.objectMapper : new ObjectMapper();
        this.tableName = b.tableName;
        journalKeys = new JdbcJournalKeys(dataSource, tableName);
        this.selectSql = String.format(dialect.getSelectSql(), tableName);
        this.upsertSql = String.format(dialect.getUpsertSql(), tableName);
        this.insertSql = String.format(dialect.getInsertSql(), tableName);
        this.casUpdateSql = String.format(dialect.getCasUpdateSql(), tableName);
        this.deleteSql = String.format(dialect.getDeleteSql(), tableName);
        this.searchSql = String.format(dialect.getSearchExactSql(), tableName);
        if (b.initializeSchema) {
            initializeSchema();
        }
    }

    /** Creates a builder for {@link JdbcStore}. */
    public static Builder builder(DataSource dataSource) {
        return new Builder(dataSource);
    }

    private void initializeSchema() {
        try (Connection c = dataSource.getConnection();
                Statement st = c.createStatement()) {
            dialect.initializeSchema(st, tableName);
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Failed to initialize JdbcStore schema for table " + tableName, e);
        }
    }

    // -------------------------------------------------------------------------
    //  BaseStore implementation
    // -------------------------------------------------------------------------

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
            throw new IllegalStateException("JdbcStore get failed", e);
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
            throw new IllegalStateException("JdbcStore put failed", e);
        }
    }

    @Override
    public boolean supportsAtomicJournalStorage() {
        return true;
    }

    @Override
    public boolean usesBoundedJournalKeys() {
        return !(dialect instanceof SqliteJdbcStoreDialect);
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
            // Create-if-absent: rely on the PK constraint to detect a pre-existing row.
            try (Connection c = dataSource.getConnection();
                    PreparedStatement ps = c.prepareStatement(insertSql)) {
                ps.setString(1, nsPath);
                ps.setString(2, key);
                ps.setString(3, json);
                ps.setLong(4, now);
                ps.executeUpdate();
                return true;
            } catch (SQLIntegrityConstraintViolationException dup) {
                return false;
            } catch (SQLException e) {
                if (isDuplicateKey(e)) {
                    return false;
                }
                throw new IllegalStateException("JdbcStore putIfVersion (insert) failed", e);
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
            throw new IllegalStateException("JdbcStore putIfVersion (update) failed", e);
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
                    String key = rs.getString(1);
                    String json = rs.getString(2);
                    long version = rs.getLong(3);
                    result.add(new StoreItem(key, deserialize(json), version));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JdbcStore search failed", e);
        }
        return result;
    }

    @Override
    public List<String> listKeys(List<String> namespace, String prefix, int limit, int offset) {
        if (limit <= 0) {
            return List.of();
        }
        String ns = namespacePath(namespace);
        String literalPrefix = prefix == null ? "" : prefix;
        List<String> result = new ArrayList<>();
        try (Connection c = dataSource.getConnection()) {
            var query = dialect.listKeysQuery(c, ns, literalPrefix);
            try (PreparedStatement ps = c.prepareStatement(String.format(query.sql(), tableName))) {
                int index = 1;
                for (Object parameter : query.parameters()) {
                    if (parameter instanceof byte[] bytes) {
                        ps.setBytes(index++, bytes);
                    } else {
                        ps.setObject(index++, parameter);
                    }
                }
                ps.setInt(index++, limit);
                ps.setInt(index, Math.max(offset, 0));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(dialect.listedKey(rs));
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JdbcStore listKeys failed", e);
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
        Boolean pointReads = pointReadsForBatch;
        if (pointReads == null) {
            pointReads = dialect.requiresPointReadsForBatch(dataSource, tableName);
            pointReadsForBatch = pointReads;
        }
        if (pointReads) {
            return BaseStore.super.getMany(namespace, keys);
        }
        List<StoreItem> result = new ArrayList<>(keys.size());
        for (List<String> batch : KeyBatches.of(keys)) {
            result.addAll(readChunk(namespace, batch));
        }
        return result;
    }

    private List<StoreItem> readChunk(List<String> namespace, List<String> keys) {
        var query = dialect.batchSelect(tableName, namespacePath(namespace), keys);
        Map<String, StoreItem> found = new HashMap<>();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(query.sql())) {
            dialect.bindBatchParameters(ps, query.parameters());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String key = dialect.batchResultKey(rs, keys);
                    found.put(
                            key,
                            new StoreItem(
                                    key, deserialize(dialect.batchResultJson(rs)), rs.getLong(3)));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JdbcStore getMany failed", e);
        }
        List<StoreItem> ordered = new ArrayList<>(found.size());
        for (String key : keys) {
            StoreItem item = found.get(key);
            if (item != null) {
                ordered.add(item);
            }
        }
        return ordered;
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
            throw new IllegalStateException("JdbcStore delete failed", e);
        }
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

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

    /**
     * Joins namespace segments with the unit separator, always trailing the result with one so
     * prefix queries can distinguish {@code "a/b"} from {@code "a/bc"}.
     */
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

    private static void validateKey(String key) {
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("key must not be null or empty");
        }
    }

    /**
     * Returns {@code true} if the given exception represents a primary-key / unique-constraint
     * violation. Different JDBC drivers signal this differently:
     *
     * <ul>
     *   <li>MySQL / MariaDB / Postgres / H2 throw {@link SQLIntegrityConstraintViolationException}
     *       and/or set SQLSTATE {@code 23xxx}.
     *   <li>SQLite throws a plain {@code SQLiteException} with {@code sqlState=null} and
     *       {@code errorCode=19} ({@code SQLITE_CONSTRAINT}); we also key on the driver class name
     *       to avoid swallowing unrelated vendor codes that happen to be 19.
     * </ul>
     */
    private static boolean isDuplicateKey(SQLException e) {
        if (e instanceof SQLIntegrityConstraintViolationException) {
            return true;
        }
        String state = e.getSQLState();
        if (state != null && state.startsWith("23")) {
            // 23xxx = integrity constraint violation in SQL:2003
            return true;
        }
        // SQLite reports constraint violations as errorCode=19 with a null SQLSTATE.
        String className = e.getClass().getName();
        return e.getErrorCode() == 19 && className.startsWith("org.sqlite.");
    }

    // -------------------------------------------------------------------------
    //  Builder
    // -------------------------------------------------------------------------

    /** Builder for {@link JdbcStore}. */
    public static final class Builder {

        private final DataSource dataSource;
        private JdbcStoreDialect dialect;
        private ObjectMapper objectMapper;
        private String tableName = DEFAULT_TABLE_NAME;
        private boolean initializeSchema;

        private Builder(DataSource dataSource) {
            this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
        }

        /**
         * Sets the dialect explicitly. When omitted, the dialect is auto-detected via
         * {@link JdbcStoreDialect#from(DataSource)} on {@link #build()}.
         */
        public Builder dialect(JdbcStoreDialect dialect) {
            this.dialect = dialect;
            return this;
        }

        /** Sets a custom Jackson {@link ObjectMapper} for value serialisation. */
        public Builder objectMapper(ObjectMapper objectMapper) {
            this.objectMapper = objectMapper;
            return this;
        }

        /**
         * Overrides the table name. Must match the regex {@code [A-Za-z_][A-Za-z0-9_]*}; this is
         * the only place a table identifier ever flows into the SQL string verbatim, so the
         * validation here is the SQL-injection guard.
         */
        public Builder tableName(String tableName) {
            if (tableName == null
                    || tableName.isBlank()
                    || !VALID_TABLE_NAME.matcher(tableName).matches()) {
                throw new IllegalArgumentException(
                        "tableName must match [A-Za-z_][A-Za-z0-9_]*, got: " + tableName);
            }
            this.tableName = tableName;
            return this;
        }

        /**
         * When {@code true}, runs the dialect's {@code CREATE TABLE IF NOT EXISTS} during
         * construction. Defaults to {@code false} — production deployments usually own their
         * schema via migration tooling.
         */
        public Builder initializeSchema(boolean initializeSchema) {
            this.initializeSchema = initializeSchema;
            return this;
        }

        /** Builds the {@link JdbcStore}. */
        public JdbcStore build() {
            JdbcStore store = new JdbcStore(this);
            LOG.debug(
                    "JdbcStore built: table={}, dialect={}",
                    store.tableName,
                    store.dialect.getClass().getSimpleName());
            return store;
        }
    }
}
