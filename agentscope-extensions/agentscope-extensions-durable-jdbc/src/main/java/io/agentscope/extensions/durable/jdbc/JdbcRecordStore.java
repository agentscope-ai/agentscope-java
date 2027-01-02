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
package io.agentscope.extensions.durable.jdbc;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.PublicEvent;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.SessionCommittedLog;
import io.agentscope.durable.SessionEventPush;
import io.agentscope.durable.store.RecordStore;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Function;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;

/** SQLite/PostgreSQL transactions, with database time and no platform schema dependencies. */
public final class JdbcRecordStore implements RecordStore {
    private static final String POSTGRES_TIME =
            "CAST(EXTRACT(EPOCH FROM clock_timestamp())*1000 AS BIGINT)";
    private static final String SQLITE_TIME =
            "CAST((julianday('now') - 2440587.5)*86400000 AS INTEGER)";
    private static final String POSTGRES_FLUSH =
            """
            WITH roots AS (
                    SELECT * FROM unnest(?::text[],?::text[]) AS r(record_key,payload)),
                parts AS (
                    SELECT * FROM unnest(?::text[],?::text[],?::text[])
                    AS p(record_key,part_key,payload)),
                work AS (
                    SELECT * FROM unnest(?::text[],?::text[],?::text[],?::bigint[],?::text[])
                    AS w(record_key,queue,work_id,ready_at,payload)),
                put_parts AS (
                    INSERT INTO durable_parts(record_key,part_key,payload)
                    SELECT p.record_key,p.part_key,p.payload FROM parts p WHERE p.payload IS NOT NULL
                    ON CONFLICT(record_key,part_key) DO UPDATE SET payload=excluded.payload),
                delete_parts AS (
                    DELETE FROM durable_parts d USING parts p
                    WHERE d.record_key=p.record_key AND d.part_key=p.part_key AND p.payload IS NULL),
                put_work AS (
                    INSERT INTO durable_work(queue,record_key,work_id,ready_at,payload)
                    SELECT w.queue,w.record_key,w.work_id,w.ready_at,w.payload FROM work w
                    WHERE w.ready_at>=0
                    ON CONFLICT(queue,record_key,work_id) DO UPDATE
                    SET ready_at=excluded.ready_at,payload=excluded.payload
                    WHERE durable_work.ready_at<>excluded.ready_at
                        OR durable_work.payload<>excluded.payload),
                delete_work AS (
                    DELETE FROM durable_work d USING work w
                    WHERE d.record_key=w.record_key AND d.queue=w.queue AND d.work_id=w.work_id
                        AND w.ready_at<0)
            UPDATE durable_records d SET payload=r.payload FROM roots r
            WHERE d.record_key=r.record_key AND d.payload IS DISTINCT FROM r.payload
            """;

    private static final String POSTGRES_CREATE_SCOPES =
            """
            WITH seeds AS (
                SELECT * FROM unnest(?::text[],?::text[]) AS s(record_key,payload)),
                created AS (
                    INSERT INTO durable_records(record_key,payload)
                    SELECT record_key,payload FROM seeds ORDER BY record_key
                    ON CONFLICT(record_key) DO UPDATE SET payload=excluded.payload
                    WHERE durable_records.payload IS NULL RETURNING record_key),
                parts AS (
                    SELECT * FROM unnest(?::text[],?::text[],?::text[])
                    AS p(record_key,part_key,payload)),
                work AS (
                    SELECT * FROM unnest(?::text[],?::text[],?::text[],?::bigint[],?::text[])
                    AS w(record_key,queue,work_id,ready_at,payload)),
                put_parts AS (
                    INSERT INTO durable_parts(record_key,part_key,payload)
                    SELECT p.record_key,p.part_key,p.payload FROM parts p JOIN created USING(record_key)
                    ON CONFLICT(record_key,part_key) DO UPDATE SET payload=excluded.payload),
                put_work AS (
                    INSERT INTO durable_work(queue,record_key,work_id,ready_at,payload)
                    SELECT w.queue,w.record_key,w.work_id,w.ready_at,w.payload
                    FROM work w JOIN created USING(record_key)
                    ON CONFLICT(queue,record_key,work_id) DO UPDATE
                    SET ready_at=excluded.ready_at,payload=excluded.payload)
            SELECT record_key FROM created
            """;

    public enum Dialect {
        SQLITE,
        POSTGRESQL
    }

    @FunctionalInterface
    public interface Connections {
        Connection open() throws SQLException;
    }

    /**
     * Bounds this store's drain only. It is independent of the 5s executor budget in
     * {@code DurableRuntime.close()}, which leaves backends to the caller, so a host closing both
     * sequentially pays up to twice this. No bound applies to the operations the drain waits for:
     * a transaction runs whatever the caller's action does, plus {@code synchronous=FULL} fsyncs
     * and up to 10s of SQLite lock waiting, so a write may legitimately outlast the drain.
     *
     * <p>Package-private rather than private so the drain-timeout test pins its borrow to the
     * budget production actually uses instead of duplicating the number.
     */
    static final long DRAIN_TIMEOUT_MILLIS = 5_000;

    private static final System.Logger log = System.getLogger(JdbcRecordStore.class.getName());

    private final Connections connections;
    private final Dialect dialect;
    private final java.util.concurrent.atomic.AtomicLong idleMillis =
            new java.util.concurrent.atomic.AtomicLong(30_000);

    @Override
    public void boundIdleTransactionTime(java.time.Duration leaseDuration) {
        long millis = leaseDuration.toMillis();
        if (millis < 1) throw new IllegalArgumentException("Positive lease duration required");
        idleMillis.accumulateAndGet(millis, Math::min);
    }

    private final PostgresSessionEventPush eventPush;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object drainLock = new Object();
    private int inFlight;

    @Override
    public Capabilities capabilities() {
        return new Capabilities(
                dialect == Dialect.SQLITE ? "sqlite" : "postgresql",
                true,
                dialect == Dialect.POSTGRESQL);
    }

    public JdbcRecordStore(Connections connections, Dialect dialect) {
        this(connections, dialect, true);
    }

    /** Connections are borrowed and returned after each operation; the factory/pool is not closed. */
    public JdbcRecordStore(Connections connections, Dialect dialect, boolean initializeSchema) {
        this(connections, dialect, initializeSchema, null);
    }

    JdbcRecordStore(
            Connections connections,
            Dialect dialect,
            boolean initializeSchema,
            PostgresSessionEventPush eventPush) {
        this.connections = Objects.requireNonNull(connections);
        this.dialect = Objects.requireNonNull(dialect);
        this.eventPush = eventPush;
        try (Connection c = connect();
                var statement = c.createStatement()) {
            if (initializeSchema) {
                // Pools may default to manual commit; schema initialization must survive return.
                c.setAutoCommit(true);
                statement.executeUpdate(
                        "CREATE TABLE IF NOT EXISTS durable_records (record_key VARCHAR(512)"
                                + " PRIMARY KEY, payload TEXT)");
                statement.executeUpdate(
                        "CREATE TABLE IF NOT EXISTS durable_parts (record_key VARCHAR(512) NOT"
                                + " NULL, part_key VARCHAR(512) NOT NULL, payload TEXT NOT NULL,"
                                + " PRIMARY KEY(record_key,part_key))");
                statement.executeUpdate(
                        "CREATE TABLE IF NOT EXISTS durable_work (queue VARCHAR(256) NOT NULL,"
                            + " record_key VARCHAR(512) NOT NULL, work_id VARCHAR(512) NOT NULL,"
                            + " ready_at BIGINT NOT NULL, payload TEXT NOT NULL, PRIMARY"
                            + " KEY(queue,record_key,work_id))");
            }
            try {
                statement
                        .executeQuery("SELECT record_key, payload FROM durable_records WHERE 1=0")
                        .close();
                statement
                        .executeQuery("SELECT part_key, payload FROM durable_parts WHERE 1=0")
                        .close();
                statement
                        .executeQuery(
                                "SELECT queue, record_key, work_id, ready_at, payload FROM"
                                        + " durable_work WHERE 1=0")
                        .close();
            } catch (SQLException incompatible) {
                throw new DurableException(
                        DurableException.Code.INCOMPATIBLE,
                        "Record store schema does not support scoped work identities",
                        incompatible);
            }
            if (initializeSchema) {
                statement.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS durable_work_ready ON"
                                + " durable_work(queue,ready_at,record_key,work_id)");
                statement.executeUpdate(
                        "CREATE INDEX IF NOT EXISTS durable_work_scoped_ready ON"
                                + " durable_work(queue,record_key,ready_at,work_id)");
                if (dialect == Dialect.POSTGRESQL) {
                    statement.executeUpdate(
                            "CREATE INDEX IF NOT EXISTS durable_records_key_order ON"
                                    + " durable_records(record_key COLLATE \"C\")"
                                    + " WHERE payload IS NOT NULL");
                    statement.executeUpdate(
                            "CREATE INDEX IF NOT EXISTS durable_parts_key_order ON"
                                    + " durable_parts(record_key,part_key COLLATE \"C\")");
                }
            }
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    public static JdbcRecordStore sqlite(Path file) {
        Path absolute = file.toAbsolutePath().normalize();
        try {
            Files.createDirectories(absolute.getParent());
        } catch (IOException e) {
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE, "Cannot create database directory", e);
        }
        return new JdbcRecordStore(
                () -> DriverManager.getConnection("jdbc:sqlite:" + absolute), Dialect.SQLITE);
    }

    public static JdbcRecordStore postgres(String url, Properties credentials) {
        if (!url.startsWith("jdbc:postgresql:"))
            throw new IllegalArgumentException("PostgreSQL URL required");
        Properties copy = new Properties();
        copy.putAll(credentials);
        return new JdbcRecordStore(
                () -> DriverManager.getConnection(url, copy), Dialect.POSTGRESQL);
    }

    private Connection connect() throws SQLException {
        synchronized (drainLock) {
            if (closed.get()) throw new IllegalStateException("Record store closed");
            inFlight++;
        }
        Connection c = null;
        try {
            c = connections.open();
            if (dialect == Dialect.SQLITE)
                try (var s = c.createStatement()) {
                    s.execute("PRAGMA busy_timeout=10000");
                    s.execute("PRAGMA synchronous=FULL");
                }
            return trackClose(c);
        } catch (SQLException | RuntimeException | Error e) {
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException ignored) {
                    e.addSuppressed(ignored);
                }
            }
            endBorrow();
            throw e;
        }
    }

    /** Counts the borrow down when the caller closes the connection, so {@link #close()} can wait. */
    private Connection trackClose(Connection target) {
        // JDBC makes a repeated close() a no-op, so honour that here: counting the same borrow
        // twice would steal another borrow's slot and let close() return early.
        AtomicBoolean returned = new AtomicBoolean();
        return (Connection)
                Proxy.newProxyInstance(
                        JdbcRecordStore.class.getClassLoader(),
                        new Class<?>[] {Connection.class},
                        (proxy, method, args) -> {
                            boolean closing =
                                    method.getName().equals("close")
                                            && (args == null || args.length == 0);
                            try {
                                return method.invoke(target, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            } finally {
                                if (closing && returned.compareAndSet(false, true)) endBorrow();
                            }
                        });
    }

    private void endBorrow() {
        synchronized (drainLock) {
            if (inFlight > 0) inFlight--;
            if (inFlight == 0) drainLock.notifyAll();
        }
    }

    /**
     * Prevents new operations, then makes a bounded best-effort attempt to wait for connections
     * borrowed beforehand to be returned.
     *
     * <p>This is a mitigation, not a guarantee: the drain gives up after {@link
     * #DRAIN_TIMEOUT_MILLIS} and logs a warning rather than throwing, and nothing bounds how long
     * an operation that is already running may take, so a durable write may still be in flight
     * when this returns. Callers must not treat a returned {@code close()} as proof that every
     * handle is released before deleting the underlying files.
     */
    @Override
    public void close() {
        closed.set(true);
        if (eventPush != null) eventPush.close();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DRAIN_TIMEOUT_MILLIS);
        synchronized (drainLock) {
            while (inFlight > 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    log.log(
                            System.Logger.Level.WARNING,
                            "Record store closed with "
                                    + inFlight
                                    + " borrowed connection(s) still in flight after "
                                    + DRAIN_TIMEOUT_MILLIS
                                    + "ms; a durable write may still outlive close()");
                    return;
                }
                try {
                    drainLock.wait(remaining / 1_000_000L, (int) (remaining % 1_000_000L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    log.log(
                            System.Logger.Level.WARNING,
                            "Record store close interrupted with "
                                    + inFlight
                                    + " borrowed connection(s) still in flight");
                    return;
                }
            }
        }
    }

    @Override
    public SessionEventPush sessionEventPush() {
        return eventPush;
    }

    @Override
    public <T> T transaction(String key, Function<Transaction, T> action) {
        return transact(key, action, true, null);
    }

    @Override
    public <T> T transaction(
            String key, String operation, String identity, Function<Transaction, T> action) {
        return transact(key, action, true, TransactionTiming.create(operation, identity));
    }

    @Override
    public <T> T snapshot(String key, Function<Transaction, T> action) {
        return transact(key, action, false, null);
    }

    @Override
    public List<Part> readParts(String scope, String prefix, String after, int limit) {
        return readParts(scope, KeyRange.after(prefix, after), limit);
    }

    @Override
    public List<Part> readPartsBefore(String scope, String prefix, String before, int limit) {
        return readParts(scope, KeyRange.before(prefix, before), limit);
    }

    private List<Part> readParts(String scope, KeyRange range, int limit) {
        checkKey(scope, 512, "record key");
        try (var connection = connect()) {
            return readParts(new Scopes(connection, false, null), scope, range, limit);
        } catch (SQLException error) {
            throw unavailable(error);
        }
    }

    private List<Part> readParts(Scopes scopes, String scope, KeyRange range, int limit) {
        checkLimit(limit);
        try (var statement =
                scopes.connection.prepareStatement(
                        "SELECT part_key,payload FROM durable_parts WHERE record_key=? AND "
                                + range.sql(orderedKey("part_key")))) {
            statement.setString(1, scope);
            range.bind(statement, 2, limit);
            try (var rows =
                    scopes.query(
                            statement,
                            scopes.timing == null
                                    ? null
                                    : "part.scan." + partType(range.prefix()))) {
                var page = new ArrayList<Part>();
                while (rows.next())
                    page.add(new Part(rows.getString(1), DurableJson.parse(rows.getString(2))));
                return List.copyOf(page);
            }
        } catch (SQLException error) {
            throw unavailable(error);
        }
    }

    @Name("io.agentscope.DurableJdbcWrite")
    @Enabled(false)
    @StackTrace(false)
    private static final class TransactionTiming extends Event {
        private static final EventType TYPE = EventType.getEventType(TransactionTiming.class);
        String operation;
        String identity;
        String outcome = "failed";
        @Timespan long borrowNanos;
        @Timespan long holdNanos;
        @Timespan long commitNanos;
        String statements;
        private transient StringBuilder steps = new StringBuilder();

        static TransactionTiming create(String operation, String identity) {
            if (!TYPE.isEnabled()) return null;
            var event = new TransactionTiming();
            event.operation = operation;
            event.identity = identity;
            event.begin();
            return event;
        }

        void sql(String label, long started) {
            if (!steps.isEmpty()) steps.append(',');
            steps.append(label).append(':').append(System.nanoTime() - started);
        }

        void finish() {
            statements = steps.toString();
            commit();
        }
    }

    private Connection borrow(TransactionTiming timing) throws SQLException {
        if (timing == null) return connect();
        long started = System.nanoTime();
        try {
            return connect();
        } finally {
            timing.borrowNanos = System.nanoTime() - started;
        }
    }

    private <T> T transact(
            String key,
            Function<Transaction, T> action,
            boolean writable,
            TransactionTiming timing) {
        return transact(writable, timing, scopes -> action.apply(scopes.open(key)));
    }

    @FunctionalInterface
    private interface SqlTransaction<T> {
        T apply(Scopes scopes) throws SQLException;
    }

    private <T> T transact(boolean writable, TransactionTiming timing, SqlTransaction<T> action) {
        long borrowedAt = 0;
        try (Connection connection = borrow(timing)) {
            if (timing != null) borrowedAt = System.nanoTime();
            connection.setAutoCommit(false);
            try {
                if (!writable && dialect == Dialect.POSTGRESQL) {
                    // Keep snapshot settings local to this transaction, including on borrowed
                    // connections.
                    try (var statement = connection.createStatement()) {
                        statement.execute(
                                "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY");
                    }
                }
                var transaction = new Scopes(connection, writable, timing);
                if (writable && dialect == Dialect.POSTGRESQL) {
                    // Use the shorter of the database limit and the leases served by this host.
                    try (var statement =
                            connection.prepareStatement(
                                    "SELECT set_config('idle_in_transaction_session_timeout', ?"
                                        + " ,true) WHERE"
                                        + " current_setting('idle_in_transaction_session_timeout')::interval"
                                        + " = interval '0' OR"
                                        + " current_setting('idle_in_transaction_session_timeout')::interval"
                                        + " > ?::interval")) {
                        String timeout = idleMillis.get() + "ms";
                        statement.setString(1, timeout);
                        statement.setString(2, timeout);
                        statement.execute();
                    }
                }
                T result = action.apply(transaction);
                if (writable) {
                    transaction.flushSessionEvents();
                    if (dialect == Dialect.POSTGRESQL) transaction.flushPostgres();
                    else for (var parts : transaction.opened.values()) parts.flush();
                }
                if (timing == null) connection.commit();
                else {
                    long started = System.nanoTime();
                    try {
                        connection.commit();
                        timing.outcome = "committed";
                    } finally {
                        timing.commitNanos = System.nanoTime() - started;
                    }
                }
                return result;
            } catch (SQLException | RuntimeException | Error error) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    error.addSuppressed(rollback);
                }
                throw error;
            }
        } catch (SQLException error) {
            throw unavailable(error);
        } finally {
            if (timing != null) {
                if (borrowedAt != 0) timing.holdNanos = System.nanoTime() - borrowedAt;
                else timing.outcome = "borrow_failed";
                timing.finish();
            }
        }
    }

    private static final class SessionChanges {
        final SessionKey session;
        final List<SessionCommittedLog.Entry> events = new ArrayList<>();
        final List<SessionCommittedLog.Prune> prunes = new ArrayList<>();

        SessionChanges(SessionKey session) {
            this.session = session;
        }
    }

    private final class Scopes {
        private final Connection connection;
        private final boolean writable;
        private final TransactionTiming timing;
        private final Map<String, Parts> opened = new LinkedHashMap<>();

        private Scopes(Connection connection, boolean writable, TransactionTiming timing) {
            this.connection = connection;
            this.writable = writable;
            this.timing = timing;
        }

        private ResultSet query(PreparedStatement statement, String label) throws SQLException {
            long started = timing == null ? 0 : System.nanoTime();
            try {
                return statement.executeQuery();
            } finally {
                if (timing != null) timing.sql(label, started);
            }
        }

        private void write(PreparedStatement statement, String label, boolean batch)
                throws SQLException {
            long started = timing == null ? 0 : System.nanoTime();
            try {
                if (batch) statement.executeBatch();
                else statement.executeUpdate();
            } finally {
                if (timing != null) timing.sql(label, started);
            }
        }

        private void flushPostgres() throws SQLException {
            var keys = new ArrayList<String>();
            var roots = new ArrayList<String>();
            var partScopes = new ArrayList<String>();
            var partKeys = new ArrayList<String>();
            var partValues = new ArrayList<String>();
            var workScopes = new ArrayList<String>();
            var queues = new ArrayList<String>();
            var workIds = new ArrayList<String>();
            var readyTimes = new ArrayList<Long>();
            var workValues = new ArrayList<String>();
            for (var parts : opened.values()) {
                if (!Objects.equals(parts.originalRoot, parts.rootPayload)) {
                    keys.add(parts.scope);
                    roots.add(parts.rootPayload);
                }
                parts.writes.forEach(
                        (key, value) -> {
                            partScopes.add(parts.scope);
                            partKeys.add(key);
                            partValues.add(value);
                        });
                parts.work.forEach(
                        (key, value) -> {
                            workScopes.add(parts.scope);
                            queues.add(key.queue());
                            workIds.add(key.id());
                            readyTimes.add(value.readyAt());
                            workValues.add(value.payload());
                        });
            }
            if (keys.isEmpty() && partKeys.isEmpty() && workIds.isEmpty()) return;
            try (var statement = connection.prepareStatement(POSTGRES_FLUSH)) {
                statement.setObject(1, keys.toArray(String[]::new));
                statement.setObject(2, roots.toArray(String[]::new));
                statement.setObject(3, partScopes.toArray(String[]::new));
                statement.setObject(4, partKeys.toArray(String[]::new));
                statement.setObject(5, partValues.toArray(String[]::new));
                statement.setObject(6, workScopes.toArray(String[]::new));
                statement.setObject(7, queues.toArray(String[]::new));
                statement.setObject(8, workIds.toArray(String[]::new));
                statement.setObject(9, readyTimes.toArray(Long[]::new));
                statement.setObject(10, workValues.toArray(String[]::new));
                write(statement, "mutation.flush", false);
            }
        }

        private final Map<String, SessionChanges> eventChanges = new TreeMap<>();

        private SessionChanges sessionChanges(SessionKey session) {
            return eventChanges.computeIfAbsent(
                    SessionCommittedLog.key(session), key -> new SessionChanges(session));
        }

        private void flushSessionEvents() throws SQLException {
            for (var entry : eventChanges.entrySet()) {
                // All domain scopes are already enlisted. Order the feed locks by storage key.
                var feed = open(entry.getKey());
                var changes = entry.getValue();
                var events = SessionCommittedLog.append(feed, changes.events);
                SessionCommittedLog.prune(feed, changes.prunes);
                eventPush.publish(connection, changes.session, events);
            }
        }

        private Parts open(String key) throws SQLException {
            if (key == null || key.length() > 512)
                throw new IllegalArgumentException("Invalid record key");
            var existing = opened.get(key);
            if (existing != null) return existing;

            LockedRecord record;
            if (writable) {
                record = dialect == Dialect.POSTGRESQL ? lockRecord(this, key) : null;
                if (record == null) {
                    // The insert also starts a SQLite write transaction before its first read.
                    try (var statement =
                            connection.prepareStatement(
                                    "INSERT INTO durable_records(record_key,payload) VALUES"
                                            + " (?,NULL) ON CONFLICT(record_key) DO NOTHING")) {
                        statement.setString(1, key);
                        write(statement, "root.create", false);
                    }
                    record = lockRecord(this, key);
                    if (record == null) throw new SQLException("Missing transaction record");
                }
            } else {
                try (var statement =
                        connection.prepareStatement(
                                "SELECT (SELECT payload FROM durable_records WHERE record_key=?), "
                                        + clockExpression())) {
                    statement.setString(1, key);
                    try (var rows = statement.executeQuery()) {
                        rows.next();
                        record = new LockedRecord(rows.getString(1), rows.getLong(2));
                    }
                }
            }
            var parts = new Parts(this, key, record.now(), record.payload());
            opened.put(key, parts);
            return parts;
        }
    }

    private record LockedRecord(String payload, long now) {}

    private LockedRecord lockRecord(Scopes scopes, String key) throws SQLException {
        // The outer expression is evaluated after the CTE has obtained the lock.
        String sql =
                dialect == Dialect.POSTGRESQL
                        ? "WITH locked AS (SELECT payload FROM durable_records WHERE record_key=?"
                                + " FOR UPDATE) SELECT payload, "
                                + POSTGRES_TIME
                                + " FROM locked"
                        : "SELECT payload, "
                                + SQLITE_TIME
                                + " FROM durable_records WHERE record_key=?";
        try (var statement = scopes.connection.prepareStatement(sql)) {
            statement.setString(1, key);
            try (var rows = scopes.query(statement, "root.lock")) {
                return rows.next() ? new LockedRecord(rows.getString(1), rows.getLong(2)) : null;
            }
        }
    }

    private String clockExpression() {
        return dialect == Dialect.POSTGRESQL ? POSTGRES_TIME : SQLITE_TIME;
    }

    private record WorkIdentity(String queue, String id) {}

    private record ScheduledWork(long readyAt, String payload) {}

    private final class Parts implements Transaction {
        private final Scopes scopes;
        private final Connection connection;
        private final String scope;
        private final long now;
        private final String originalRoot;
        private String rootPayload;
        private final Map<String, String> reads = new LinkedHashMap<>();
        private final Map<String, String> writes = new LinkedHashMap<>();
        private final Map<WorkIdentity, ScheduledWork> work = new LinkedHashMap<>();

        Parts(Scopes scopes, String scope, long now, String rootPayload) {
            this.scopes = scopes;
            this.connection = scopes.connection;
            this.scope = scope;
            this.now = now;
            this.rootPayload = rootPayload;
            this.originalRoot = rootPayload;
        }

        @Override
        public void appendSessionEvent(String stream, PublicEvent event) {
            if (eventPush != null) {
                requireWritable();
                scopes.sessionChanges(event.session())
                        .events
                        .add(new SessionCommittedLog.Entry(stream, event));
            }
        }

        @Override
        public void pruneSessionEvents(SessionKey session, String stream, long through) {
            if (eventPush != null) {
                requireWritable();
                scopes.sessionChanges(session)
                        .prunes
                        .add(new SessionCommittedLog.Prune(stream, through));
            }
        }

        @Override
        public Transaction scope(String key) {
            try {
                return scopes.open(key);
            } catch (SQLException error) {
                throw unavailable(error);
            }
        }

        public long now() {
            return now;
        }

        public JsonNode get(String part) {
            if (part.isEmpty()) return rootPayload == null ? null : DurableJson.parse(rootPayload);
            if (reads.containsKey(part)) {
                String payload = reads.get(part);
                return payload == null ? null : DurableJson.parse(payload);
            }
            try (var statement =
                    connection.prepareStatement(
                            "SELECT payload FROM durable_parts WHERE record_key=? AND"
                                    + " part_key=?")) {
                statement.setString(1, scope);
                statement.setString(2, part);
                try (var rows =
                        scopes.query(
                                statement,
                                scopes.timing == null ? null : "part.get." + partType(part))) {
                    String payload = rows.next() ? rows.getString(1) : null;
                    reads.put(part, payload);
                    return payload == null ? null : DurableJson.parse(payload);
                }
            } catch (SQLException error) {
                throw unavailable(error);
            }
        }

        @Override
        public void prefetch(List<String> parts) {
            var missing =
                    parts.stream()
                            .filter(part -> !part.isEmpty() && !reads.containsKey(part))
                            .distinct()
                            .toList();
            // Keep bound parameters within SQLite and PostgreSQL limits.
            for (int start = 0; start < missing.size(); start += 256) {
                var batch = missing.subList(start, Math.min(start + 256, missing.size()));
                String parameters = String.join(",", Collections.nCopies(batch.size(), "?"));
                try (var statement =
                        connection.prepareStatement(
                                "SELECT part_key,payload FROM durable_parts WHERE record_key=?"
                                        + " AND part_key IN ("
                                        + parameters
                                        + ")")) {
                    statement.setString(1, scope);
                    for (int i = 0; i < batch.size(); i++) statement.setString(i + 2, batch.get(i));
                    try (var rows = scopes.query(statement, "part.prefetch")) {
                        while (rows.next()) reads.put(rows.getString(1), rows.getString(2));
                    }
                    for (String part : batch) reads.putIfAbsent(part, null);
                } catch (SQLException error) {
                    throw unavailable(error);
                }
            }
        }

        public void put(String part, JsonNode value) {
            requireWritable();
            if (part.length() > 512)
                throw new IllegalArgumentException("Part key exceeds 512 characters");
            String payload = value == null || value.isNull() ? null : value.toString();
            if (part.isEmpty()) rootPayload = payload;
            else {
                writes.put(part, payload);
                reads.put(part, payload);
            }
        }

        private void requireWritable() {
            if (!scopes.writable)
                throw new IllegalStateException("Cannot mutate a read-only snapshot");
        }

        private void flushParts() {
            if (writes.isEmpty()) return;
            try (var upsert =
                            connection.prepareStatement(
                                    "INSERT INTO durable_parts(record_key,part_key,payload)"
                                            + " VALUES (?,?,?) ON CONFLICT(record_key,part_key) DO"
                                            + " UPDATE SET payload=excluded.payload");
                    var delete =
                            connection.prepareStatement(
                                    "DELETE FROM durable_parts WHERE record_key=? AND"
                                            + " part_key=?")) {
                for (var entry : writes.entrySet()) {
                    String payload = entry.getValue();
                    var statement = payload == null ? delete : upsert;
                    statement.setString(1, scope);
                    statement.setString(2, entry.getKey());
                    if (payload != null) statement.setString(3, payload);
                    statement.addBatch();
                }
                scopes.write(upsert, "part.upsert", true);
                scopes.write(delete, "part.delete", true);
                writes.clear();
            } catch (SQLException e) {
                throw unavailable(e);
            }
        }

        private void flush() throws SQLException {
            flushParts();
            flushWork();
            if (!Objects.equals(originalRoot, rootPayload)) {
                try (var statement =
                        connection.prepareStatement(
                                "UPDATE durable_records SET payload=? WHERE record_key=?")) {
                    statement.setString(1, rootPayload);
                    statement.setString(2, scope);
                    scopes.write(statement, "root.update", false);
                }
            }
        }

        public List<String> keys(String prefix, String after, int limit) {
            return keys(KeyRange.after(prefix, after), limit);
        }

        @Override
        public List<String> keysBefore(String prefix, String before, int limit) {
            return keys(KeyRange.before(prefix, before), limit);
        }

        private List<String> keys(KeyRange range, int limit) {
            checkLimit(limit);
            flushParts();
            String key = orderedKey("part_key");
            try (var s =
                    connection.prepareStatement(
                            "SELECT part_key FROM durable_parts WHERE record_key=? AND "
                                    + range.sql(key))) {
                s.setString(1, scope);
                range.bind(s, 2, limit);
                try (var rs =
                        scopes.query(
                                s,
                                scopes.timing == null
                                        ? null
                                        : "part.keys." + partType(range.prefix()))) {
                    var keys = new ArrayList<String>();
                    while (rs.next()) keys.add(rs.getString(1));
                    return List.copyOf(keys);
                }
            } catch (SQLException e) {
                throw unavailable(e);
            }
        }

        @Override
        public List<Part> parts(String prefix, String after, int limit) {
            flushParts();
            return JdbcRecordStore.this.readParts(
                    scopes, scope, KeyRange.after(prefix, after), limit);
        }

        @Override
        public List<Part> partsBefore(String prefix, String before, int limit) {
            flushParts();
            return JdbcRecordStore.this.readParts(
                    scopes, scope, KeyRange.before(prefix, before), limit);
        }

        @Override
        public JsonNode floor(String prefix, String through) {
            flushParts();
            String key = orderedKey("part_key");
            try (var s =
                    connection.prepareStatement(
                            "SELECT payload FROM durable_parts WHERE record_key=? AND "
                                    + key
                                    + ">=? AND "
                                    + key
                                    + "<=? ORDER BY "
                                    + key
                                    + " DESC LIMIT 1")) {
                s.setString(1, scope);
                s.setString(2, prefix);
                s.setString(3, through);
                try (var rows =
                        scopes.query(
                                s,
                                scopes.timing == null ? null : "part.floor." + partType(prefix))) {
                    return rows.next() ? DurableJson.parse(rows.getString(1)) : null;
                }
            } catch (SQLException e) {
                throw unavailable(e);
            }
        }

        public void schedule(String queue, String workId, long readyAt, JsonNode value) {
            requireWritable();
            checkKey(queue, 256, "queue");
            checkKey(workId, 512, "workId");
            if (readyAt >= 0) Objects.requireNonNull(value, "work value");
            work.put(
                    new WorkIdentity(queue, workId),
                    new ScheduledWork(readyAt, readyAt < 0 ? null : value.toString()));
        }

        private void flushWork() throws SQLException {
            if (work.isEmpty()) return;
            try (var upsert =
                            connection.prepareStatement(
                                    "INSERT INTO"
                                        + " durable_work(queue,record_key,work_id,ready_at,payload)"
                                        + " VALUES (?,?,?,?,?) ON"
                                        + " CONFLICT(queue,record_key,work_id) DO UPDATE SET"
                                        + " ready_at=excluded.ready_at,payload=excluded.payload"
                                        + " WHERE durable_work.ready_at<>excluded.ready_at OR"
                                        + " durable_work.payload<>excluded.payload");
                    var delete =
                            connection.prepareStatement(
                                    "DELETE FROM durable_work WHERE queue=? AND record_key=? AND"
                                            + " work_id=?")) {
                for (var entry : work.entrySet()) {
                    var scheduled = entry.getValue();
                    var statement = scheduled.readyAt() < 0 ? delete : upsert;
                    statement.setString(1, entry.getKey().queue());
                    statement.setString(2, scope);
                    statement.setString(3, entry.getKey().id());
                    if (scheduled.readyAt() >= 0) {
                        statement.setLong(4, scheduled.readyAt());
                        statement.setString(5, scheduled.payload());
                    }
                    statement.addBatch();
                }
                scopes.write(upsert, "work.upsert", true);
                scopes.write(delete, "work.delete", true);
            }
        }
    }

    private static String partType(String part) {
        int first = part.indexOf(':');
        if (first < 0) return "part";
        if (!part.startsWith("thread-data:") && !part.startsWith("turn-data:"))
            return part.substring(0, first);
        int second = part.indexOf(':', first + 1);
        int third = part.indexOf(':', second + 1);
        return third < 0 ? "data" : part.substring(second + 1, third);
    }

    @Override
    public Optional<Boolean> hasScheduledWork(String queue) {
        checkKey(queue, 256, "queue");
        try (var c = connect();
                var s = c.prepareStatement("SELECT 1 FROM durable_work WHERE queue=? LIMIT 1")) {
            s.setString(1, queue);
            try (var rs = s.executeQuery()) {
                return Optional.of(rs.next());
            }
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    @Override
    public List<Work> ready(String queue, int limit) {
        return ready(queue, null, limit);
    }

    @Override
    public List<Work> ready(String queue, String scope, int limit) {
        checkKey(queue, 256, "queue");
        checkLimit(limit);
        String scopeFilter = scope == null ? "" : " AND record_key=?";
        try (var c = connect();
                var s =
                        c.prepareStatement(
                                "SELECT record_key,work_id,ready_at,payload FROM durable_work"
                                        + " WHERE queue=? AND ready_at<=(SELECT "
                                        + clockExpression()
                                        + ")"
                                        + scopeFilter
                                        + " ORDER BY ready_at,record_key,work_id LIMIT ?")) {
            s.setString(1, queue);
            if (scope != null) s.setString(2, scope);
            s.setInt(scope == null ? 2 : 3, limit);
            try (var rs = s.executeQuery()) {
                var result = new ArrayList<Work>();
                while (rs.next())
                    result.add(
                            new Work(
                                    rs.getString(1),
                                    rs.getString(2),
                                    rs.getLong(3),
                                    DurableJson.parse(rs.getString(4))));
                return List.copyOf(result);
            }
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    @Override
    public Map<String, JsonNode> createScopes(List<ScopeSeed> seeds, String operation) {
        if (seeds.isEmpty()) return Map.of();
        if (dialect != Dialect.POSTGRESQL) return RecordStore.super.createScopes(seeds, operation);
        checkLimit(seeds.size());
        var ordered = seeds.stream().sorted(Comparator.comparing(ScopeSeed::scope)).toList();
        if (ordered.stream().map(ScopeSeed::scope).distinct().count() != ordered.size())
            throw new IllegalArgumentException("Duplicate initial scope");
        return transact(
                true,
                TransactionTiming.create(operation, ""),
                scopes -> {
                    String[] keys = new String[ordered.size()];
                    String[] roots = new String[ordered.size()];
                    var partScopes = new ArrayList<String>();
                    var partKeys = new ArrayList<String>();
                    var partValues = new ArrayList<String>();
                    var workScopes = new ArrayList<String>();
                    var queues = new ArrayList<String>();
                    var workIds = new ArrayList<String>();
                    var readyTimes = new ArrayList<Long>();
                    var workValues = new ArrayList<String>();
                    long now;
                    try (var s = scopes.connection.prepareStatement("SELECT " + POSTGRES_TIME);
                            var rows = scopes.query(s, "seed.clock")) {
                        rows.next();
                        now = rows.getLong(1);
                    }
                    for (int i = 0; i < ordered.size(); i++) {
                        var seed = ordered.get(i);
                        keys[i] = seed.scope();
                        var scope = seed.initialize().apply(now);
                        roots[i] = scope.root().toString();
                        for (var part : scope.parts()) {
                            partScopes.add(seed.scope());
                            partKeys.add(part.key());
                            partValues.add(part.value().toString());
                        }
                        for (var work : scope.work()) {
                            workScopes.add(seed.scope());
                            queues.add(work.queue());
                            workIds.add(work.workId());
                            readyTimes.add(work.readyAt());
                            workValues.add(work.value().toString());
                        }
                    }
                    var absent = new HashSet<>(List.of(keys));
                    try (var s = scopes.connection.prepareStatement(POSTGRES_CREATE_SCOPES)) {
                        s.setObject(1, keys);
                        s.setObject(2, roots);
                        s.setObject(3, partScopes.toArray(String[]::new));
                        s.setObject(4, partKeys.toArray(String[]::new));
                        s.setObject(5, partValues.toArray(String[]::new));
                        s.setObject(6, workScopes.toArray(String[]::new));
                        s.setObject(7, queues.toArray(String[]::new));
                        s.setObject(8, workIds.toArray(String[]::new));
                        s.setObject(9, readyTimes.toArray(Long[]::new));
                        s.setObject(10, workValues.toArray(String[]::new));
                        try (var rows = scopes.query(s, "seed.create")) {
                            while (rows.next()) absent.remove(rows.getString(1));
                        }
                    }
                    var existing = new LinkedHashMap<String, JsonNode>();
                    if (!absent.isEmpty()) {
                        try (var s =
                                scopes.connection.prepareStatement(
                                        "SELECT record_key,payload FROM durable_records WHERE"
                                                + " record_key=ANY(?::text[])")) {
                            s.setObject(1, absent.toArray(String[]::new));
                            try (var rows = scopes.query(s, "seed.conflicts")) {
                                while (rows.next())
                                    existing.put(
                                            rows.getString(1),
                                            DurableJson.parse(rows.getString(2)));
                            }
                        }
                        if (existing.size() != absent.size())
                            throw new SQLException("Missing scope conflict");
                    }
                    return existing;
                });
    }

    @Override
    public <T> List<T> claimReady(String queue, int limit, BiFunction<Work, Transaction, T> claim) {
        return claimReady(queue, limit, null, claim);
    }

    @Override
    public <T> List<T> claimReady(
            String queue,
            int limit,
            Function<JsonNode, List<String>> parts,
            BiFunction<Work, Transaction, T> claim) {
        if (dialect != Dialect.POSTGRESQL) return RecordStore.super.claimReady(queue, limit, claim);
        checkKey(queue, 256, "queue");
        checkLimit(limit);
        return transact(
                true,
                TransactionTiming.create("work.claim-ready", ""),
                scopes -> {
                    String sql =
                            "SELECT w.record_key,w.work_id,w.ready_at,w.payload,r.payload,"
                                    + POSTGRES_TIME
                                    + " FROM durable_work w JOIN durable_records r"
                                    + " USING(record_key) WHERE w.queue=? AND w.ready_at<=(SELECT "
                                    + POSTGRES_TIME
                                    + ") ORDER BY w.ready_at,w.record_key,w.work_id LIMIT ? FOR"
                                    + " UPDATE OF r SKIP LOCKED";
                    var ready = new ArrayList<Work>();
                    try (var s = scopes.connection.prepareStatement(sql)) {
                        s.setString(1, queue);
                        s.setInt(2, limit);
                        try (var rows = scopes.query(s, "work.lock-ready")) {
                            while (rows.next()) {
                                var key = rows.getString(1);
                                ready.add(
                                        new Work(
                                                key,
                                                rows.getString(2),
                                                rows.getLong(3),
                                                DurableJson.parse(rows.getString(4))));
                                if (!scopes.opened.containsKey(key))
                                    scopes.opened.put(
                                            key,
                                            new Parts(
                                                    scopes,
                                                    key,
                                                    rows.getLong(6),
                                                    rows.getString(5)));
                            }
                        }
                    }
                    if (parts != null) prefetchReadyParts(scopes, parts);
                    var results = new ArrayList<T>();
                    for (var work : ready) {
                        var value = claim.apply(work, scopes.opened.get(work.scope()));
                        if (value != null) results.add(value);
                    }
                    return results;
                });
    }

    private void prefetchReadyParts(Scopes scopes, Function<JsonNode, List<String>> select)
            throws SQLException {
        var scopeKeys = new ArrayList<String>();
        var partKeys = new ArrayList<String>();
        for (var entry : scopes.opened.entrySet()) {
            var tx = entry.getValue();
            var root = tx.get("");
            if (root == null) continue;
            for (var key : select.apply(root)) {
                if (key.isEmpty() || tx.reads.containsKey(key)) continue;
                scopeKeys.add(entry.getKey());
                partKeys.add(key);
                tx.reads.put(key, null);
            }
        }
        if (partKeys.isEmpty()) return;
        try (var statement =
                scopes.connection.prepareStatement(
                        "SELECT p.record_key,p.part_key,p.payload FROM unnest(?::text[],?::text[])"
                                + " AS requested(record_key,part_key) JOIN durable_parts p"
                                + " USING(record_key,part_key)")) {
            statement.setObject(1, scopeKeys.toArray(String[]::new));
            statement.setObject(2, partKeys.toArray(String[]::new));
            try (var rows = scopes.query(statement, "part.prefetch-ready")) {
                while (rows.next()) {
                    scopes.opened
                            .get(rows.getString(1))
                            .reads
                            .put(rows.getString(2), rows.getString(3));
                }
            }
        }
    }

    @Override
    public <T> List<T> mutateScopes(
            List<String> keys, String operation, BiFunction<String, Transaction, T> change) {
        if (keys.isEmpty()) return List.of();
        if (dialect != Dialect.POSTGRESQL)
            return RecordStore.super.mutateScopes(keys, operation, change);
        return transact(
                true,
                TransactionTiming.create(operation, ""),
                scopes -> {
                    try (var s =
                            scopes.connection.prepareStatement(
                                    "WITH locked AS MATERIALIZED (SELECT record_key,payload FROM"
                                        + " durable_records WHERE record_key=ANY(?::text[]) ORDER"
                                        + " BY record_key FOR UPDATE) SELECT record_key,payload,"
                                            + POSTGRES_TIME
                                            + " FROM locked")) {
                        s.setObject(1, keys.toArray(String[]::new));
                        try (var rows = scopes.query(s, "root.lock-batch")) {
                            while (rows.next()) {
                                var key = rows.getString(1);
                                scopes.opened.put(
                                        key,
                                        new Parts(scopes, key, rows.getLong(3), rows.getString(2)));
                            }
                        }
                    }
                    var results = new ArrayList<T>();
                    for (var key : keys) results.add(change.apply(key, scopes.open(key)));
                    return results;
                });
    }

    private static void checkLimit(int limit) {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("Limit must be 1..1000");
    }

    private static void checkKey(String value, int limit, String name) {
        if (value == null || value.isBlank() || value.length() > limit)
            throw new IllegalArgumentException("Invalid " + name);
    }

    @Override
    public List<String> keys(String prefix, String after, int limit) {
        return keys(KeyRange.after(prefix, after), limit);
    }

    @Override
    public List<String> keysBefore(String prefix, String before, int limit) {
        return keys(KeyRange.before(prefix, before), limit);
    }

    private List<String> keys(KeyRange range, int limit) {
        checkLimit(limit);
        String key = orderedKey("record_key");
        try (Connection c = connect();
                var s =
                        c.prepareStatement(
                                "SELECT record_key FROM durable_records WHERE payload IS NOT NULL"
                                        + " AND "
                                        + range.sql(key))) {
            range.bind(s, 1, limit);
            try (var rs = s.executeQuery()) {
                List<String> result = new ArrayList<>();
                while (rs.next()) result.add(rs.getString(1));
                return List.copyOf(result);
            }
        } catch (SQLException e) {
            throw unavailable(e);
        }
    }

    private String orderedKey(String column) {
        return dialect == Dialect.POSTGRESQL ? column + " COLLATE \"C\"" : column;
    }

    private record KeyRange(String prefix, String end, String cursor, boolean descending) {
        static KeyRange after(String prefix, String after) {
            return new KeyRange(prefix, prefixEnd(prefix), after == null ? "" : after, false);
        }

        static KeyRange before(String prefix, String before) {
            return new KeyRange(prefix, prefixEnd(prefix), before, true);
        }

        String sql(String key) {
            // Keep both bounds in SQL: UTF-16 String ordering can disagree with UTF-8 key order.
            String seek = cursor == null ? "" : " AND " + key + (descending ? "<?" : ">?");
            String upper = end == null ? "" : " AND " + key + "<?";
            String lower = prefix.isEmpty() ? ">?" : ">=?";
            return key
                    + lower
                    + seek
                    + upper
                    + " ORDER BY "
                    + key
                    + (descending ? " DESC" : "")
                    + " LIMIT ?";
        }

        void bind(PreparedStatement statement, int index, int limit) throws SQLException {
            statement.setString(index++, prefix);
            if (cursor != null) statement.setString(index++, cursor);
            if (end != null) statement.setString(index++, end);
            statement.setInt(index, limit);
        }
    }

    /** Exclusive upper bound under UTF-8 byte order, including supplementary characters. */
    private static String prefixEnd(String prefix) {
        for (int end = prefix.length(); end > 0; ) {
            int codePoint = prefix.codePointBefore(end);
            end -= Character.charCount(codePoint);
            if (codePoint < Character.MAX_CODE_POINT) {
                int next = codePoint == 0xD7FF ? 0xE000 : codePoint + 1;
                return prefix.substring(0, end) + Character.toString(next);
            }
        }
        return null;
    }

    private static DurableException unavailable(SQLException cause) {
        return new DurableException(
                DurableException.Code.UNAVAILABLE, "Durable database transaction failed", cause);
    }
}
