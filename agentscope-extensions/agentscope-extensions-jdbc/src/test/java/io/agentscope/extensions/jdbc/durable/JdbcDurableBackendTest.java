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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.Wakeups;
import io.agentscope.extensions.jdbc.H2TestSupport;
import io.agentscope.extensions.jdbc.dialect.vendor.H2Dialect;
import org.junit.jupiter.api.Test;

class JdbcDurableBackendTest {
    @Test
    void discoversOnlyDurableTablesAndLeavesThePoolOpen() throws Exception {
        var source = H2TestSupport.createDataSource("durable_factory");
        assertThrows(IllegalStateException.class, () -> JdbcDurableBackend.from(source));
        JdbcDurableBackend.initializeSchema(source);
        try (var backend = JdbcDurableBackend.from(source)) {
            assertEquals("h2", backend.capabilities().storage());
        }
        try (var c = source.getConnection();
                var s = c.createStatement();
                var rows = s.executeQuery("SELECT COUNT(*) FROM durable_records")) {
            assertTrue(rows.next());
        }
    }

    @Test
    void acceptsCustomDialectAndBorrowedWakeups() {
        var source = H2TestSupport.createDataSource("durable_explicit");
        var hints = Wakeups.local();
        var custom =
                new H2Dialect() {
                    @Override
                    public String durableName() {
                        return "custom";
                    }
                };
        try (var backend =
                JdbcDurableBackend.builder()
                        .dataSource(source)
                        .dialect(custom)
                        .initializeSchema(true)
                        .notifications(hints)
                        .build()) {
            assertEquals("custom", backend.capabilities().storage());
            assertSame(hints, backend.wakeups());
        }
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        JdbcDurableBackend.builder()
                                .dataSource(source)
                                .sessionEventPush(source, new byte[32])
                                .build());
    }
}
