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
package io.agentscope.harness.agent.coordination;

/**
 * What a cancel request achieved at the moment it was answered.
 *
 * <p>The three flags are deliberately separate. A request handled by an instance that owns no run
 * is a success ({@code accepted}) even though nothing was executed there
 * ({@code executedLocally == false}) and the turn has not necessarily stopped yet
 * ({@code confirmed == false}). Collapsing them into one boolean is what makes a stop button lie.
 *
 * @param gateKey the session/gate key the request was filed under
 * @param accepted whether the intent was recorded durably enough for the owner to see
 * @param executedLocally whether this instance stopped a run itself
 * @param confirmed whether the turn is known to have reached a terminal state
 * @param confidence how far the confirmation got: {@code turn_observed} when a running turn
 *     aborted on the request, {@code run_gone} when the session simply had no run left, {@code
 *     not_confirmed} otherwise. Only meaningful when {@code confirmed} is true; the label exists so
 *     a caller never has to guess what was confirmed.
 * @param detail human-readable explanation, safe to log
 */
public record CancelOutcome(
        String gateKey,
        boolean accepted,
        boolean executedLocally,
        boolean confirmed,
        String confidence,
        String detail) {

    /** Level of confirmation: a running turn observed the request and aborted at a boundary. */
    public static final String CONFIDENCE_TURN_OBSERVED = "turn_observed";

    /**
     * Level of confirmation: the session holds no run at the moment of the probe.
     *
     * <p>This answers the case {@code turn_observed} cannot: a stop requested between two turns has
     * no running turn to observe it, so it would otherwise wait out the whole timeout and report
     * "not confirmed" while the truth is "nothing was running". It proves the session is idle
     * <em>now</em>, not that every downstream effect of the previous turn has been undone.
     */
    public static final String CONFIDENCE_RUN_GONE = "run_gone";

    /** Level of confirmation: nothing confirms the turn stopped yet. */
    public static final String CONFIDENCE_NOT_CONFIRMED = "not_confirmed";

    /** The intent was recorded; the owning instance will observe it at its next boundary. */
    public static CancelOutcome accepted(String gateKey) {
        return new CancelOutcome(
                gateKey,
                true,
                false,
                false,
                CONFIDENCE_NOT_CONFIRMED,
                "cancel intent recorded; the instance holding the turn will stop at its next"
                        + " boundary");
    }

    /** Nothing could be recorded (unknown session, blank key). */
    public static CancelOutcome rejected(String gateKey, String detail) {
        return new CancelOutcome(gateKey, false, false, false, CONFIDENCE_NOT_CONFIRMED, detail);
    }

    /** A running turn was observed aborting on the request. */
    public static CancelOutcome confirmed(String gateKey, String confidence) {
        return new CancelOutcome(
                gateKey,
                true,
                false,
                true,
                confidence,
                "a running turn observed the request and aborted at an execution boundary");
    }

    /** The session was already idle: there was no run left to stop. */
    public static CancelOutcome runGone(String gateKey) {
        return new CancelOutcome(
                gateKey,
                true,
                false,
                true,
                CONFIDENCE_RUN_GONE,
                "the session held no running turn at the time of the check; nothing was left to"
                        + " stop");
    }

    /** The request was recorded but nothing confirmed it took effect before the deadline. */
    public static CancelOutcome notConfirmed(String gateKey, String detail) {
        return new CancelOutcome(gateKey, true, false, false, CONFIDENCE_NOT_CONFIRMED, detail);
    }
}
