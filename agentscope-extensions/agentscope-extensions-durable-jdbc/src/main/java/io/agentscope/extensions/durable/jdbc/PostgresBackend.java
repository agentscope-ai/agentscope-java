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

import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.Wakeups;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.extensions.jdbc.dialect.vendor.PostgresDialect;
import io.agentscope.extensions.jdbc.durable.JdbcDurableBackend;
import java.util.function.BiConsumer;
import javax.sql.DataSource;

/** @deprecated Use {@link JdbcDurableBackend}. */
@Deprecated(since = "2.1", forRemoval = true)
public final class PostgresBackend {
    private PostgresBackend() {}

    public static Builder builder() {
        return new Builder();
    }

    public static void initializeSchema(DataSource source) {
        try (var ignored = builder().dataSource(source).initializeSchema(true).build()) {
            // The caller owns the pool.
        }
    }

    public static final class Builder {
        private final JdbcDurableBackend.Builder delegate =
                JdbcDurableBackend.builder().dialect(new PostgresDialect());

        public Builder dataSource(DataSource value) {
            delegate.dataSource(value);
            return this;
        }

        public Builder notifications(Wakeups value) {
            delegate.notifications(value);
            return this;
        }

        public Builder initializeSchema(boolean value) {
            delegate.initializeSchema(value);
            return this;
        }

        public Builder onNotificationError(BiConsumer<SessionKey, Throwable> value) {
            delegate.onNotificationError(value);
            return this;
        }

        public Builder objects(ObjectStore value) {
            delegate.objects(value);
            return this;
        }

        public Builder sessionEventPush(DataSource listeners, byte[] key) {
            delegate.sessionEventPush(listeners, key);
            return this;
        }

        public SessionBackend build() {
            return delegate.build();
        }
    }
}
