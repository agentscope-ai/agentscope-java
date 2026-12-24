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
package io.agentscope.harness.agent.context;

import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.RecordedModels;
import io.agentscope.core.message.Msg;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ModelRequestPreparer;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import java.util.List;
import java.util.UUID;
import reactor.core.publisher.Flux;

/** Budget-only auxiliary call boundary: never recursively compacts or injects task state. */
public final class ContextModelCalls {
    private ContextModelCalls() {}

    public static Flux<ChatResponse> auxiliary(Model model, List<Msg> messages) {
        return auxiliary(model, messages, null, false);
    }

    public static Flux<ChatResponse> retrieval(
            Model model, List<Msg> messages, GenerateOptions options) {
        return auxiliary(model, messages, options, true);
    }

    private static Flux<ChatResponse> auxiliary(
            Model model, List<Msg> messages, GenerateOptions options, boolean retrieval) {
        return Flux.deferContextual(
                subscriber -> {
                    var rc =
                            subscriber.getOrDefault(
                                    AgentBase.RUNTIME_CONTEXT_KEY, RuntimeContext.empty());
                    return new HarnessContextBuilder(ContextPolicy.defaults(), null, null)
                            .prepare(
                                    null,
                                    RuntimeContext.empty(),
                                    new ModelCallInput(messages, List.of(), options, model),
                                    UUID.randomUUID().toString(),
                                    ModelRequestPreparer.Purpose.SUMMARY)
                            .flatMapMany(
                                    input -> {
                                        Model recorded =
                                                retrieval
                                                        ? RecordedModels.wrapBackground(
                                                                input.model(),
                                                                rc,
                                                                "MEMORY_RETRIEVAL")
                                                        : RecordedModels.wrap(
                                                                input.model(), rc, "SUMMARY");
                                        return recorded.stream(
                                                input.messages(), input.tools(), input.options());
                                    });
                });
    }
}
