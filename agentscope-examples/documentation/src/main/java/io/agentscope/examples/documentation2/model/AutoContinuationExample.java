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

package io.agentscope.examples.documentation2.model;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import java.util.List;
import reactor.core.publisher.Flux;

/** Simulates a provider with a small output limit. No network or API key required. */
public final class AutoContinuationExample extends ChatModelBase {

    /**
     * Prints both segments of one answer.
     *
     * @param args unused command-line arguments
     */
    public static void main(String[] args) {
        var model = new AutoContinuationExample();
        var options = GenerateOptions.builder().maxContinuations(1).build();
        model.stream(List.of(new UserMessage("List two cities.")), List.of(), options)
                .flatMapIterable(ChatResponse::getContent)
                .ofType(TextBlock.class)
                .map(TextBlock::getText)
                .doOnNext(System.out::print)
                .blockLast();
        System.out.println();
    }

    @Override
    public String getModelName() {
        return "offline-example";
    }

    @Override
    protected Flux<ChatResponse> doStream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        boolean first = messages.size() == 1;
        TextBlock text = TextBlock.builder().text(first ? "Paris" : " and Rome").build();
        return Flux.just(
                ChatResponse.builder()
                        .content(List.of(text))
                        .finishReason(first ? "length" : "stop")
                        .build());
    }
}
