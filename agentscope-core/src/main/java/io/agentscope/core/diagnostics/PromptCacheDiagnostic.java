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
package io.agentscope.core.diagnostics;

import io.agentscope.core.middleware.ModelRequestPreparer;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * One prompt-cache diagnostic for a successful model call.
 *
 * <p>The report keeps server cache usage and the local request diff separate. Its possible causes
 * are only hints: an unchanged local fingerprint cannot prove that the server evicted the cache,
 * because formatter behavior and provider internals are outside this view.
 */
public record PromptCacheDiagnostic(
        String callId,
        ModelRequestPreparer.Purpose purpose,
        String sessionCorrelationId,
        String agentCorrelationId,
        long previousInputTokens,
        long currentInputTokens,
        long cachedTokens,
        long cacheCreationTokens,
        long estimatedMissedTokens,
        int noiseFloor,
        Duration idleDuration,
        boolean modelChanged,
        ReportedCacheState reportedCache,
        double reusablePrefixRatio,
        String firstChangedSection,
        List<String> observedChanges,
        List<PossibleCause> possibleCauses,
        boolean inconsistent) {

    public PromptCacheDiagnostic {
        Objects.requireNonNull(callId, "callId");
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(sessionCorrelationId, "sessionCorrelationId");
        Objects.requireNonNull(agentCorrelationId, "agentCorrelationId");
        Objects.requireNonNull(idleDuration, "idleDuration");
        Objects.requireNonNull(reportedCache, "reportedCache");
        Objects.requireNonNull(firstChangedSection, "firstChangedSection");
        observedChanges = List.copyOf(observedChanges);
        possibleCauses = List.copyOf(possibleCauses);
    }

    /** Whether this provider has reported non-zero cache counts for the current model. */
    public enum ReportedCacheState {
        UNKNOWN,
        REPORTED
    }

    /**
     * A possible explanation for the observed miss. These values are not proven attributions and
     * more than one can apply to the same call.
     */
    public enum PossibleCause {
        LOCAL_REQUEST_CHANGED,
        MODEL_CHANGED,
        TTL_EXPIRED,
        INDETERMINATE,
        NO_BASELINE
    }

    /** Current cache hit ratio from the provider-reported token counters, or zero without input. */
    public double cacheHitRatio() {
        return currentInputTokens > 0 ? (double) cachedTokens / currentInputTokens : 0.0;
    }

    /** Formats this result as a human-readable diagnostic report. */
    public String format() {
        StringBuilder out = new StringBuilder();
        out.append("Prompt Cache Diagnostics\n\n");
        out.append("Server cache usage\n");
        appendTokens(out, "Previous input", previousInputTokens);
        appendTokens(out, "Current input", currentInputTokens);
        appendTokens(out, "Cached input", cachedTokens);
        appendTokens(out, "Cache creation", cacheCreationTokens);
        appendTokens(out, "Estimated miss", estimatedMissedTokens);
        out.append(
                String.format(
                        Locale.ROOT,
                        "  %-17s %s%n",
                        "Idle since prev",
                        formatDuration(idleDuration)));
        out.append(String.format(Locale.ROOT, "  %-17s %s%n", "Model changed", modelChanged));
        out.append(String.format(Locale.ROOT, "  %-17s %s%n", "Cache reporting", reportedCache));

        out.append("\nLocal request diff\n");
        if (possibleCauses.contains(PossibleCause.NO_BASELINE)) {
            out.append(String.format(Locale.ROOT, "  %-17s %s%n", "Reusable prefix", "n/a"));
        } else {
            out.append(
                    String.format(
                            Locale.ROOT,
                            "  %-17s %.1f%%%n",
                            "Reusable prefix",
                            reusablePrefixRatio * 100.0));
        }
        out.append(
                String.format(Locale.ROOT, "  %-17s %s%n", "First changed", firstChangedSection));
        if (!observedChanges.isEmpty()) {
            out.append("  Observed changes\n");
            for (String change : observedChanges) {
                out.append("    - ").append(change).append('\n');
            }
        }

        if (!possibleCauses.isEmpty()) {
            out.append("\nPossible causes (hints):\n");
            for (PossibleCause cause : possibleCauses) {
                out.append("    - ").append(describe(cause)).append('\n');
            }
        }

        if (inconsistent) {
            out.append(
                    "\nCross-check: inconsistent (local prefix estimate differs from reported"
                            + " cached tokens)");
        }
        return out.toString();
    }

    private static void appendTokens(StringBuilder out, String label, long tokens) {
        out.append(String.format(Locale.ROOT, "  %-17s %,d tokens%n", label, tokens));
    }

    private static String formatDuration(Duration duration) {
        long millis = Math.max(0, duration.toMillis());
        if (millis < 60_000) {
            return String.format(Locale.ROOT, "%.1fs", millis / 1000.0);
        }
        return String.format(Locale.ROOT, "%.1fm", millis / 60_000.0);
    }

    private static String describe(PossibleCause cause) {
        return switch (cause) {
            case LOCAL_REQUEST_CHANGED -> "Local request changed";
            case MODEL_CHANGED -> "Model changed";
            case TTL_EXPIRED -> "TTL may have expired";
            case INDETERMINATE -> "Cause could not be determined";
            case NO_BASELINE -> "No previous successful call";
        };
    }
}
