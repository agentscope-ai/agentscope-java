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

package io.agentscope.extensions.jdbc.durable;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.Wakeups;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.BiConsumer;
import javax.sql.DataSource;

/**
 * Durable backend assembly using a host-owned DataSource and optional notification transport.
 * Closing the backend returns its resources without closing the supplied pool or transport.
 */
public final class JdbcDurableBackend {
    private JdbcDurableBackend() {}

    public static Builder builder() {
        return new Builder();
    }

    /** Opens an existing schema using the JDBC provider selected from database metadata. */
    public static SessionBackend from(DataSource source) {
        return builder().dataSource(source).build();
    }

    /** Provision only Durable tables with a deployment credential. */
    public static void initializeSchema(DataSource source) {
        AbstractJdbcDialect.from(source).enableBaseTables(false).enableDurableTables(true).build();
    }

    public static final class Builder {
        private AbstractJdbcDialect dialect;

        /** Explicit provider for drivers with ambiguous metadata. */
        public Builder dialect(AbstractJdbcDialect value) {
            dialect = Objects.requireNonNull(value);
            return this;
        }

        /** Live events belong to the runtime. The caller closes its backend separately. */
        public DurableRuntime.Builder runtime(LiveEvents events) {
            Objects.requireNonNull(events);
            return DurableRuntime.builder().backend(build()).liveEvents(events);
        }

        private DataSource dataSource;
        private DataSource eventListeners;
        private byte[] eventKey;
        private ObjectStore objects;
        private Wakeups notifications;
        private boolean initializeSchema;
        private BiConsumer<SessionKey, Throwable> errors =
                (session, error) ->
                        System.getLogger(JdbcDurableBackend.class.getName())
                                .log(
                                        System.Logger.Level.WARNING,
                                        "Durable notification failed; polling remains active",
                                        error);

        /** Borrows a connection per operation. Schema selection belongs to the DataSource. */
        public Builder dataSource(DataSource value) {
            dataSource = Objects.requireNonNull(value);
            return this;
        }

        /** Borrowed transport, for example RocketMqWakeups; defaults to process-local hints. */
        public Builder notifications(Wakeups value) {
            notifications = Objects.requireNonNull(value);
            return this;
        }

        /** Opt in for development/provisioning identities with DDL permissions; defaults to false. */
        public Builder initializeSchema(boolean value) {
            initializeSchema = value;
            return this;
        }

        public Builder onNotificationError(BiConsumer<SessionKey, Throwable> value) {
            errors = Objects.requireNonNull(value);
            return this;
        }

        /** Borrowed immutable content store. Defaults to the transactional database store. */
        public Builder objects(ObjectStore value) {
            objects = Objects.requireNonNull(value);
            return this;
        }

        /**
         * Enables committed Session event push. All writers use the same deployment key and
         * direct or session-pooled PostgreSQL listener connections.
         */
        public Builder sessionEventPush(DataSource listeners, byte[] key) {
            eventListeners = Objects.requireNonNull(listeners);
            eventKey = Objects.requireNonNull(key).clone();
            return this;
        }

        public SessionBackend build() {
            Objects.requireNonNull(dataSource, "dataSource");
            var selected = dialect;
            if (selected == null) {
                selected =
                        AbstractJdbcDialect.from(dataSource)
                                .enableBaseTables(false)
                                .enableDurableTables(true)
                                .autoCreateTable(initializeSchema)
                                .build();
            }
            if (dialect != null) selected.bindDataSource(dataSource);
            if (eventListeners != null && !selected.durablePush()) {
                throw new IllegalArgumentException(
                        "Session push requires a PostgreSQL-compatible dialect");
            }
            var records =
                    new JdbcRecordStore(
                            dataSource::getConnection,
                            selected,
                            dialect != null && initializeSchema,
                            eventListeners == null
                                    ? null
                                    : new PostgresSessionEventPush(eventListeners, eventKey));
            var backend =
                    objects == null
                            ? new TransactionalSessionBackend(records)
                            : new TransactionalSessionBackend(records, objects);
            return backend.withWakeups(
                    notifications == null ? Wakeups.local() : notifications, errors);
        }
    }

    /**
     * Opens or creates directory/durable.db, preserving the same sessions across restarts.
     * New objects are stored in SQLite on Windows and in directory/objects elsewhere.
     * Close the returned backend after its runtimes/observers. No external services are required.
     */
    public static SessionBackend local(Path directory) {
        var path = Objects.requireNonNull(directory).toAbsolutePath().normalize();
        var records = JdbcRecordStore.sqlite(path.resolve("durable.db"));
        return new TransactionalSessionBackend(
                        records, localObjects(path.resolve("objects"), records))
                .withWakeups(Wakeups.local());
    }

    private static ObjectStore localObjects(Path directory, JdbcRecordStore records) {
        var files = new FileObjectStore(directory);
        // POSIX can fsync directories; keep the file object store as-is.
        if (!directory.getFileSystem().getSeparator().equals("\\")) return files;
        // Windows cannot open a directory for fsync, so new objects go to SQLite while the
        // public store id stays "files". Reads try the database first, then fall back to files
        // for directories copied from another host.
        var database = new RecordObjectStore(records);
        return new ObjectStore() {
            @Override
            public String id() {
                return files.id();
            }

            @Override
            public Reference put(String scope, byte[] bytes) {
                return withStore(database.put(scope, bytes), id());
            }

            @Override
            public byte[] read(Reference reference) {
                if (!id().equals(reference.store()))
                    throw new DurableException(
                            DurableException.Code.INVALID, "Object store differs");
                try {
                    return database.read(withStore(reference, database.id()));
                } catch (DurableException failure) {
                    if (failure.code() != DurableException.Code.NOT_FOUND) throw failure;
                    return files.read(reference);
                }
            }
        };
    }

    private static ObjectStore.Reference withStore(ObjectStore.Reference reference, String store) {
        return new ObjectStore.Reference(
                store, reference.scope(), reference.digest(), reference.size());
    }
}
