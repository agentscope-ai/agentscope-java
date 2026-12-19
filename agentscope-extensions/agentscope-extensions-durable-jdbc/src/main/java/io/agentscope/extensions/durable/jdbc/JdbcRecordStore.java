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

import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.extensions.jdbc.dialect.vendor.PostgresDialect;
import io.agentscope.extensions.jdbc.dialect.vendor.SqliteDialect;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Properties;
import javax.sql.DataSource;

/** @deprecated Use {@link io.agentscope.extensions.jdbc.durable.JdbcRecordStore}. */
@Deprecated(since = "2.1", forRemoval = true)
public final class JdbcRecordStore extends io.agentscope.extensions.jdbc.durable.JdbcRecordStore {
    public enum Dialect {
        SQLITE,
        POSTGRESQL
    }

    @FunctionalInterface
    public interface Connections {
        Connection open() throws SQLException;
    }

    static final long DRAIN_TIMEOUT_MILLIS =
            io.agentscope.extensions.jdbc.durable.JdbcRecordStore.DRAIN_TIMEOUT_MILLIS;

    public JdbcRecordStore(Connections connections, Dialect dialect) {
        this(connections, dialect, true);
    }

    public JdbcRecordStore(Connections connections, Dialect dialect, boolean initializeSchema) {
        super(
                connections::open,
                switch (Objects.requireNonNull(dialect)) {
                    case SQLITE -> new SqliteDialect();
                    case POSTGRESQL -> new PostgresDialect();
                },
                initializeSchema);
    }

    public JdbcRecordStore(
            DataSource source, AbstractJdbcDialect dialect, boolean initializeSchema) {
        super(source, dialect, initializeSchema);
    }

    public static JdbcRecordStore sqlite(Path file) {
        return new JdbcRecordStore(sqliteConnections(file)::open, Dialect.SQLITE);
    }

    public static JdbcRecordStore postgres(String url, Properties credentials) {
        return new JdbcRecordStore(postgresConnections(url, credentials)::open, Dialect.POSTGRESQL);
    }
}
