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

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.BackgroundCompletion;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Flux;

/** Offline model for the example. Decisions are reconstructed from the Thread's actual messages. */
record TicketModel(String role) implements Model {
    @Override
    public String getModelName() {
        return "offline-" + role;
    }

    @Override
    public Flux<ChatResponse> stream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        List<ContentBlock> reply = role.equals("router") ? route(messages) : work(messages);
        return Flux.just(ChatResponse.builder().content(reply).build());
    }

    private List<ContentBlock> work(List<Msg> messages) {
        // A follow-up uses the original evidence, but only the current Turn's tool result.
        String original = null;
        Msg assignment = null;
        ToolResultBlock latest = null;
        for (var message : messages) {
            if (message.getRole() == MsgRole.USER) {
                assignment = message;
                if (original == null) original = message.getTextContent();
                latest = null;
            }
            for (var result : message.getContentBlocks(ToolResultBlock.class)) latest = result;
        }
        if (assignment == null) throw new IllegalStateException("Missing assignment");
        String task = original;
        boolean draft = false;
        if (role.equals("fix")) {
            var evidence = (ObjectNode) DurableJson.parse(original);
            if (SuperAgentExample.FINANCE.equals(assignment.getTextContent())) {
                evidence.put("constraint", SuperAgentExample.FINANCE);
                task = evidence.toString();
            }
            draft = evidence.required("constraint").asText().isEmpty();
        }
        if (latest != null) {
            return say(
                    DurableJson.value(
                                    Map.of(
                                            "worker",
                                            role,
                                            "value",
                                            resultText(latest),
                                            "draft",
                                            draft))
                            .toString());
        }
        return List.of(new ToolUseBlock("work-" + assignment.getId(), role, Map.of("task", task)));
    }

    private static List<ContentBlock> route(List<Msg> messages) {
        var dispatched = new HashSet<String>();
        var completed = new HashSet<String>();
        var notifications = new ArrayList<BackgroundCompletion>();
        var reports = new HashMap<String, String>();
        String finance = "";
        String draftJob = null;
        boolean revisionRequested = false;
        for (var message : messages) {
            if (message.getRole() == MsgRole.USER
                    && SuperAgentExample.FINANCE.equals(message.getTextContent()))
                finance = message.getTextContent();
            var notice =
                    message.getMetadata() == null
                            ? null
                            : message.getMetadata().get("backgroundCompletion");
            if (notice != null)
                notifications.add(
                        DurableJson.convert(DurableJson.value(notice), BackgroundCompletion.class));
            for (var call : message.getContentBlocks(ToolUseBlock.class)) {
                if (call.getName().equals("start_job"))
                    dispatched.add((String) call.getInput().get("agent"));
                if (call.getName().equals("update_job")) revisionRequested = true;
            }
            for (var result : message.getContentBlocks(ToolResultBlock.class)) {
                String value = resultText(result);
                if (!result.getName().equals("get_job")) continue;
                var job = DurableJson.parse(value);
                completed.add(job.required("child").required("turnId").asText());
                if (!"SUCCEEDED".equals(job.required("status").asText()))
                    throw new IllegalStateException("Worker did not succeed: " + job);
                var report =
                        DurableJson.parse(
                                job.required("output")
                                        .required("content")
                                        .required(0)
                                        .required("text")
                                        .asText());
                if (report.path("draft").asBoolean()) {
                    draftJob = job.required("jobId").asText();
                    continue;
                }
                reports.put(report.required("worker").asText(), report.required("value").asText());
            }
        }
        var reads = new ArrayList<ContentBlock>();
        for (var notice : notifications) {
            if (completed.add(notice.child().turnId()))
                reads.add(
                        new ToolUseBlock(
                                "read-" + notice.child().turnId(),
                                "get_job",
                                Map.of(
                                        "jobId",
                                        notice.jobId(),
                                        "turnId",
                                        notice.child().turnId())));
        }
        if (!reads.isEmpty()) return reads;
        if (dispatched.isEmpty())
            return List.of(
                    start("reproduce", "Run the reported export on the 1001-order fixture."),
                    start("compatibility", "Find the column names and order finance uses."));
        if (reports.containsKey("review"))
            return say(
                    SuperAgentExample.READY
                            + reports.get("review")
                            + ". Awaiting maintainer approval.");
        if (reports.containsKey("fix") && !dispatched.contains("review"))
            return List.of(start("review", reports.get("fix")));
        if (draftJob != null && !reports.containsKey("fix") && !revisionRequested) {
            if (finance.isEmpty()) return say(SuperAgentExample.DRAFT);
            return List.of(
                    new ToolUseBlock(
                            "revise-fix",
                            "update_job",
                            Map.of("jobId", draftJob, "mode", "ENQUEUE", "message", finance)));
        }
        if (reports.containsKey("reproduce")
                && reports.containsKey("compatibility")
                && !dispatched.contains("fix"))
            return List.of(
                    start(
                            "fix",
                            DurableJson.value(
                                            Map.of(
                                                    "rows",
                                                    reports.get("reproduce"),
                                                    "header",
                                                    reports.get("compatibility"),
                                                    "constraint",
                                                    finance))
                                    .toString()));
        if (revisionRequested) return say("Revision requested. Waiting for the updated candidate.");
        return say(
                finance.isEmpty()
                        ? "Reproduction and compatibility checks are in progress."
                        : "Finance's column constraint is recorded. Waiting for worker evidence.");
    }

    private static ToolUseBlock start(String agent, String task) {
        return new ToolUseBlock(
                "dispatch-" + agent, "start_job", Map.of("agent", agent, "task", task));
    }

    private static List<ContentBlock> say(String text) {
        return List.of(TextBlock.builder().text(text).build());
    }

    private static String resultText(ToolResultBlock result) {
        String text = ((TextBlock) result.getOutput().get(0)).getText();
        if (result.getState() == ToolResultState.ERROR
                || result.getState() == ToolResultState.DENIED)
            throw new IllegalStateException(result.getName() + " failed: " + text);
        return text;
    }
}
