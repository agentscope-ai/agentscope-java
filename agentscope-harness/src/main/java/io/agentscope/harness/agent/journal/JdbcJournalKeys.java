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
package io.agentscope.harness.agent.journal;

import java.sql.SQLException;
import javax.sql.DataSource;

/** Key-only probes for a configured SQL store table. Neither query reads journal payloads. */
public final class JdbcJournalKeys {
    private final DataSource dataSource;
    private final String table;
    private volatile Width width;

    /** table is the adapter's validated, possibly schema-qualified SQL identifier. */
    public JdbcJournalKeys(DataSource dataSource, String table) {
        this.dataSource = dataSource;
        this.table = table;
    }

    private record Width(int characters, boolean utf16) {}

    public boolean fits(String key) {
        var observed = width;
        if (observed == null) {
            try (var c = dataSource.getConnection();
                    var st = c.createStatement();
                    var rs = st.executeQuery("SELECT item_key FROM " + table + " WHERE 1=0")) {
                int precision = rs.getMetaData().getPrecision(1);
                observed =
                        new Width(
                                precision > 0 ? precision : Integer.MAX_VALUE,
                                "H2".equals(c.getMetaData().getDatabaseProductName()));
                width = observed;
            } catch (SQLException e) {
                throw new IllegalStateException("Cannot inspect journal item_key width", e);
            }
        }
        return key.length() <= observed.characters()
                || (!observed.utf16()
                        && key.codePointCount(0, key.length()) <= observed.characters());
    }

    public boolean exists(String namespace, String key) {
        String sql = "SELECT 1 FROM " + table + " WHERE namespace_path = ? AND item_key = ?";
        try (var c = dataSource.getConnection();
                var st = c.prepareStatement(sql)) {
            st.setString(1, namespace);
            st.setString(2, key);
            try (var rs = st.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot check legacy journal key", e);
        }
    }
}
