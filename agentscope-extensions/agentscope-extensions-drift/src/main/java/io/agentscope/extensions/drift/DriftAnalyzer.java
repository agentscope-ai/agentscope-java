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
package io.agentscope.extensions.drift;

import io.agentscope.extensions.drift.DriftSnapshot.Label;
import io.agentscope.extensions.drift.DriftSnapshot.Transition;
import io.agentscope.extensions.drift.DriftSnapshot.Turn;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/** 纯顺序状态机；调用方负责同步与调度。 */
final class DriftAnalyzer {
    private final DriftConfig config;
    private final Deque<Entry> history = new ArrayDeque<>();
    private double[] baseline;
    private double[] previous;
    private double deviation;
    private boolean available;
    private boolean armed = true;
    private Candidate pending;
    private long processed;

    DriftAnalyzer(DriftConfig config) {
        this.config = config;
    }

    void accept(long sequence, String text, boolean truncated, double[] embedding) {
        skipTo(sequence - 1);
        double[] vector = unit(embedding, config.maxDimensions());
        if (baseline != null && vector.length != baseline.length) {
            throw new IllegalArgumentException("Embedding dimensions changed");
        }
        processed = sequence;
        available = true;
        Entry entry = new Entry(sequence, text, truncated, true);
        history.addLast(entry);
        if (baseline == null) {
            baseline = vector;
        } else {
            double distance = distance(baseline, vector);
            entry.distance = distance;
            deviation =
                    (1 - config.deviationAlpha()) * deviation + config.deviationAlpha() * distance;
            if (pending != null) {
                observeCandidate(vector);
            } else if (armed
                    && previous != null
                    && distance >= config.shiftDistance()
                    && distance(previous, vector) >= config.shiftDistance()) {
                entry.transition = Transition.PENDING;
                pending = new Candidate(entry, vector);
                armed = false;
            } else {
                if (previous != null && distance(previous, vector) < config.shiftDistance()) {
                    armed = true;
                }
                baseline = blend(baseline, vector, config.baselineAlpha());
            }
        }
        previous = vector;
        trim();
    }

    void missing(long sequence) {
        skipTo(sequence);
    }

    /** 大段丢弃只处理会影响候选和窗口的有界部分。 */
    void skipTo(long target) {
        if (target <= processed) return;
        long gap = target - processed;
        if (pending != null) {
            long elapsed = Math.min(gap, config.confirmationTurns() - pending.elapsed);
            pending.elapsed += (int) elapsed;
            settle();
        }
        available = false;
        previous = null;
        if (gap >= config.windowSize()) history.clear();
        long first = Math.max(processed + 1, target - config.windowSize() + 1);
        for (long sequence = first; sequence <= target; sequence++) {
            history.addLast(new Entry(sequence, "", false, false));
        }
        processed = target;
        trim();
    }

    private void observeCandidate(double[] vector) {
        pending.elapsed++;
        pending.valid++;
        if (distance(pending.vector, vector) <= config.supportDistance()) {
            pending.support++;
            for (int i = 0; i < vector.length; i++) pending.sum[i] += vector[i];
        }
        settle();
    }

    private void settle() {
        if (pending.elapsed < config.confirmationTurns()) return;
        if (pending.support >= config.requiredSupport()) {
            double[] rootedBaseline = unitOrFallback(pending.sum, pending.vector);
            pending.entry.transition = Transition.ROOTED;
            baseline = rootedBaseline;
        } else {
            pending.entry.transition =
                    pending.valid == config.confirmationTurns()
                            ? Transition.ORPHAN
                            : Transition.INSUFFICIENT_EVIDENCE;
        }
        pending = null;
    }

    private void trim() {
        while (history.size() > config.windowSize()) history.removeFirst();
    }

    long processed() {
        return processed;
    }

    Double deviation() {
        return available ? deviation : null;
    }

    int decidedCount() {
        return (int)
                history.stream()
                        .filter(
                                e ->
                                        e.transition == Transition.ROOTED
                                                || e.transition == Transition.ORPHAN)
                        .count();
    }

    Double continuity() {
        if (!available) return null;
        int decided = decidedCount();
        return decided == 0
                ? 1.0
                : (double) history.stream().filter(e -> e.transition == Transition.ROOTED).count()
                        / decided;
    }

    Label label() {
        if (!available) return Label.UNAVAILABLE;
        boolean highD = deviation >= config.highDeviation();
        boolean highC = continuity() >= config.highContinuity();
        return highC ? (highD ? Label.EXTEND : Label.DEEP) : (highD ? Label.DRIFT : Label.SPIN);
    }

    List<Turn> turns() {
        List<Turn> result = new ArrayList<>(history.size());
        for (Entry entry : history)
            result.add(
                    new Turn(
                            entry.sequence,
                            entry.text,
                            entry.truncated,
                            entry.distance,
                            entry.transition,
                            entry.available));
        return result;
    }

    static double[] unit(double[] input, int maxDimensions) {
        if (input == null || input.length == 0 || input.length > maxDimensions) {
            throw new IllegalArgumentException("Invalid embedding dimensions");
        }
        double scale = 0;
        for (double value : input) {
            if (!Double.isFinite(value)) throw new IllegalArgumentException("Non-finite embedding");
            scale = Math.max(scale, Math.abs(value));
        }
        if (scale == 0) throw new IllegalArgumentException("Zero embedding");
        double squared = 0;
        for (double value : input) squared += (value / scale) * (value / scale);
        double norm = Math.sqrt(squared);
        double[] output = new double[input.length];
        for (int i = 0; i < input.length; i++) output[i] = (input[i] / scale) / norm;
        return output;
    }

    private static double[] unitOrFallback(double[] vector, double[] fallback) {
        double max = 0;
        for (double value : vector) max = Math.max(max, Math.abs(value));
        return max < 1e-12 ? fallback.clone() : unit(vector, vector.length);
    }

    private static double distance(double[] left, double[] right) {
        double dot = 0;
        for (int i = 0; i < left.length; i++) dot += left[i] * right[i];
        return 1 - Math.max(-1, Math.min(1, dot));
    }

    private static double[] blend(double[] baseline, double[] vector, double alpha) {
        double[] blended = new double[baseline.length];
        double max = 0;
        for (int i = 0; i < blended.length; i++) {
            blended[i] = (1 - alpha) * baseline[i] + alpha * vector[i];
            max = Math.max(max, Math.abs(blended[i]));
        }
        return max < 1e-12 ? vector : unit(blended, blended.length);
    }

    private static final class Entry {
        final long sequence;
        final String text;
        final boolean truncated;
        final boolean available;
        Double distance;
        Transition transition = Transition.NONE;

        Entry(long sequence, String text, boolean truncated, boolean available) {
            this.sequence = sequence;
            this.text = text;
            this.truncated = truncated;
            this.available = available;
        }
    }

    private static final class Candidate {
        final Entry entry;
        final double[] vector;
        final double[] sum;
        int elapsed;
        int valid;
        int support;

        Candidate(Entry entry, double[] vector) {
            this.entry = entry;
            this.vector = vector;
            this.sum = vector.clone();
        }
    }
}
