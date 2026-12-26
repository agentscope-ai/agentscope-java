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

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SQL for the Durable record, part and scheduled-work tables. Implementations must serialize
 * writers per record. The runtime checks versions under that lock before applying mutations.
 * Bind positions follow column order. No Durable runtime classes are needed for discovery.
 */
public interface DurableRecordDialect {
    default String durableName() {
        return "jdbc";
    }

    default boolean durableShared() {
        return true;
    }

    default boolean durablePush() {
        return false;
    }

    /** Fixed names preserve existing installations, independently of the Harness prefix. */
    default Map<String, List<String>> durableTableDdls() {
        var tables = new LinkedHashMap<String, List<String>>();
        tables.put(
                "durable_records",
                List.of(
                        "CREATE TABLE IF NOT EXISTS durable_records (record_key VARCHAR(512)"
                                + " PRIMARY KEY, payload TEXT)"));
        tables.put(
                "durable_parts",
                List.of(
                        "CREATE TABLE IF NOT EXISTS durable_parts (record_key VARCHAR(512) NOT"
                                + " NULL, part_key VARCHAR(512) NOT NULL, payload TEXT NOT NULL,"
                                + " PRIMARY KEY(record_key,part_key))"));
        tables.put(
                "durable_work",
                List.of(
                        "CREATE TABLE IF NOT EXISTS durable_work (queue VARCHAR(256) NOT NULL,"
                            + " record_key VARCHAR(512) NOT NULL, work_id VARCHAR(512) NOT NULL,"
                            + " ready_at BIGINT NOT NULL, payload TEXT NOT NULL, PRIMARY"
                            + " KEY(queue,record_key,work_id))",
                        "CREATE INDEX IF NOT EXISTS durable_work_ready ON"
                                + " durable_work(queue,ready_at,record_key,work_id)",
                        "CREATE INDEX IF NOT EXISTS durable_work_scoped_ready ON"
                                + " durable_work(queue,record_key,ready_at,work_id)"));
        return tables;
    }

    /** Expression returning epoch milliseconds from the database. */
    default String durableClock() {
        return "CAST(EXTRACT(EPOCH FROM CURRENT_TIMESTAMP)*1000 AS BIGINT)";
    }

    default String durableOrderedKey(String key) {
        return key;
    }

    default String durableBound() {
        return "?";
    }

    /** Inclusive prefix, exclusive cursor, optional exclusive upper bound and limit. */
    default String durableRange(String key, boolean upper) {
        String bound = durableBound();
        return key
                + ">="
                + bound
                + " AND "
                + key
                + ">"
                + bound
                + (upper ? " AND " + key + "<" + bound : "")
                + " ORDER BY "
                + key
                + " LIMIT ?";
    }

    default void configureDurableConnection(Connection c) throws SQLException {}

    default void prepareDurableTransaction(Connection c, boolean writable) throws SQLException {
        c.setTransactionIsolation(
                writable
                        ? Connection.TRANSACTION_READ_COMMITTED
                        : Connection.TRANSACTION_REPEATABLE_READ);
    }

    default void beginDurableWrite(Connection c, long idleMillis) throws SQLException {}

    default boolean durableLockFirst() {
        return false;
    }

    default String durableLockSql() {
        return "SELECT payload FROM durable_records WHERE record_key=? FOR UPDATE";
    }

    /** When false, query the clock separately after acquiring the lock, never before a wait. */
    default boolean durableLockReturnsClock() {
        return false;
    }

    default String durableInsertSql() {
        return "MERGE INTO durable_records t USING (VALUES (CAST(? AS VARCHAR(512)))) s(k) ON"
                + " t.record_key=s.k WHEN NOT MATCHED THEN INSERT (record_key) VALUES(s.k)";
    }

    default String durableUpdateSql() {
        return "UPDATE durable_records SET payload=? WHERE record_key=?";
    }

    default String durablePartSql() {
        return "MERGE INTO durable_parts t USING (VALUES (?,?,?)) s(r,k,p) ON t.record_key=s.r AND"
                + " t.part_key=s.k WHEN MATCHED THEN UPDATE SET payload=s.p WHEN NOT MATCHED"
                + " THEN INSERT (record_key,part_key,payload) VALUES(s.r,s.k,s.p)";
    }

    default String durableWorkSql() {
        return "MERGE INTO durable_work t USING (VALUES (?,?,?,?,?)) s(q,r,k,a,p) ON t.queue=s.q"
                + " AND t.record_key=s.r AND t.work_id=s.k WHEN MATCHED THEN UPDATE SET"
                + " ready_at=s.a,payload=s.p WHEN NOT MATCHED THEN INSERT"
                + " (queue,record_key,work_id,ready_at,payload) VALUES(s.q,s.r,s.k,s.a,s.p)";
    }

    /** Optional array-based operations. A null capability selects individual locked operations. */
    default DurableBatch durableBatch() {
        return null;
    }

    record DurableBatch(
            String flush,
            String createScopes,
            String existingScopes,
            String claimReady,
            String prefetch,
            String lockScopes) {}

    /** Bind the scope, inclusive prefix and inclusive upper bound. */
    default String durableFloorSql() {
        String key = durableOrderedKey("part_key");
        return "SELECT payload FROM durable_parts WHERE record_key=? AND "
                + key
                + ">="
                + durableBound()
                + " AND "
                + key
                + "<="
                + durableBound()
                + " ORDER BY "
                + key
                + " DESC LIMIT 1";
    }

    default String durableHasWorkSql() {
        return "SELECT 1 FROM durable_work WHERE queue=? LIMIT 1";
    }

    /** Bind queue, optional scope and limit. Ownership is checked again under the scope lock. */
    default String durableReadySql(boolean scoped) {
        return "SELECT record_key,work_id,ready_at,payload FROM durable_work WHERE queue=? AND"
                + " ready_at<=(SELECT "
                + durableClock()
                + ")"
                + (scoped ? " AND record_key=?" : "")
                + " ORDER BY ready_at,"
                + durableOrderedKey("record_key")
                + ","
                + durableOrderedKey("work_id")
                + " LIMIT ?";
    }
}
