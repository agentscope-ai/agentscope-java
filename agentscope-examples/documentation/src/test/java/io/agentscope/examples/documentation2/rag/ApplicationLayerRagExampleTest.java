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
package io.agentscope.examples.documentation2.rag;

import static io.agentscope.examples.documentation2.rag.ApplicationLayerRagExample.stream;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.examples.documentation2.rag.ApplicationLayerRagExample.AgentUpdate;
import io.agentscope.examples.documentation2.rag.ApplicationLayerRagExample.RetrievalResult;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

class ApplicationLayerRagExampleTest {

    @Test
    void emitsRankedSourcesThenForwardsTheOriginalAgentEvents() {
        var delta = new TextBlockDeltaEvent("reply", "block", "30 days");
        var end = new AgentEndEvent("reply");
        var events =
                stream(
                        "annual refunds china",
                        prompt -> {
                            String text = prompt.getTextContent();
                            assertTrue(text.contains("[refund-policy]\nRefunds are available"));
                            assertTrue(text.contains("[support-hours]\nCustomer support"));
                            assertFalse(text.contains("[security]"));
                            assertFalse(text.contains("Billing FAQ"));
                            return Flux.just(delta, end);
                        });

        StepVerifier.create(events)
                .assertNext(
                        event -> {
                            var matches = assertInstanceOf(RetrievalResult.class, event).matches();
                            assertEquals(2, matches.size());
                            var document = matches.get(0).document();
                            assertEquals("refund-policy", document.docId());
                            assertEquals("refunds-1", document.chunkId());
                            assertEquals("Billing FAQ", document.metadata().get("source"));
                            assertTrue(document.content().contains("30 days"));
                            assertEquals(2, matches.get(0).score());
                            assertEquals("support-hours", matches.get(1).document().docId());
                            assertEquals(1, matches.get(1).score());
                        })
                .expectNext(new AgentUpdate(delta), new AgentUpdate(end))
                .verifyComplete();
    }

    @Test
    void emitsAnEmptyResultAndStillForwardsTheQuestion() {
        var end = new AgentEndEvent("reply");
        var events =
                stream(
                        "weather",
                        prompt -> {
                            assertTrue(
                                    prompt.getTextContent()
                                            .contains("No relevant documents were retrieved."));
                            assertTrue(prompt.getTextContent().contains("weather"));
                            return Flux.just(end);
                        });

        StepVerifier.create(events)
                .expectNext(new RetrievalResult(List.of()), new AgentUpdate(end))
                .verifyComplete();
    }

    @Test
    void cancellingAfterRetrievalSkipsTheAgent() {
        AtomicBoolean invoked = new AtomicBoolean();
        var events =
                stream(
                        "refunds",
                        prompt -> {
                            invoked.set(true);
                            return Flux.empty();
                        });

        StepVerifier.create(events.take(1))
                .assertNext(event -> assertInstanceOf(RetrievalResult.class, event))
                .verifyComplete();
        assertFalse(invoked.get());
    }
}
