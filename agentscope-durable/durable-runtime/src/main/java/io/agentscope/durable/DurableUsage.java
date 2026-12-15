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
package io.agentscope.durable;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableTypes.ModelCallView;
import io.agentscope.durable.DurableTypes.TokenUsage;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Committed model consumption and separately reported tool consumption. Totals and the
 * model breakdown describe the same calls. Provider requests count only observed attempts.
 */
public record DurableUsage(Totals total, List<Model> models, Map<String, Tool> tools) {
    public DurableUsage {
        models = List.copyOf(models);
        tools = Map.copyOf(tools);
    }

    /** Null token counters are unknown. Details such as cached input are already included. */
    public record Totals(
            long calls, long requests, long retries, TokenUsage tokens, boolean complete) {
        public long knownTokens() {
            return Math.addExact(known(tokens.inputTokens()), known(tokens.outputTokens()));
        }

        /** Estimate from known counts at caller-supplied flat rates per million tokens. */
        public BigDecimal estimateCost(BigDecimal inputPerMillion, BigDecimal outputPerMillion) {
            return inputPerMillion
                    .multiply(BigDecimal.valueOf(known(tokens.inputTokens())))
                    .add(
                            outputPerMillion.multiply(
                                    BigDecimal.valueOf(known(tokens.outputTokens()))))
                    .movePointLeft(6);
        }

        private static long known(Long value) {
            return value == null ? 0 : value;
        }
    }

    /** Calls are attributed to the first attempt. Subsequent attempts use their own provider. */
    public record Model(String provider, String model, String purpose, Totals usage) {}

    /** A tool is counted once per call ID. Only explicitly reported usage is included. */
    public record Tool(long calls, long reports, TokenUsage tokens) {}

    private record Key(String provider, String model, String purpose) {}

    private static final TokenUsage UNKNOWN = new TokenUsage(null, null, Map.of());

    private static final class Counts {
        long calls;
        long requests;
        long retries;
        TokenUsage tokens = UNKNOWN;
        boolean complete = true;

        void add(long starts, long attempts, long repeated, TokenUsage usage, boolean measured) {
            calls += starts;
            requests += attempts;
            retries += repeated;
            if (usage != null) tokens = tokens.plus(usage);
            complete &= measured;
        }

        Totals snapshot() {
            return new Totals(calls, requests, retries, tokens, complete);
        }
    }

    static final class Accumulator {
        private final Counts total = new Counts();
        private final Map<Key, Counts> models = new LinkedHashMap<>();
        private final Map<String, Tool> tools = new LinkedHashMap<>();

        void unmetered() {
            total.complete = false;
        }

        void model(ModelCallView call, boolean collecting) {
            // A queued model reply contributes its usage in the receiving Run, without
            // consuming a second call. A committed replay emits no new model facts.
            long starts = collecting ? 0 : 1;
            int attempts = call.requests().size();
            total.add(
                    starts,
                    attempts,
                    Math.max(0, attempts - 1),
                    call.usage(),
                    call.usageComplete());
            if (attempts == 0) {
                bucket(call, null).add(starts, 0, 0, call.usage(), call.usageComplete());
                return;
            }
            for (var request : call.requests()) {
                boolean first = request.attempt() == 1;
                bucket(call, request.provider())
                        .add(
                                first ? starts : 0,
                                1,
                                first ? 0 : 1,
                                request.usage(),
                                request.usageComplete() && call.usageComplete());
            }
        }

        private Counts bucket(ModelCallView call, String provider) {
            return models.computeIfAbsent(
                    new Key(provider, call.model(), call.purpose()), ignored -> new Counts());
        }

        void tool(JsonNode data) {
            String name = data.path("name").asText("");
            var previous = tools.getOrDefault(name, new Tool(0, 0, UNKNOWN));
            var report = DurableJson.convert(data.get("usage"), TokenUsage.class);
            tools.put(
                    name,
                    new Tool(
                            previous.calls() + 1,
                            previous.reports() + (report == null ? 0 : 1),
                            report == null ? previous.tokens() : previous.tokens().plus(report)));
        }

        DurableUsage snapshot() {
            var breakdown =
                    models.entrySet().stream()
                            .map(
                                    entry -> {
                                        var key = entry.getKey();
                                        return new Model(
                                                key.provider(),
                                                key.model(),
                                                key.purpose(),
                                                entry.getValue().snapshot());
                                    })
                            .toList();
            return new DurableUsage(total.snapshot(), breakdown, tools);
        }
    }
}
