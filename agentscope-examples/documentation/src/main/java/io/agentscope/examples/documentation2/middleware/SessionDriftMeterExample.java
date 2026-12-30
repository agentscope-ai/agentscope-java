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
import io.agentscope.core.embedding.EmbeddingModel;
import io.agentscope.core.embedding.EmbeddingResponse;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatModelBase;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.drift.DriftSnapshot;
import io.agentscope.extensions.drift.SessionDriftMeter;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 使用本地假模型演示会话话题观测，无需密钥、网络或模型服务。 */
public class SessionDriftMeterExample {

    /** 运行离线示例，并等待最后一轮旁路分析完成。 */
    public static void main(String[] args) throws InterruptedException {
        List<String> inputs =
                List.of(
                        "讨论缓存设计。",
                        "继续讨论缓存过期策略。",
                        "换个话题，规划旅行路线。",
                        "继续规划旅行住宿。",
                        "继续规划旅行交通。",
                        "继续规划旅行预算。");
        CountDownLatch analyzed = new CountDownLatch(1);
        RuntimeContext ctx = context();

        try (SessionDriftMeter meter =
                SessionDriftMeter.builder()
                        .embeddingModel(new FakeEmbeddingModel())
                        .listener(
                                snapshot -> {
                                    if (snapshot.processedTurns() == inputs.size()) {
                                        analyzed.countDown();
                                    }
                                })
                        .build()) {
            ReActAgent agent =
                    ReActAgent.builder()
                            .name("drift-demo")
                            .model(new FakeChatModel())
                            .middleware(meter)
                            .build();

            for (String input : inputs) {
                // 每次仅传新增输入；同一用户、会话和线程使用新的调用上下文。
                agent.call(List.of(new UserMessage(input)), context())
                        .block(Duration.ofSeconds(10));
            }

            // agent 完成不代表分析完成；在主线程等待 listener，避免轮询或固定休眠。
            if (!analyzed.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待最终分析超时");
            }
            DriftSnapshot snapshot = meter.snapshot(agent.threadKey(ctx)).orElseThrow();
            if (snapshot.processedTurns() != inputs.size()
                    || snapshot.droppedTurns() != 0
                    || snapshot.failedTurns() != 0
                    || snapshot.deviation() == null
                    || snapshot.continuity() == null
                    || snapshot.decidedCount() != 1
                    || snapshot.label() != DriftSnapshot.Label.EXTEND) {
                throw new IllegalStateException("最终分析未得到预期的有效观测：" + snapshot);
            }
            System.out.printf(
                    "label=%s, D=%.3f, C=%.3f, decided=%d%n",
                    snapshot.label(),
                    snapshot.deviation(),
                    snapshot.continuity(),
                    snapshot.decidedCount());
            // 这里只打印示例原文；生产环境应限制快照与交接摘录的访问和日志记录。
            System.out.println(meter.handoff(agent.threadKey(ctx)));
        }
    }

    private static RuntimeContext context() {
        return RuntimeContext.builder()
                .userId("demo-user")
                .sessionId("demo-session")
                .threadId("main")
                .build();
    }

    /** 按关键词返回两个正交方向，仅演示算法流程，不衡量真实语义。 */
    private static final class FakeEmbeddingModel implements EmbeddingModel {
        @Override
        public Mono<EmbeddingResponse> embed(ContentBlock block) {
            String text = ((TextBlock) block).getText();
            double[] vector = text.contains("缓存") ? new double[] {1, 0} : new double[] {0, 1};
            return Mono.just(new EmbeddingResponse(vector, null));
        }

        @Override
        public String getModelName() {
            return "fake-embedding";
        }

        @Override
        public int getDimensions() {
            return 2;
        }
    }

    /** 返回固定回答，让 ReActAgent 正常完成而不访问生成模型服务。 */
    private static final class FakeChatModel extends ChatModelBase {
        @Override
        public String getModelName() {
            return "fake-chat";
        }

        @Override
        protected Flux<ChatResponse> doStream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            return Flux.just(
                    ChatResponse.builder()
                            .content(List.of(TextBlock.builder().text("已收到。").build()))
                            .build());
        }
    }
}
