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
package io.agentscope.extensions.jdbc.dialect.vendor;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.agentscope.extensions.jdbc.H2TestSupport;
import io.agentscope.harness.agent.sandbox.SandboxLease;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Issue #111: {@link MysqlDialect#tryEnter} must fall back to the portable table-based lock
 * of {@code AbstractJdbcDialect} when {@code GET_LOCK()} fails — OceanBase MySQL mode does
 * not provide the function and would otherwise fail every sandbox acquisition.
 *
 * <p>H2 stands in for OceanBase here: it has no {@code GET_LOCK()} either, so the native
 * statement fails with a function-not-found {@link SQLException} exactly the way OB does,
 * while every table-lock statement executes with real SQL semantics.
 */
@DisplayName("MysqlDialect GET_LOCK failure falls back to table lock")
class MysqlDialectGetLockFallbackTest {

    private DataSource ds;

    @BeforeEach
    void setUp() {
        ds = H2TestSupport.createDataSource("mysql_dialect_fallback");
    }

    private MysqlDialect newDialect() {
        MysqlDialect dialect = new MysqlDialect();
        dialect.bindDataSource(ds);
        return dialect;
    }

    @Test
    @DisplayName("tryEnter falls back to the table lock when GET_LOCK is unavailable")
    void tryEnterFallsBackToTableLock() throws Exception {
        SandboxLease lease = newDialect().tryEnter("issue111:fallback", 5);
        assertNotNull(lease, "table-lock fallback lease must be acquired");
        lease.close();
    }

    @Test
    @DisplayName("fallback lock is mutually exclusive and frees up after release")
    void fallbackLockIsMutuallyExclusive() throws Exception {
        SandboxLease held = newDialect().tryEnter("issue111:mutex", 5);
        try {
            var contender = newDialect();
            assertThrows(
                    InterruptedException.class,
                    () -> contender.tryEnter("issue111:mutex", 1),
                    "contender must time out while the fallback lock is held");
        } finally {
            held.close();
        }
        // Freed up: a fresh acquirer succeeds now.
        SandboxLease acquired = newDialect().tryEnter("issue111:mutex", 5);
        acquired.close();
    }
}
