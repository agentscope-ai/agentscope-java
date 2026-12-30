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
package io.agentscope.durable.examples.superagent;

import io.agentscope.durable.DurableJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.StringJoiner;

/** Local order export query and regression data used by the ticket's workers. */
final class OrderExport {
    private final Path candidate;

    OrderExport(Path directory) {
        candidate = directory.resolve("candidate.sql");
    }

    String reproduce() throws Exception {
        var baseline = runQuery(resource("export.sql"));
        return Integer.toString(baseline.rows());
    }

    String financeHeader() throws IOException {
        return resource("finance.csv").lines().findFirst().orElseThrow();
    }

    String fix(String task) throws Exception {
        var evidence = DurableJson.parse(task);
        String constraint = evidence.required("constraint").asText();
        boolean draft = constraint.isEmpty();
        if (evidence.required("rows").asInt() != 1000
                || !financeHeader().equals(evidence.required("header").asText())
                || (!draft && !SuperAgentExample.FINANCE.equals(constraint))) {
            throw new IllegalStateException(
                    "Missing reproduction or finance evidence for " + SuperAgentExample.TICKET_NO);
        }
        String sql = resource("export.sql").replace(" LIMIT 1000;", ";");
        // A row-only draft is never eligible for review. The final query pins the CSV columns.
        if (draft) sql = sql.replace("order_id, total_cents", "*");
        var check = runQuery(sql);
        if (check.rows() != 1001 || (!draft && !financeHeader().equals(check.header())))
            throw new IllegalStateException("Candidate failed export checks");
        var target = draft ? candidate.resolveSibling("draft.sql") : candidate;
        Files.createDirectories(candidate.getParent());
        var pending = Files.createTempFile(candidate.getParent(), "export-", ".sql");
        try {
            Files.writeString(pending, sql);
            Files.move(
                    pending,
                    target,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
        return digest(sql);
    }

    String review(String expectedDigest) throws Exception {
        String sql = Files.readString(candidate);
        String revision = digest(sql);
        if (!revision.equals(expectedDigest))
            throw new IllegalStateException("Candidate revision changed");
        var result = runQuery(sql);
        if (result.rows() != 1001 || !financeHeader().equals(result.header()))
            throw new IllegalStateException("CSV row count or finance header changed");
        return "1001/1001 orders, header " + result.header() + ", SHA-256 " + revision;
    }

    private record ExportResult(int rows, String header) {}

    private static ExportResult runQuery(String sql) throws Exception {
        try (var db = DriverManager.getConnection("jdbc:sqlite::memory:");
                var statement = db.createStatement()) {
            statement.execute(
                    "CREATE TABLE orders(order_id INTEGER PRIMARY KEY, total_cents INTEGER)");
            statement.executeUpdate(
                    """
                    WITH RECURSIVE ids(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM ids WHERE n<1001)
                    INSERT INTO orders SELECT n, 1250*n FROM ids
                    """);
            try (var rows = statement.executeQuery(sql)) {
                var columns = rows.getMetaData();
                var header = new StringJoiner(",");
                for (int i = 1; i <= columns.getColumnCount(); i++)
                    header.add(columns.getColumnLabel(i));
                int count = 0;
                while (rows.next()) {
                    count++;
                    if (rows.getInt("order_id") != count
                            || rows.getInt("total_cents") != 1250 * count)
                        throw new IllegalStateException("Unexpected order at row " + count);
                }
                return new ExportResult(count, header.toString());
            }
        }
    }

    private static String digest(String sql) throws Exception {
        return HexFormat.of()
                .formatHex(
                        MessageDigest.getInstance("SHA-256")
                                .digest(sql.getBytes(StandardCharsets.UTF_8)));
    }

    private static String resource(String name) throws IOException {
        try (var input =
                OrderExport.class.getResourceAsStream(
                        "/" + SuperAgentExample.TICKET_NO + "/" + name)) {
            if (input == null) throw new IOException("Missing example fixture " + name);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
