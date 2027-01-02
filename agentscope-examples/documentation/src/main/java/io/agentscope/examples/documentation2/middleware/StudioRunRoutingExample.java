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
package io.agentscope.examples.documentation2.middleware;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.studio.StudioClient;
import io.agentscope.core.studio.StudioConfig;
import io.agentscope.core.studio.StudioMessageMiddleware;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Two agents share a Studio run per user. A local echo model keeps the example self-contained. */
public class StudioRunRoutingExample {

    /**
     * Sends two replies to Alice's run and one to Bob's run.
     *
     * @param args optional Studio URL, defaulting to http://localhost:8000
     */
    public static void main(String[] args) {
        String url = args.length == 0 ? "http://localhost:8000" : args[0];
        var clients = Map.of("alice", client(url, "Alice"), "bob", client(url, "Bob"));
        try {
            clients.values().forEach(client -> client.registerRun().block());
            var routing =
                    new StudioMessageMiddleware(
                            ctx -> ctx.getUserId() == null ? null : clients.get(ctx.getUserId()));
            ReActAgent writer =
                    ReActAgent.builder()
                            .name("Writer")
                            .model(new EchoModel())
                            .middleware(routing)
                            .build();
            ReActAgent reviewer =
                    ReActAgent.builder()
                            .name("Reviewer")
                            .model(new EchoModel())
                            .middleware(routing)
                            .build();

            Mono.when(
                            writer.call("Alice's draft", context("alice")),
                            writer.call("Bob's draft", context("bob")))
                    .block();
            reviewer.call("Alice's review", context("alice")).block();
        } finally {
            clients.values().forEach(StudioClient::shutdown);
        }
    }

    private static StudioClient client(String url, String name) {
        // Each new config generates a distinct Studio run ID.
        return new StudioClient(
                StudioConfig.builder().studioUrl(url).project("Writing").runName(name).build());
    }

    private static RuntimeContext context(String userId) {
        return RuntimeContext.builder().userId(userId).sessionId("draft").build();
    }

    private static class EchoModel implements Model {
        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            String text = messages.get(messages.size() - 1).getTextContent();
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text(text).build()))
                            .finishReason("stop")
                            .build());
        }

        @Override
        public String getModelName() {
            return "local-echo";
        }
    }
}
