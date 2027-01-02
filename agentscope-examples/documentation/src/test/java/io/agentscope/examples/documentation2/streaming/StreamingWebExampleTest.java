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
package io.agentscope.examples.documentation2.streaming;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.AgentRun;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

@ExtendWith(MockitoExtension.class)
class StreamingWebExampleTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final TextBlockDeltaEvent TEXT = new TextBlockDeltaEvent("reply", "block", "hi");

    @Mock ReActAgent.Builder builder;
    @InjectMocks StreamingWebExample.ChatController controller;

    @Test
    void stoppingOneRequestEndsOnlyItsStream() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        AtomicBoolean stopped = new AtomicBoolean();
        AtomicBoolean otherStopped = new AtomicBoolean();
        ReActAgent a =
                agent(Flux.just(TEXT).concatWith(Flux.never()).doOnCancel(() -> stopped.set(true)));
        ReActAgent b =
                agent(
                        Flux.just(TEXT)
                                .concatWith(Flux.never())
                                .doOnCancel(() -> otherStopped.set(true)));
        when(builder.build()).thenReturn(a, b);

        StepVerifier.create(controller.chat("one", "a", first))
                .expectNext("hi")
                .then(
                        () ->
                                StepVerifier.create(controller.chat("two", "b", second))
                                        .expectNext("hi")
                                        .then(
                                                () -> {
                                                    controller.stop(first).block(TIMEOUT);
                                                    assertTrue(stopped.get());
                                                    assertFalse(otherStopped.get());
                                                })
                                        .thenCancel()
                                        .verify(TIMEOUT))
                .expectComplete()
                .verify(TIMEOUT);

        assertTrue(otherStopped.get());
        verify(a).close();
        verify(b).close();
        assertNotActive(first);
        assertNotActive(second);
    }

    @Test
    void duplicateTokenCannotReplaceTheOriginalRun() {
        UUID token = UUID.randomUUID();
        ReActAgent first = agent(Flux.just(TEXT).concatWith(Flux.never()));
        ReActAgent duplicate = agent(Flux.empty());
        when(builder.build()).thenReturn(first, duplicate);

        StepVerifier.create(controller.chat("one", "a", token))
                .expectNext("hi")
                .then(
                        () -> {
                            StepVerifier.create(controller.chat("two", "b", token))
                                    .expectErrorMatches(
                                            e ->
                                                    e instanceof ResponseStatusException response
                                                            && response.getStatusCode()
                                                                    .equals(HttpStatus.CONFLICT))
                                    .verify(TIMEOUT);
                            controller.stop(token).block(TIMEOUT);
                        })
                .expectComplete()
                .verify(TIMEOUT);
        verify(duplicate).close();
    }

    @Test
    void cancellationExceptionsFromTheSourceStillFailTheStream() {
        UUID token = UUID.randomUUID();
        ReActAgent failed = agent(Flux.error(new CancellationException("provider cancelled")));
        when(builder.build()).thenReturn(failed);
        StepVerifier.create(controller.chat("one", "a", token))
                .expectErrorMessage("provider cancelled")
                .verify(TIMEOUT);
        verify(failed).close();
        assertNotActive(token);
    }

    @Test
    void streamsTextWithoutAToken() {
        ReActAgent normal = agent(Flux.just(TEXT));
        when(builder.build()).thenReturn(normal);
        StepVerifier.create(controller.chat("one", "a", null))
                .expectNext("hi")
                .expectComplete()
                .verify(TIMEOUT);
        verify(normal).close();
    }

    private static ReActAgent agent(Flux<? extends AgentEvent> events) {
        ReActAgent agent = mock(ReActAgent.class);
        when(agent.prepareRun(anyList(), any()))
                .thenReturn(AgentRun.<AgentEvent>create("demo", () -> Flux.from(events)));
        return agent;
    }

    private void assertNotActive(UUID token) {
        StepVerifier.create(controller.stop(token))
                .expectErrorMatches(
                        e ->
                                e instanceof ResponseStatusException response
                                        && response.getStatusCode().equals(HttpStatus.NOT_FOUND))
                .verify(TIMEOUT);

        // A leaked terminal handle would also return 404, but would block a new registration.
        ReActAgent probe = agent(Flux.empty());
        when(builder.build()).thenReturn(probe);
        StepVerifier.create(controller.chat("probe", "unused", token))
                .expectComplete()
                .verify(TIMEOUT);
        verify(probe).close();
    }
}
