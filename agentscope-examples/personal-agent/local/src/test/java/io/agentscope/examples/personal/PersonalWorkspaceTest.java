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
package io.agentscope.examples.personal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.extensions.model.dashscope.DashScopeChatModel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PersonalWorkspaceTest {
    @Test
    void modelReceivesProjectRulesSharedMemorySkillCatalogAndNativeTools(@TempDir Path root)
            throws Exception {
        var project = Files.createDirectories(root.resolve("project"));
        Files.writeString(project.resolve("AGENTS.md"), "project-rule-531");
        var home = root.resolve("state/local/hash");
        try (var server = new MockWebServer()) {
            server.start();
            server.enqueue(
                    new MockResponse()
                            .setHeader("Content-Type", "text/event-stream")
                            .setBody(
                                    """
                                    data: {"request_id":"local","output":{"choices":[{"message":{"role":"assistant","content":"ready"},"finish_reason":"stop"}]}}

                                    """));
            var model =
                    DashScopeChatModel.builder()
                            .apiKey("fixture")
                            .modelName("qwen-plus")
                            .baseUrl(server.url("/").toString().replaceAll("/$", ""))
                            .stream(true)
                            .build();
            var workspace = new PersonalWorkspace(home, project, model);
            workspace.handle(
                    new PersonalWorkspace.Request(
                            "memory.put", "MEMORY.md", "- [user] preference-462", null, null));
            workspace.handle(
                    new PersonalWorkspace.Request(
                            "skill.put",
                            "review",
                            "---\n"
                                    + "name: review\n"
                                    + "description: review-catalog-235\n"
                                    + "---\n"
                                    + "Check the change.",
                            null,
                            null));

            // The assertions cover only the model request contents, so the in-memory
            // thread journal removes the default on-host SQLite journal from the turn —
            // that storage is slow on windows-latest and #5023 hit the 20s deadline there
            // at 24.36s (2026-12-18). It also avoids the leftover journal.sqlite3 handle
            // that made @TempDir cleanup fail on the same run.
            try (var harness =
                    new PersonalWorkspace(home, project, model)
                            .agent()
                            .threadJournalStore(new InMemoryThreadJournalStore())
                            .build()) {
                var input =
                        Msg.builder()
                                .role(MsgRole.USER)
                                .content(TextBlock.builder().text("What can you do?").build())
                                .build();
                var result =
                        harness.call(input, RuntimeContext.builder().sessionId("fresh").build())
                                .block(Duration.ofSeconds(20));
                assertNotNull(result);
                assertEquals("ready", result.getTextContent());
            }
            var request = server.takeRequest(2, TimeUnit.SECONDS);
            assertNotNull(request);
            String body = request.getBody().readUtf8();
            for (var expected :
                    List.of(
                            "project-rule-531",
                            "preference-462",
                            "review-catalog-235",
                            "read_file",
                            "edit_file",
                            "memory_search",
                            "load_skill_through_path")) {
                assertTrue(body.contains(expected), "Missing in model request: " + expected);
            }
        }
    }
}
