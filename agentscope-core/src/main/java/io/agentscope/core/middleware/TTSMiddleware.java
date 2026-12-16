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
package io.agentscope.core.middleware;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.DataBlockDeltaEvent;
import io.agentscope.core.event.DataBlockEndEvent;
import io.agentscope.core.event.DataBlockStartEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.TextBlockEndEvent;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.model.tts.TTSModel;
import io.agentscope.core.model.tts.TTSResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Adds speech to reply text without changing the agent result. Sentences are synthesized
 * sequentially while the original text continues downstream. Each audio block references its
 * originating text block through the {@code textBlockId} metadata entry.
 */
public final class TTSMiddleware implements MiddlewareBase {
    private final TTSModel model;

    /** Use a dedicated model for each concurrent invocation when the model owns a live session. */
    public TTSMiddleware(TTSModel model) {
        this.model = Objects.requireNonNull(model);
    }

    @Override
    public Set<ExtensionPoint> activePoints() {
        return Set.of(ExtensionPoint.ON_AGENT);
    }

    @Override
    public Flux<AgentEvent> onAgent(
            Agent agent,
            RuntimeContext ctx,
            AgentInput input,
            Function<AgentInput, Flux<AgentEvent>> next) {
        return Flux.defer(
                () -> {
                    Segments segments = new Segments();
                    List<AgentEvent> terminal = new ArrayList<>(2);
                    // Subscribe to the agent once. Only the result and end wait for outstanding
                    // audio.
                    return next.apply(input)
                            .filter(
                                    event -> {
                                        if (event instanceof AgentResultEvent
                                                || event instanceof AgentEndEvent) {
                                            terminal.add(event);
                                            return false;
                                        }
                                        return true;
                                    })
                            .publish(
                                    events ->
                                            Flux.merge(
                                                    events,
                                                    events.concatMapIterable(segments::accept)
                                                            .concatWith(
                                                                    Flux.defer(segments::finish))
                                                            .concatMap(this::speak)))
                            .concatWith(Flux.defer(() -> Flux.fromIterable(terminal)));
                });
    }

    private Flux<TTSResponse> synthesize(String text) {
        if (!model.supportsRealtime()) return model.synthesize(text);
        return Flux.usingWhen(
                Mono.just(model),
                session ->
                        Mono.defer(session::connect)
                                .then(Mono.defer(() -> session.push(text)))
                                .thenMany(Flux.defer(() -> session.synthesize(null))),
                TTSModel::close);
    }

    private Flux<AgentEvent> speak(Unit unit) {
        AudioBlock block = new AudioBlock(unit.origin());
        return Flux.defer(() -> synthesize(unit.text()))
                .concatMapIterable(block::audio)
                .concatWith(Flux.defer(block::end))
                .onErrorResume(error -> block.failed())
                .map(block::correlate);
    }

    private record Unit(TextBlockDeltaEvent origin, String text) {}

    private static final class AudioBlock {
        private final TextBlockDeltaEvent origin;
        private final String id = UUID.randomUUID().toString();
        private boolean started;

        AudioBlock(TextBlockDeltaEvent origin) {
            this.origin = origin;
        }

        List<AgentEvent> audio(TTSResponse response) {
            if (response.audio() == null) return List.of();
            if (!(response.audio().getSource() instanceof Base64Source source)) {
                throw new IllegalArgumentException("Expected inline TTS audio");
            }
            String reply = origin.getReplyId();
            AgentEvent delta = new DataBlockDeltaEvent(reply, id, source.getData());
            if (started) return List.of(delta);
            started = true;
            return List.of(new DataBlockStartEvent(reply, id, response.mediaType()), delta);
        }

        Flux<AgentEvent> end() {
            return started
                    ? Flux.just(new DataBlockEndEvent(origin.getReplyId(), id))
                    : Flux.empty();
        }

        Flux<AgentEvent> failed() {
            var failure = new TTSSynthesisFailedEvent(origin.getReplyId(), origin.getBlockId(), id);
            return end().concatWith(Mono.just(failure));
        }

        AgentEvent correlate(AgentEvent event) {
            return event.withSource(origin.getSource())
                    .withExecution(origin.getExecution())
                    .withMetadataEntry("textBlockId", origin.getBlockId());
        }
    }

    private record Key(String replyId, String blockId) {}

    private static final class Segments {
        private final Map<Key, Pending> pending = new LinkedHashMap<>();

        List<Unit> accept(AgentEvent event) {
            if (event instanceof TextBlockDeltaEvent delta
                    && delta.getDelta() != null
                    && delta.getReplyId() != null
                    && delta.getBlockId() != null) {
                Key key = new Key(delta.getReplyId(), delta.getBlockId());
                return pending.computeIfAbsent(key, ignored -> new Pending(delta))
                        .append(delta.getDelta());
            }
            if (event instanceof TextBlockEndEvent end) {
                Pending tail = pending.remove(new Key(end.getReplyId(), end.getBlockId()));
                if (tail != null) return tail.flush();
            }
            return List.of();
        }

        Flux<Unit> finish() {
            return Flux.fromIterable(pending.values()).concatMapIterable(Pending::flush);
        }
    }

    private static final class Pending {
        private static final int MAX_CHARS = 256;
        private final TextBlockDeltaEvent origin;
        private final StringBuilder text = new StringBuilder();

        Pending(TextBlockDeltaEvent origin) {
            this.origin = origin;
        }

        List<Unit> append(String delta) {
            List<Unit> units = new ArrayList<>();
            for (int i = 0; i < delta.length(); i++) {
                char ch = delta.charAt(i);
                text.append(ch);
                if (".!?\n\u3002\uff01\uff1f".indexOf(ch) >= 0
                        || (text.length() >= MAX_CHARS && !Character.isHighSurrogate(ch))) {
                    units.addAll(flush());
                }
            }
            return units;
        }

        List<Unit> flush() {
            String sentence = text.toString().strip();
            text.setLength(0);
            return sentence.isEmpty() ? List.of() : List.of(new Unit(origin, sentence));
        }
    }
}
