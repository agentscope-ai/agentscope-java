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
package io.agentscope.core.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

class StudioMessageMiddlewareTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final StudioClient shared = mock(StudioClient.class);

    @Test
    void routesConcurrentCallsAndStreamsAcrossAgentsWithoutSendingToSharedRun() {
        StudioClient alice = mock(StudioClient.class);
        StudioClient bob = mock(StudioClient.class);
        when(alice.pushMessage(any())).thenReturn(Mono.empty());
        when(bob.pushMessage(any())).thenReturn(Mono.empty());
        Map<String, StudioClient> clients = Map.of("alice", alice, "bob", bob);
        var routing = new StudioMessageMiddleware(ctx -> clients.get(ctx.getUserId()));
        ReActAgent writer = agent("writer", routing);
        ReActAgent reviewer = agent("reviewer", routing);

        var replies =
                Mono.zip(
                                writer.call("Draft A", context("alice")),
                                writer.call("Draft B", context("bob")),
                                reviewer.streamEvents("Review A", context("alice"))
                                        .ofType(AgentResultEvent.class)
                                        .map(AgentResultEvent::getResult)
                                        .single())
                        .block(TIMEOUT);

        verify(alice).pushMessage(replies.getT1());
        verify(bob).pushMessage(replies.getT2());
        verify(alice).pushMessage(replies.getT3());
        verifyNoMoreInteractions(alice, bob);
        verifyNoInteractions(shared);
    }

    @Test
    void missingRouteOrFailurePreservesReplyWithoutFallingBackToSharedRun() {
        StudioClient unavailable = mock(StudioClient.class);
        when(unavailable.pushMessage(any())).thenReturn(Mono.error(new IOException("offline")));
        var routing =
                new StudioMessageMiddleware(
                        ctx -> {
                            if ("error".equals(ctx.getUserId())) {
                                throw new IllegalStateException("lookup failed");
                            }
                            return "known".equals(ctx.getUserId()) ? unavailable : null;
                        });
        ReActAgent agent = agent("writer", routing);

        for (String user : List.of("unknown", "error", "known")) {
            Msg reply = agent.call("hello", context(user)).block(TIMEOUT);
            assertEquals("writer reply", reply.getTextContent());
        }
        verify(unavailable).pushMessage(any());
        verifyNoInteractions(shared);
    }

    @Test
    void deliveryOffloadsBlockingWorkAndPropagatesCancellation() throws InterruptedException {
        StudioClient client = mock(StudioClient.class);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        AtomicBoolean nonBlocking = new AtomicBoolean();
        when(client.pushMessage(any()))
                .thenReturn(
                        Mono.<Void>never()
                                .doOnSubscribe(
                                        s -> {
                                            nonBlocking.set(Schedulers.isInNonBlockingThread());
                                            started.countDown();
                                        })
                                .doOnCancel(cancelled::countDown));
        var routing = new StudioMessageMiddleware(ctx -> client);
        ReActAgent agent = agent("writer", routing);
        Disposable call =
                agent.call("hello", context("alice"))
                        .subscribeOn(Schedulers.parallel())
                        .subscribe();
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS));
            assertFalse(nonBlocking.get());
        } finally {
            call.dispose();
        }
        assertTrue(cancelled.await(10, TimeUnit.SECONDS));
    }

    private static RuntimeContext context(String user) {
        return RuntimeContext.builder().userId(user).sessionId("same-session").build();
    }

    private ReActAgent agent(String name, StudioMessageMiddleware routing) {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("test");
        ChatResponse response =
                ChatResponse.builder()
                        .id("response")
                        .content(List.of(TextBlock.builder().text(name + " reply").build()))
                        .finishReason("stop")
                        .build();
        when(model.stream(any(), any(), any())).thenReturn(Flux.just(response));
        return ReActAgent.builder()
                .name(name)
                .model(model)
                .hook(new StudioMessageHook(shared))
                .middleware(routing)
                .build();
    }
}
