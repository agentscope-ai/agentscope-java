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

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableMessages.Input;
import io.agentscope.durable.DurableThread;
import io.agentscope.durable.DurableTypes.JobAction;
import io.agentscope.durable.DurableTypes.JobCommand;
import io.agentscope.durable.DurableTypes.JobCommandReceipt;
import io.agentscope.durable.DurableTypes.JobView;
import io.agentscope.durable.DurableTypes.TurnStatus;
import java.util.StringJoiner;

/** Optional ticket UI operations. The Router never invokes this controller. */
final class TicketJobs {
    private TicketJobs() {}

    static String list(DurableThread owner) {
        var rows = new StringJoiner(System.lineSeparator());
        String cursor = null;
        do {
            var page = owner.listJobs(null, cursor, 20);
            for (var job : page.items()) {
                var turnId = job.child().turnId();
                var label = job.status().name();
                if (job.status() == TurnStatus.SUCCEEDED) {
                    var report = report(owner.getJob(job.jobId(), turnId));
                    label =
                            report.required("worker").asText()
                                    + (report.path("draft").asBoolean() ? " (draft)" : "");
                }
                rows.add(label + " jobId=" + job.jobId() + " turnId=" + turnId);
            }
            cursor = page.cursor();
        } while (cursor != null);
        return rows.toString();
    }

    static JobCommandReceipt revise(DurableThread owner, String jobId, String turnId) {
        if (jobId == null || turnId == null)
            throw new IllegalArgumentException("Select a draft job and its Turn first");
        var selected = owner.getJob(jobId, turnId);
        if (selected.status() != TurnStatus.SUCCEEDED
                || !report(selected).path("draft").asBoolean())
            throw new IllegalArgumentException("Select the completed fix draft");
        // One finance correction per selected draft. Retrying this action returns its receipt.
        return owner.commandJob(
                new JobCommand(
                        "finance-revision:" + turnId,
                        jobId,
                        JobAction.ENQUEUE,
                        null,
                        Input.text(SuperAgentExample.FINANCE)));
    }

    private static JsonNode report(JobView job) {
        return DurableJson.parse(
                job.output().required("content").required(0).required("text").asText());
    }
}
