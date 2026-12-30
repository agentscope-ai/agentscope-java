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
package io.agentscope.core.memory.mem0;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.util.JsonUtils;
import java.util.Map;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

/**
 * Verifies that the identifier filters configured on {@link Mem0LongTermMemory} survive the merge
 * with custom metadata in the search request.
 */
class Mem0LongTermMemoryFilterIsolationTest {

    private MockWebServer mockServer;
    private String baseUrl;

    @BeforeEach
    void setUp() throws Exception {
        mockServer = new MockWebServer();
        mockServer.start();
        baseUrl = mockServer.url("/").toString();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (mockServer != null) {
            mockServer.shutdown();
        }
    }

    @Test
    void testMetadataCannotOverrideIdentifierFilters() throws Exception {
        mockServer.enqueue(new MockResponse().setBody("[]").setResponseCode(200));

        Mem0LongTermMemory memory =
                Mem0LongTermMemory.builder()
                        .agentName("agent-1")
                        .userId("user-1")
                        .runName("run-1")
                        .apiBaseUrl(baseUrl)
                        .metadata(
                                Map.of(
                                        "user_id", "other-user",
                                        "agent_id", "other-agent",
                                        "run_id", "other-run",
                                        "category", "travel"))
                        .build();

        Msg query =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text("query").build())
                        .build();

        StepVerifier.create(memory.retrieve(query))
                .assertNext(result -> assertEquals("", result))
                .verifyComplete();

        Map<String, Object> filters = searchFilters();
        assertEquals("user-1", filters.get("user_id"));
        assertEquals("agent-1", filters.get("agent_id"));
        assertEquals("run-1", filters.get("run_id"));
        assertEquals("travel", filters.get("category"));
    }

    @Test
    void testMetadataIsStillMergedIntoFilters() throws Exception {
        mockServer.enqueue(new MockResponse().setBody("[]").setResponseCode(200));

        Mem0LongTermMemory memory =
                Mem0LongTermMemory.builder()
                        .userId("user-1")
                        .apiBaseUrl(baseUrl)
                        .metadata(Map.of("project_id", "proj-001"))
                        .build();

        Msg query =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text("query").build())
                        .build();

        StepVerifier.create(memory.retrieve(query))
                .assertNext(result -> assertEquals("", result))
                .verifyComplete();

        Map<String, Object> filters = searchFilters();
        assertEquals("user-1", filters.get("user_id"));
        assertEquals("proj-001", filters.get("project_id"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> searchFilters() throws Exception {
        RecordedRequest request = mockServer.takeRequest();
        Map<String, Object> body =
                JsonUtils.getJsonCodec().fromJson(request.getBody().readUtf8(), Map.class);
        return (Map<String, Object>) body.get("filters");
    }
}
