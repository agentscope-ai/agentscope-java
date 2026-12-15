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
package io.agentscope.harness.agent.middleware;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.context.ContextItem;
import io.agentscope.harness.agent.context.WorkspaceContextMaterials;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Contract for the environment block and the session facts: stable deployment facts stay in the
 * base prompt, while per-call facts (session id, resolved date) are registered as a droppable item
 * that {@code HarnessContextBuilder} compiles into the leading system message.
 */
class WorkspaceEnvironmentPlacementTest {

    @Test
    void sessionFactsAreDroppableItems_headKeepsStableEnvironment(@TempDir Path workspace)
            throws Exception {
        try (WorkspaceManager wm = new WorkspaceManager(workspace)) {
            WorkspaceContextMiddleware mw = new WorkspaceContextMiddleware(wm);
            RuntimeContext rc = RuntimeContext.builder().sessionId("sess-42").build();

            String prompt = WorkspacePromptTestSupport.render(mw, rc, "BASE");
            WorkspaceContextMaterials materials = rc.get(WorkspaceContextMaterials.class);

            assertTrue(prompt.contains("## Runtime Environment"));
            assertTrue(prompt.contains("The host operating system is:"));
            assertFalse(prompt.contains("We are setting up"), "scaffolding first person must go");
            assertFalse(prompt.contains("My operating system"), "first person must go");
            assertFalse(prompt.contains("Today's date"), "the date is a droppable item");
            assertFalse(prompt.contains("sess-42"), "the session id is a droppable item");

            ContextItem state =
                    materials.items().stream()
                            .filter(item -> "session_state".equals(item.kind()))
                            .findFirst()
                            .orElseThrow(() -> new AssertionError("session_state item missing"));
            assertEquals(ContextItem.Placement.RUNTIME, state.placement());
            assertFalse(state.required(), "runtime state must stay droppable under budget");
            assertTrue(state.content().contains("Today's date"));
            assertTrue(state.content().contains("sess-42"));
            assertTrue(
                    state.content().contains("resolved at the start of this conversation turn"),
                    "the date must state its provenance");
        }
    }
}
