/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.spec.RemoteFilesystemSpec;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

class RemoteOnlyStateIsolationTest {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sharedStateStoreKeepsAgentConversationsSeparate(
            boolean journalEnabled, @TempDir Path workspace) {
        var store = mock(DistributedStore.class);
        when(store.agentStateStore())
                .thenReturn(
                        mock(AgentStateStore.class, delegatesTo(new InMemoryAgentStateStore())));
        when(store.baseStore()).thenReturn(new InMemoryStore());
        RuntimeContext rc = RuntimeContext.builder().userId("alice").sessionId("thread").build();
        var prompt = new AtomicReference<String>();
        Model model =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "state-isolation";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        prompt.set(messages.stream().map(Msg::getTextContent).toList().toString());
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(List.of(TextBlock.builder().text("done").build()))
                                        .build());
                    }
                };

        try (var agent = agent("agent-a", store, model, journalEnabled)) {
            agent.call("conversation for A", rc).block(Duration.ofSeconds(15));
            if (!journalEnabled) {
                try (var derived =
                        HarnessAgent.Builder.fromAgent(agent.getDelegate())
                                .agentId("derived")
                                .workspace(workspace)
                                .journalEnabled(false)
                                .disableWebTools()
                                .build()) {
                    derived.call("conversation for derived", rc).block(Duration.ofSeconds(15));
                    assertFalse(prompt.get().contains("conversation for A"), prompt::get);
                }
            }
        }
        try (var agent = agent("agent-b", store, model, journalEnabled)) {
            agent.call("conversation for B", rc).block(Duration.ofSeconds(15));
            assertFalse(prompt.get().contains("conversation for A"), prompt::get);
        }
        try (var replica = agent("agent-a", store, model, journalEnabled)) {
            replica.call("continue A", rc).block(Duration.ofSeconds(15));
            assertTrue(prompt.get().contains("conversation for A"), prompt::get);
            assertFalse(prompt.get().contains("conversation for B"), prompt::get);
        }
    }

    private static HarnessAgent agent(
            String id, DistributedStore store, Model model, boolean journalEnabled) {
        return HarnessAgent.builder()
                .name(id)
                .agentId(id)
                .model(model)
                .filesystem(new RemoteFilesystemSpec().remoteOnly())
                .distributedStore(store)
                .journalEnabled(journalEnabled)
                .disableWebTools()
                .build();
    }
}
