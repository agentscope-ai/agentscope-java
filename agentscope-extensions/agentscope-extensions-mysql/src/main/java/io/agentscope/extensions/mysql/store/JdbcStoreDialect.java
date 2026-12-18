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

import io.agentscope.harness.agent.filesystem.remote.store.BaseStore;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Database-specific SQL for {@link JdbcStore}.
 *
 * <p>Each dialect renders the four SQL statements that vary between vendors:
 *
 * <ul>
 *   <li>{@link #getCreateTableSql} — schema bootstrap, used when
 *       {@code JdbcStore.Builder#initializeSchema(true)} is set.
 *   <li>{@link #getUpsertSql} — unconditional write that increments {@code version} on update.
 *   <li>{@link #getInsertSql} — create-only insert, used by the
 *       {@link BaseStore#putIfVersion} CAS path when
 *       {@code expectedVersion == 0}; primary-key conflicts indicate the row already exists.
 *   <li>{@link #getCasUpdateSql} — conditional update used by the
 *       {@link BaseStore#putIfVersion} CAS path when
 *       {@code expectedVersion > 0}; relies on {@code WHERE version = ?} returning zero rows on
 *       mismatch.
 * </ul>
 *
 * <p>The fixed-shape SQL statements ({@link #getSelectSql}, {@link #getDeleteSql},
 * {@link #getSearchExactSql}) have safe defaults in this interface.
 *
 * <p>All SQL templates use the {@code %s} placeholder for the table name so that callers can
 * customise it via {@code JdbcStore.Builder#tableName}.
 */
public interface JdbcStoreDialect {

    Logger LOG = LoggerFactory.getLogger(JdbcStoreDialect.class);

    /**
     * Returns the SQL to create the store table if it does not yet exist.
     *
     * <p>The table must have columns: {@code namespace_path VARCHAR(2048)},
     * {@code item_key VARCHAR(255)}, {@code value_json} (TEXT-like), {@code version BIGINT},
     * {@code updated_at BIGINT}, plus a primary key on {@code (namespace_path, item_key)}.
     *
     * @return CREATE TABLE statement; must use {@code %s} for the table name
     */
    String getCreateTableSql();

    /**
     * Returns the SQL to insert-or-update an item, incrementing {@code version} on update.
     *
     * <p>Bind parameters in order: {@code (namespace_path, item_key, value_json, updated_at)} —
     * the dialect is responsible for setting {@code version=1} on insert and
     * {@code version=version+1} on update.
     *
     * @return UPSERT statement; must use {@code %s} for the table name
     */
    String getUpsertSql();

    /**
     * Returns the SQL to insert a new row with {@code version=1}.
     *
     * <p>Bind parameters in order: {@code (namespace_path, item_key, value_json, updated_at)}.
     * Used by {@code putIfVersion(... expectedVersion=0)}: a primary-key violation indicates the
     * row already exists and the CAS attempt has failed.
     *
     * @return INSERT statement; must use {@code %s} for the table name
     */
    String getInsertSql();

    /**
     * Returns the SQL to conditionally update an item only when the stored version matches.
     *
     * <p>Bind parameters in order:
     * {@code (value_json, updated_at, namespace_path, item_key, expectedVersion)}. Implementations
     * must set {@code version = version + 1}. The caller treats an affected-row count of {@code 1}
     * as success.
     *
     * @return UPDATE statement; must use {@code %s} for the table name
     */
    String getCasUpdateSql();

    /**
     * Returns the SQL to fetch a single item.
     *
     * <p>Bind parameters in order: {@code (namespace_path, item_key)}. Projection must be
     * {@code (value_json, version)} in that column order.
     */
    default String getSelectSql() {
        return "SELECT value_json, version FROM %s WHERE namespace_path = ? AND item_key = ?";
    }

    /**
     * Returns the SQL to delete a single item.
     *
     * <p>Bind parameters in order: {@code (namespace_path, item_key)}.
     */
    default String getDeleteSql() {
        return "DELETE FROM %s WHERE namespace_path = ? AND item_key = ?";
    }

    /**
     * Legacy namespace-prefix search with an escaped LIKE pattern.
     *
     * <p>Bind parameters in order: {@code (like_pattern, limit, offset)}. Projection must be
     * {@code (item_key, value_json, version)} in that column order.
     *
     * @deprecated {@link JdbcStore#search} uses {@link #getSearchExactSql} for exact namespace
     *     isolation. Override that method to customize its SQL.
     */
    @Deprecated
    default String getSearchSql() {
        return "SELECT item_key, value_json, version FROM %s"
                + " WHERE namespace_path LIKE ? ESCAPE '!'"
                + " ORDER BY item_key LIMIT ? OFFSET ?";
    }

    /**
     * Lists one namespace. Bind parameters: {@code (namespace_path, limit, offset)}; projection:
     * {@code (item_key, value_json, version)}. Orders by key like {@link InMemoryStore}.
     */
    default String getSearchExactSql() {
        return "SELECT item_key, value_json, version FROM %s"
                + " WHERE namespace_path = ?"
                + " ORDER BY item_key LIMIT ? OFFSET ?";
    }

    /**
     * Returns the SQL to list item keys under a namespace and key prefix, without reading values.
     *
     * <p>Bind parameters in order:
     * {@code (namespace_path, encoded_prefix, limit, offset)}. Use {@link #listKeysPrefixParameter}
     * to encode the prefix for the chosen predicate, or override {@link #bindListKeysAddress}
     * if it takes additional arguments. Projection: one key, read by {@link #listedKey}.
     *
     * <p>A directory listing only needs the keys under one prefix. Reading {@code value_json} for
     * every row in the namespace is what made listing grow with the whole workspace instead of with
     * the directory. Use of the composite key for a range depends on the database and collation.
     */
    default String getListKeysSql(String prefix) {
        return "SELECT item_key FROM %s"
                + " WHERE namespace_path = ?"
                + " AND item_key LIKE ? ESCAPE '"
                + getLikeEscapeChar()
                + "'"
                + " ORDER BY item_key LIMIT ? OFFSET ?";
    }

    /**
     * Returns the listing SQL for a literal prefix on {@code connection}. Dialects whose
     * predicate depends on database state such as SQLite's encoding override this; the default
     * delegates to {@link #getListKeysSql(String)}.
     */
    default String getListKeysSql(Connection connection, String prefix) {
        return getListKeysSql(prefix);
    }

    /**
     * The escape character paired with {@link #getListKeysSql(String)}'s {@code ESCAPE} clause.
     * Callers must use this when building the {@code LIKE} pattern to escape literal {@code %},
     * {@code _}, and the escape character itself.
     */
    default char getLikeEscapeChar() {
        return '!';
    }

    /** Reads the key projection of the listing query. */
    default String listedKey(ResultSet row) throws SQLException {
        return row.getString(1);
    }

    /**
     * Binds the address for the SQL chosen by {@link #getListKeysSql(String)} for the same prefix
     * and returns the parameter index at which to bind the limit.
     */
    default int bindListKeysAddress(PreparedStatement ps, String namespace, String prefix)
            throws SQLException {
        ps.setString(1, namespace);
        ps.setString(2, listKeysPrefixParameter(prefix));
        return 3;
    }

    /**
     * Binds the address for the SQL chosen by {@link #getListKeysSql(Connection, String)} for the
     * same connection and prefix, and returns the parameter index at which to bind the limit.
     */
    default int bindListKeysAddress(
            PreparedStatement ps, Connection connection, String namespace, String prefix)
            throws SQLException {
        return bindListKeysAddress(ps, namespace, prefix);
    }

    /** Encodes a literal prefix as the bound argument to {@link #getListKeysSql(String)}. */
    default String listKeysPrefixParameter(String prefix) {
        char escape = getLikeEscapeChar();
        StringBuilder pattern = new StringBuilder(prefix.length() + 1);
        for (char c : prefix.toCharArray()) {
            if (c == escape || c == '%' || c == '_') {
                pattern.append(escape);
            }
            pattern.append(c);
        }
        return pattern.append('%').toString();
    }

    /** SQL and args for a batch read; columns are a request index, value_json and version. */
    record BatchSelect(String sql, List<String> parameters) {}

    /**
     * Whether the table's key type requires point reads to preserve parameter typing in a
     * batch. Called lazily with the store's data source; the result is cached by the store.
     */
    default boolean requiresPointReadsForBatch(DataSource dataSource, String table) {
        return false;
    }

    /**
     * Joins requested keys using point-read matching, preserving aliases without depending on
     * stored spelling or result transcoding. Custom projections must also override
     * {@link #batchResultKey}.
     */
    default BatchSelect batchSelect(String table, String namespacePath, List<String> keys) {
        List<String> parameters = new ArrayList<>(keys.size() + 1);
        var seen = new HashSet<String>();
        String keyParameter = batchKeyParameter();
        var requests =
                new StringBuilder("SELECT 0 AS request_index, ")
                        .append(keyParameter)
                        .append(" AS item_key");
        parameters.add(keys.get(0));
        seen.add(keys.get(0));
        for (int i = 1; i < keys.size(); i++) {
            if (seen.add(keys.get(i))) {
                requests.append(" UNION ALL SELECT ").append(i).append(", ").append(keyParameter);
                parameters.add(keys.get(i));
            }
        }
        parameters.add(namespacePath);
        return new BatchSelect(batchSql(table, requests.toString()), parameters);
    }

    /** SQL for the request join; the namespace parameter follows the requested keys. */
    default String batchSql(String table, String requests) {
        return "SELECT requested.request_index, item.value_json, item.version FROM "
                + table
                + " AS item JOIN ("
                + requests
                + ") AS requested ON item.item_key = requested.item_key"
                + " WHERE item.namespace_path = ?";
    }

    /** Binds keys and the namespace in the order returned by {@link #batchSelect}. */
    default void bindBatchParameters(PreparedStatement ps, List<String> parameters)
            throws SQLException {
        int index = 1;
        for (String parameter : parameters) {
            ps.setString(index++, parameter);
        }
    }

    /** SQL expression for a requested key; engines may require an explicit parameter type. */
    default String batchKeyParameter() {
        return "?";
    }

    /** Resolves the first column returned by {@link #batchSelect} to a requested key. */
    default String batchResultKey(ResultSet row, List<String> keys) throws SQLException {
        return keys.get(row.getInt(1));
    }

    /** Reads the JSON payload, the second column of {@link #batchSelect}. */
    default String batchResultJson(ResultSet row) throws SQLException {
        return row.getString(2);
    }

    /**
     * Detects the dialect from the {@link DataSource}'s database product name.
     *
     * <p>Defaults to {@link PostgresJdbcStoreDialect} when the product cannot be determined or is
     * not recognised — this keeps unknown engines functional under the SQL-standard subset.
     *
     * @param dataSource the JDBC data source to probe; must not be {@code null}
     * @return a dialect appropriate for the underlying database
     */
    static JdbcStoreDialect from(DataSource dataSource) {
        String productName = null;
        try (var conn = dataSource.getConnection()) {
            DatabaseMetaData md = conn.getMetaData();
            productName = md.getDatabaseProductName();
        } catch (SQLException e) {
            LOG.warn(
                    "Failed to detect JDBC database product name; defaulting to Postgres dialect",
                    e);
        }
        if (productName == null || productName.isBlank()) {
            return new PostgresJdbcStoreDialect(false);
        }
        return switch (productName) {
            case "PostgreSQL" -> new PostgresJdbcStoreDialect();
            case "MySQL", "MariaDB" -> new MysqlJdbcStoreDialect();
            case "SQLite" -> new SqliteJdbcStoreDialect();
            case "H2" -> new H2JdbcStoreDialect();
            default -> {
                LOG.warn(
                        "Unrecognised JDBC database product '{}'; defaulting to Postgres dialect",
                        productName);
                yield new PostgresJdbcStoreDialect(false);
            }
        };
    }
}
