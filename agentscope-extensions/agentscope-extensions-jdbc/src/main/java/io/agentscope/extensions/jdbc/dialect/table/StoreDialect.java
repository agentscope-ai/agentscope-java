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
package io.agentscope.extensions.jdbc.dialect.table;

import io.agentscope.extensions.jdbc.dialect.BoundSql;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import javax.sql.DataSource;

/**
 * Table-domain dialect interface for the KV store table.
 *
 * <p>Defines the create-schema DDL (abstract, varies per database) and ANSI-standard
 * business SQL (default methods returning {@link BoundSql}). The aggregate class
 * {@code AbstractJdbcDialect} implements this interface along with the other table-domain
 * interfaces; vendor classes extend the aggregate and override only what differs.
 *
 * <p>Method names are prefixed with {@code store} to avoid collision when the
 * aggregate class implements multiple table-domain interfaces.
 *
 * <p>Workspace queries match one {@code namespace_path}. The key listing query may also
 * use a range on {@code item_key}, depending on the database, collation and query plan.
 *
 * @author shanhongyu
 */
public interface StoreDialect {

    /** Base table name (without prefix). */
    default String storeTableName() {
        return "store";
    }

    // ------------------------------------------------------------------
    //  Abstract — must override per database
    // ------------------------------------------------------------------

    /** DDL statements (one or more) to create the KV store table. Must be idempotent. */
    List<String> storeCreateTableDdls();

    /** UPSERT: insert new row with version=1 or update existing row with version+1. */
    BoundSql storeUpsert(String namespacePath, String key, String json, long timestamp);

    // ------------------------------------------------------------------
    //  Default — ANSI baseline
    // ------------------------------------------------------------------

    /** INSERT for create-only writes (version starts at 1). PK violation = row exists. */
    default BoundSql storeInsert(String namespacePath, String key, String json, long timestamp) {
        return new BoundSql(
                "INSERT INTO "
                        + storeTableName()
                        + " (namespace_path, item_key, value_json, version, updated_at)"
                        + " VALUES (?, ?, ?, 1, ?)",
                namespacePath,
                key,
                json,
                timestamp);
    }

    /** Conditional UPDATE for CAS path. Returns affected-row count (1=success). */
    default BoundSql storeCasUpdate(
            String json, long timestamp, String namespacePath, String key, long expectedVersion) {
        return new BoundSql(
                "UPDATE "
                        + storeTableName()
                        + " SET value_json = ?, version = version + 1, updated_at = ?"
                        + " WHERE namespace_path = ? AND item_key = ? AND version = ?",
                json,
                timestamp,
                namespacePath,
                key,
                expectedVersion);
    }

    /** Single-item SELECT. Projection: (value_json, version). */
    default BoundSql storeSelect(String namespacePath, String key) {
        return new BoundSql(
                "SELECT value_json, version FROM "
                        + storeTableName()
                        + " WHERE namespace_path = ? AND item_key = ?",
                namespacePath,
                key);
    }

    /** Single-item DELETE. */
    default BoundSql storeDelete(String namespacePath, String key) {
        return new BoundSql(
                "DELETE FROM " + storeTableName() + " WHERE namespace_path = ? AND item_key = ?",
                namespacePath,
                key);
    }

    /**
     * Legacy namespace-prefix search with an escaped LIKE pattern.
     *
     * @deprecated {@code JdbcStore.search()} uses {@link #storeSearchExact} for exact
     *     namespace isolation. Override that method to customize its SQL.
     */
    @Deprecated
    default BoundSql storeSearch(String likePattern, int limit, int offset) {
        return new BoundSql(
                "SELECT item_key, value_json, version FROM "
                        + storeTableName()
                        + " WHERE namespace_path LIKE ? ESCAPE '"
                        + storeLikeEscapeChar()
                        + "'"
                        + " ORDER BY item_key LIMIT ? OFFSET ?",
                likePattern,
                limit,
                offset);
    }

    /** Search of one namespace with pagination. Projection: (item_key, value_json, version). */
    default BoundSql storeSearchExact(String namespacePath, int limit, int offset) {
        return new BoundSql(
                "SELECT item_key, value_json, version FROM "
                        + storeTableName()
                        + " WHERE namespace_path = ?"
                        + " ORDER BY item_key LIMIT ? OFFSET ?",
                namespacePath,
                limit,
                offset);
    }

    /**
     * Key listing inside one namespace under a key prefix. Projection: (item_key).
     *
     * <p>A directory listing needs only the keys, so {@code value_json} is left unread.
     *
     * <p>The prefix is passed literally: dialects that cannot express a binary LIKE build their
     * own predicate.
     */
    default BoundSql storeListKeys(String namespacePath, String keyPrefix, int limit, int offset) {
        return new BoundSql(
                "SELECT item_key FROM "
                        + storeTableName()
                        + " WHERE namespace_path = ?"
                        + " AND item_key LIKE ? ESCAPE '"
                        + storeLikeEscapeChar()
                        + "' ORDER BY item_key LIMIT ? OFFSET ?",
                namespacePath,
                likePattern(keyPrefix),
                limit,
                offset);
    }

    /**
     * Lists keys using {@code connection} when the predicate depends on database state such as
     * SQLite's database encoding. Dialects that need the connection override this; the default
     * delegates to {@link #storeListKeys(String, String, int, int)}.
     */
    default BoundSql storeListKeys(
            Connection connection, String namespacePath, String keyPrefix, int limit, int offset)
            throws SQLException {
        return storeListKeys(namespacePath, keyPrefix, limit, offset);
    }

    /** Reads physical key spellings in a bounded batch, without echoing the requested keys. */
    default BoundSql storeSelectStoredKeys(String namespacePath, List<String> keys) {
        List<Object> params = new ArrayList<>(keys.size() + 1);
        params.add(namespacePath);
        params.addAll(keys);
        return new BoundSql(
                "SELECT "
                        + storeKeyProjection()
                        + " FROM "
                        + storeTableName()
                        + " WHERE namespace_path = ? AND item_key IN ("
                        + String.join(", ", Collections.nCopies(keys.size(), "?"))
                        + ")",
                params);
    }

    /** Column expression decoded by {@link #storeListedKey}. */
    default String storeKeyProjection() {
        return "item_key";
    }

    /** Reads the key projection of the listing query. */
    default String storeListedKey(ResultSet row) throws SQLException {
        return row.getString(1);
    }

    /** Escapes a literal key prefix and appends the LIKE wildcard. */
    default String likePattern(String prefix) {
        if (prefix == null || prefix.isEmpty()) {
            return "%";
        }
        char esc = storeLikeEscapeChar();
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

    /**
     * Whether the table's key type requires point reads to preserve parameter typing in a
     * batch. Called lazily with the store's data source; the result is cached by the store.
     */
    default boolean storeRequiresPointReadsForBatch(DataSource dataSource) {
        return false;
    }

    /**
     * Joins requested keys using point-read matching, preserving aliases without depending on
     * stored spelling or result transcoding. Projection: (request_index, value_json, version).
     * Custom projections must also override {@link #storeBatchResultKey}.
     */
    default BoundSql storeBatchSelect(String namespacePath, List<String> keys) {
        List<Object> parameters = new ArrayList<>(keys.size() + 1);
        var seen = new HashSet<String>();
        String keyParameter = storeBatchKeyParameter();
        var requests =
                new StringBuilder("SELECT 0 AS request_index, ")
                        .append(keyParameter)
                        .append(" AS item_key");
        parameters.add(storeBatchParameter(keys.get(0)));
        seen.add(keys.get(0));
        for (int i = 1; i < keys.size(); i++) {
            if (seen.add(keys.get(i))) {
                requests.append(" UNION ALL SELECT ").append(i).append(", ").append(keyParameter);
                parameters.add(storeBatchParameter(keys.get(i)));
            }
        }
        parameters.add(storeBatchParameter(namespacePath));
        return new BoundSql(storeBatchSql(requests.toString()), parameters);
    }

    /** SQL for the request join; the namespace parameter follows the requested keys. */
    default String storeBatchSql(String requests) {
        return "SELECT requested.request_index, item.value_json, item.version FROM "
                + storeTableName()
                + " AS item JOIN ("
                + requests
                + ") AS requested ON item.item_key = requested.item_key"
                + " WHERE item.namespace_path = ?";
    }

    /** Encodes a key or namespace bound to a batch query. */
    default Object storeBatchParameter(String value) {
        return value;
    }

    /** SQL expression for a requested key; engines may require an explicit parameter type. */
    default String storeBatchKeyParameter() {
        return "?";
    }

    /** Resolves the first column of {@link #storeBatchSelect} to a requested key. */
    default String storeBatchResultKey(ResultSet row, List<String> keys) throws SQLException {
        return keys.get(row.getInt(1));
    }

    /** Reads the JSON payload, the second column of {@link #storeBatchSelect}. */
    default String storeBatchResultJson(ResultSet row) throws SQLException {
        return row.getString(2);
    }

    /** Escape character for LIKE patterns in {@link #storeListKeys}. */
    default char storeLikeEscapeChar() {
        return '!';
    }
}
