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
package io.agentscope.extensions.jdbc.store;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.extensions.jdbc.dialect.BoundSql;
import io.agentscope.extensions.jdbc.dialect.table.StoreDialect;
import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.JdbcStoreAddress;
import io.agentscope.harness.agent.filesystem.remote.store.KeyBatches;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * JDBC-backed {@link BaseStore} with zero inline SQL — all database-specific SQL is
 * delegated to {@link StoreDialect}.
 *
 * <p>Supports MySQL, PostgreSQL, SQLite, and H2 via the dialect abstraction. Business
 * logic (CAS, namespace encoding, hash-based change detection, pagination) is completely
 * database-agnostic.
 *
 * <p>Supply a DataSource that lends independent connections. Each write owns its transaction
 * and closes its lease before returning. Caller-managed transaction handles are unsupported.
 *
 * @author shanhongyu
 */
public class JdbcStore implements BaseStore {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcStore.class);

    /** ASCII unit separator (U+001F) between namespace segments. */
    private static final String NS_SEPARATOR = "";

    private final DataSource dataSource;
    private final JdbcStoreAddress address;
    private final StoreDialect dialect;
    private final ObjectMapper objectMapper;
    private volatile Boolean pointReadsForBatch;

    private JdbcStore(Builder b) {
        this.dataSource = b.dataSource;
        this.dialect = b.dialect;
        this.address = new JdbcStoreAddress(dataSource, dialect.storeTableName());
        this.objectMapper = b.objectMapper != null ? b.objectMapper : new ObjectMapper();
    }

    /** Creates a builder for {@link JdbcStore}. */
    public static Builder builder(DataSource dataSource) {
        return new Builder(dataSource);
    }

    // -------------------------------------------------------------------------
    //  BaseStore implementation
    // -------------------------------------------------------------------------

    @Override
    public StoreItem get(List<String> namespace, String key) {
        validateKey(key);
        BoundSql boundSql = dialect.storeSelect(namespacePath(namespace), key);
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(boundSql.sql())) {
            bindParams(ps, boundSql.params());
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
        BoundSql sql = upsert(namespacePath(namespace), key, value);
        try {
            executeUpdate(sql);
        } catch (SQLException e) {
            throw new IllegalStateException("JdbcStore put failed", e);
        }
    }

    private BoundSql upsert(String nsPath, String key, Map<String, Object> value) {
        validateKey(key);
        return dialect.storeUpsert(nsPath, key, serialize(value), System.currentTimeMillis());
    }

    private int executeUpdate(BoundSql sql) throws SQLException {
        return write(false, c -> executeUpdate(c, sql));
    }

    private static int executeUpdate(Connection c, BoundSql sql) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql.sql())) {
            bindParams(ps, sql.params());
            return ps.executeUpdate();
        }
    }

    @Override
    public void putMany(List<String> namespace, Map<String, Map<String, Object>> values) {
        if (values.size() < 2) {
            BaseStore.super.putMany(namespace, values);
            return;
        }
        String nsPath = namespacePath(namespace);
        try {
            write(
                    true,
                    c -> {
                        putMany(c, nsPath, values);
                        return null;
                    });
        } catch (SQLException e) {
            throw new IllegalStateException("JdbcStore putMany failed", e);
        }
    }

    private void putMany(Connection c, String nsPath, Map<String, Map<String, Object>> values)
            throws SQLException {
        for (var entry : values.entrySet()) {
            executeUpdate(c, upsert(nsPath, entry.getKey(), entry.getValue()));
        }
    }

    @Override
    public boolean moveMany(
            List<String> namespace,
            Map<String, Map<String, Object>> targets,
            List<String> obsoleteKeys) {
        String nsPath = namespacePath(namespace);
        try {
            return write(
                    true,
                    c -> {
                        putMany(c, nsPath, targets);
                        for (String key : obsoleteKeys) {
                            validateKey(key);
                            executeUpdate(c, dialect.storeDelete(nsPath, key));
                        }
                        return containsExactKeys(c, nsPath, new ArrayList<>(targets.keySet()));
                    },
                    moved -> moved);
        } catch (SQLException e) {
            throw new IllegalStateException("JdbcStore move failed", e);
        }
    }

    // Point reads echo the request key, even if the column collation matched another spelling.
    private boolean containsExactKeys(Connection c, String nsPath, List<String> keys)
            throws SQLException {
        for (var batch : KeyBatches.of(keys)) {
            var missing = new HashSet<>(batch);
            var sql = dialect.storeSelectStoredKeys(nsPath, batch);
            try (var ps = c.prepareStatement(sql.sql())) {
                bindParams(ps, sql.params());
                try (var rows = ps.executeQuery()) {
                    while (rows.next()) {
                        missing.remove(dialect.storeListedKey(rows));
                    }
                }
            }
            if (!missing.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void validateAddress(List<String> namespace, String key) {
        address.validate(namespacePath(namespace), key);
    }

    @Override
    public boolean supportsAtomicJournalStorage() {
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
            BoundSql boundSql = dialect.storeInsert(nsPath, key, json, now);
            try {
                executeUpdate(boundSql);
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

        BoundSql boundSql = dialect.storeCasUpdate(json, now, nsPath, key, expectedVersion);
        try {
            return executeUpdate(boundSql) == 1;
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
        BoundSql boundSql = dialect.storeSearchExact(namespacePath(namespace), limit, safeOffset);
        List<StoreItem> result = new ArrayList<>();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(boundSql.sql())) {
            bindParams(ps, boundSql.params());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String itemKey = rs.getString(1);
                    String json = rs.getString(2);
                    long version = rs.getLong(3);
                    result.add(new StoreItem(itemKey, deserialize(json), version));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JdbcStore search failed", e);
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
        List<String> result = new ArrayList<>();
        try (Connection c = dataSource.getConnection()) {
            BoundSql boundSql =
                    dialect.storeListKeys(
                            c,
                            namespacePath(namespace),
                            prefix == null ? "" : prefix,
                            limit,
                            Math.max(offset, 0));
            try (PreparedStatement ps = c.prepareStatement(boundSql.sql())) {
                bindParams(ps, boundSql.params());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        result.add(dialect.storeListedKey(rs));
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
            pointReads = dialect.storeRequiresPointReadsForBatch(dataSource);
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
        BoundSql boundSql = dialect.storeBatchSelect(namespacePath(namespace), keys);
        Map<String, StoreItem> found = new HashMap<>();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(boundSql.sql())) {
            bindParams(ps, boundSql.params());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String key = dialect.storeBatchResultKey(rs, keys);
                    found.put(
                            key,
                            new StoreItem(
                                    key,
                                    deserialize(dialect.storeBatchResultJson(rs)),
                                    rs.getLong(3)));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("JdbcStore getMany failed", e);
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
        BoundSql boundSql = dialect.storeDelete(namespacePath(namespace), key);
        try {
            executeUpdate(boundSql);
        } catch (SQLException e) {
            throw new IllegalStateException("JdbcStore delete failed", e);
        }
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    @FunctionalInterface
    private interface SqlWrite<T> {
        T execute(Connection c) throws SQLException;
    }

    private <T> T write(boolean multipleStatements, SqlWrite<T> operation) throws SQLException {
        return write(multipleStatements, operation, result -> true);
    }

    private <T> T write(
            boolean multipleStatements, SqlWrite<T> operation, Predicate<T> shouldCommit)
            throws SQLException {
        try (Connection c = dataSource.getConnection()) {
            boolean autoCommit = c.getAutoCommit();
            if (autoCommit && !multipleStatements) {
                return operation.execute(c);
            }
            if (autoCommit) {
                c.setAutoCommit(false);
            }
            T result;
            try {
                result = operation.execute(c);
                if (shouldCommit.test(result)) {
                    c.commit();
                } else {
                    c.rollback();
                }
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    c.rollback();
                    // Switching back to auto-commit can commit an open transaction.
                    if (autoCommit) c.setAutoCommit(true);
                } catch (SQLException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
                throw failure;
            }
            if (autoCommit) c.setAutoCommit(true);
            return result;
        }
    }

    private static void bindParams(PreparedStatement ps, List<Object> params) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            ps.setObject(i + 1, params.get(i));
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
            return objectMapper.readValue(json, new TypeReference<>() {});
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
        if (state != null && state.startsWith("23")) {
            return true;
        }
        return e.getErrorCode() == 19 && e.getClass().getName().startsWith("org.sqlite.");
    }

    // -------------------------------------------------------------------------
    //  Builder
    // -------------------------------------------------------------------------

    /** Builder for {@link JdbcStore}. */
    public static final class Builder {

        private final DataSource dataSource;
        private StoreDialect dialect;
        private ObjectMapper objectMapper;

        private Builder(DataSource dataSource) {
            this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
        }

        /** Sets the store dialect (required). */
        public Builder dialect(StoreDialect dialect) {
            this.dialect = Objects.requireNonNull(dialect, "dialect must not be null");
            return this;
        }

        /** Sets a custom Jackson ObjectMapper. */
        public Builder objectMapper(ObjectMapper objectMapper) {
            this.objectMapper = objectMapper;
            return this;
        }

        /** Builds the JdbcStore. */
        public JdbcStore build() {
            if (dialect == null) {
                throw new IllegalStateException(
                        "dialect must be set; use JdbcDistributedStore or pass a"
                                + " AbstractJdbcDialect");
            }
            JdbcStore store = new JdbcStore(this);
            LOG.debug("JdbcStore built: dialect={}", store.dialect.getClass().getSimpleName());
            return store;
        }
    }
}
