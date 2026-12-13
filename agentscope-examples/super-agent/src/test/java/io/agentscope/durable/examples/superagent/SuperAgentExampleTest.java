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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.JobView;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.extensions.durable.jdbc.LocalBackend;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SuperAgentExampleTest {
    @TempDir Path directory;

    @Test
    void newRuntimeFinishesTheSameJobsAndReportsBackToTheTicket() throws Exception {
        var dispatch = SuperAgentExample.run(directory, "dispatch");
        assertTrue(dispatch.startsWith("Customer service ticket CS-0317: 2 jobs recorded."));
        assertTrue(dispatch.contains("Finance's column constraint is recorded"));
        var queued = jobs();
        assertEquals(2, queued.size());
        assertTrue(queued.stream().allMatch(job -> job.status() == TurnStatus.QUEUED));
        assertEquals(2, queued.stream().map(job -> job.child().thread()).distinct().count());
        assertFalse(Files.exists(directory.resolve("CS-0317/candidate.sql")));

        var reply = SuperAgentExample.run(directory, "resume");
        assertTrue(reply.startsWith("Customer service ticket CS-0317: candidate verified. "));
        assertTrue(reply.contains("1001/1001 orders, header order_id,total_cents"));
        assertTrue(Files.isRegularFile(directory.resolve("CS-0317/candidate.sql")));
        assertTrue(reply.endsWith("Awaiting maintainer approval."));
        var finished = jobs();
        assertEquals(4, finished.size());
        assertTrue(finished.stream().allMatch(job -> job.status() == TurnStatus.SUCCEEDED));
        assertEquals(4, finished.stream().map(job -> job.child().thread()).distinct().count());
        assertTrue(
                finished.stream()
                        .map(JobView::child)
                        .toList()
                        .containsAll(queued.stream().map(JobView::child).toList()));
        var reports =
                finished.stream()
                        .map(
                                job ->
                                        DurableJson.parse(
                                                job.output()
                                                        .required("content")
                                                        .required(0)
                                                        .required("text")
                                                        .asText()))
                        .collect(
                                Collectors.toMap(
                                        report -> report.required("worker").asText(),
                                        report -> report.required("value").asText()));
        assertEquals(Set.of("reproduce", "compatibility", "fix", "review"), reports.keySet());
        assertEquals("1000", reports.get("reproduce"));
        assertEquals("order_id,total_cents", reports.get("compatibility"));
        assertTrue(reports.get("review").contains(reports.get("fix")));

        assertEquals(reply, SuperAgentExample.run(directory, "resume"));
        assertEquals(
                finished.stream().map(JobView::jobId).toList(),
                jobs().stream().map(JobView::jobId).toList());
    }

    private List<JobView> jobs() {
        try (var backend = LocalBackend.open(directory.resolve("backend"));
                var reader = DurableRuntime.builder().backend(backend).build()) {
            var owner =
                    reader.getSession(new SessionKey("customer-service", "CS-0317")).mainThread();
            return owner.listJobs(null, null, 10).items().stream()
                    .map(job -> owner.getJob(job.jobId(), null))
                    .toList();
        }
    }

    @Test
    void reviewRejectsAChangedCandidateBeforeRunningIt() throws Exception {
        var export = new OrderExport(directory);
        String revision =
                export.fix(
                        DurableJson.value(
                                        Map.of(
                                                "rows",
                                                export.reproduce(),
                                                "header",
                                                export.financeHeader(),
                                                "constraint",
                                                SuperAgentExample.FINANCE))
                                .toString());
        Files.writeString(directory.resolve("candidate.sql"), "SELECT order_id FROM orders;");
        assertEquals(
                "Candidate revision changed",
                assertThrows(IllegalStateException.class, () -> export.review(revision))
                        .getMessage());
    }
}
