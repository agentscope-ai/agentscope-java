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
package io.agentscope.extensions.jdbc.dialect;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agentscope.extensions.jdbc.dialect.vendor.H2Dialect;
import java.sql.Connection;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DurableTransactionTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void restoresIsolationOnPhysicalConnection(boolean commit) throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:");
        var pool = ds.getPooledConnection();
        try {
            var dialect = new H2Dialect();
            try (var c = pool.getConnection();
                    var settings = dialect.prepareDurableTransaction(c, false)) {
                assertEquals(Connection.TRANSACTION_SERIALIZABLE, c.getTransactionIsolation());
                c.setAutoCommit(false);
                try (var statement = c.createStatement()) {
                    statement.execute("SELECT " + dialect.durableClock());
                }
                if (commit) c.commit();
                else c.rollback();
            }
            try (var next = pool.getConnection()) {
                assertEquals(Connection.TRANSACTION_READ_COMMITTED, next.getTransactionIsolation());
            }
        } finally {
            pool.close();
        }
    }
}
