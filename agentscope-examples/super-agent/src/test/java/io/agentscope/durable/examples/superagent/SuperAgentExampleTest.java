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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SuperAgentExampleTest {
    @TempDir Path directory;

    @Test
    void newRuntimeFinishesTheSameJobsAndReportsBackToTheTicket() throws Exception {
        var dispatch = SuperAgentExample.run(directory, "dispatch");
        assertTrue(dispatch.startsWith("Customer service ticket CS-0317: 2 jobs recorded."));
        assertTrue(dispatch.contains("Finance's column constraint is recorded"));
        assertEquals(2, routerTurnCount());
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

    @Test
    void steeringKeepsTheFirstTurnAndTheTwoOutstandingJobs() throws Exception {
        var dispatch = SuperAgentExample.run(directory, "steer");
        assertTrue(dispatch.contains("Finance's column constraint is recorded"));
        assertEquals(1, routerTurnCount());
        assertEquals(2, jobs().size());
        assertTrue(SuperAgentExample.run(directory, "resume").contains("1001/1001"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"finance", "revise"})
    void followUpUsesTheSameJobAndReviewsOnlyTheSecondTurn(String action) throws Exception {
        assertEquals(SuperAgentExample.DRAFT, SuperAgentExample.run(directory, "draft"));
        var first = jobs();
        assertEquals(3, first.size());
        var draft =
                first.stream()
                        .filter(job -> report(job).path("draft").asBoolean())
                        .findFirst()
                        .orElseThrow();
        var jobId = draft.jobId();
        var firstId = draft.child().turnId();
        assertTrue(
                SuperAgentExample.run(directory, "jobs")
                        .contains("fix (draft) jobId=" + jobId + " turnId=" + firstId));
        var other =
                first.stream().filter(job -> !job.jobId().equals(jobId)).findFirst().orElseThrow();
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        SuperAgentExample.run(
                                directory, "revise", other.jobId(), other.child().turnId()));

        String result = SuperAgentExample.run(directory, action, jobId, firstId);
        assertTrue(result.contains("1001/1001"));
        var finished = jobs();
        assertEquals(4, finished.size());
        var revision =
                finished.stream()
                        .filter(job -> job.jobId().equals(jobId))
                        .findFirst()
                        .orElseThrow();
        assertEquals(draft.child().thread(), revision.child().thread());
        assertNotEquals(firstId, revision.child().turnId());
        assertFalse(report(revision).path("draft").asBoolean());
        assertTrue(result.contains(report(revision).required("value").asText()));
        assertFalse(result.contains(report(draft).required("value").asText()));
        assertEquals(result, SuperAgentExample.run(directory, action, jobId, firstId));

        try (var backend = LocalBackend.open(directory.resolve("backend"));
                var reader = DurableRuntime.builder().backend(backend).build()) {
            var ticket = reader.getSession(new SessionKey("customer-service", "CS-0317"));
            assertEquals(
                    2,
                    ticket.getThread(revision.child().thread().threadId())
                            .listTurns(null, 10)
                            .items()
                            .size());
            assertEquals(draft.output(), ticket.mainThread().getJob(jobId, firstId).output());
            var updates =
                    ticket.mainThread().listEvents(null, 500).events().stream()
                            .filter(event -> event.type().equals("tool.requested"))
                            .map(event -> event.data().required("call"))
                            .filter(call -> call.path("name").asText().equals("update_job"))
                            .toList();
            if (action.equals("finance")) {
                assertEquals(1, updates.size());
                assertEquals(
                        jobId, updates.get(0).required("arguments").required("jobId").asText());
            } else assertTrue(updates.isEmpty());
        }
    }

    private static JsonNode report(JobView job) {
        return DurableJson.parse(
                job.output().required("content").required(0).required("text").asText());
    }

    private long routerTurnCount() {
        try (var backend = LocalBackend.open(directory.resolve("backend"));
                var reader = DurableRuntime.builder().backend(backend).build()) {
            return reader.getSession(new SessionKey("customer-service", "CS-0317"))
                    .mainThread()
                    .listTurns(null, 10)
                    .items()
                    .size();
        }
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
