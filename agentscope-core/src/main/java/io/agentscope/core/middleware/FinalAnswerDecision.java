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

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import java.util.List;
import java.util.Objects;

/**
 * Decision returned from {@link MiddlewareBase#onFinalAnswer}. Immutable value
 * type, constructed through the static factories:
 *
 * <ul>
 *   <li>{@link #accept()} — the candidate counts; output it unchanged and finish
 *   <li>{@link #accept(Msg)} — output the given assistant message instead; the replacement is fed
 *       forward to later gates and, if the round is accepted, memorized and delivered as
 *       the chain's output
 *   <li>{@link #retry(List)} / {@link #retry(Msg)} — the candidate does not count; it
 *       is handed back to the model with the injected user messages — on the retry's
 *       model requests only, never into the context — and reasoning re-runs
 * </ul>
 *
 * <p>The decision vocabulary may grow through new factory methods in future releases; do
 * not write exhaustive switch expressions over {@link Kind} without a {@code default}
 * branch.
 *
 * @author shanhongyu
 */
public final class FinalAnswerDecision {

    /** Decision kind. */
    public enum Kind {
        /** The candidate counts and is output, possibly replaced. */
        ACCEPT,

        /** The candidate is rejected; reasoning re-runs with the injected messages. */
        RETRY
    }

    /** Shared plain-accept instance. */
    private static final FinalAnswerDecision ACCEPT =
            new FinalAnswerDecision(Kind.ACCEPT, null, List.of());

    /** The decision kind. */
    private final Kind kind;

    /** Replacement message on an accept-with-replacement; {@code null} otherwise. */
    private final Msg replacement;

    /** Messages injected on a retry; empty otherwise. */
    private final List<Msg> retryMessages;

    /** Creates a decision; use the static factories. */
    private FinalAnswerDecision(Kind kind, Msg replacement, List<Msg> retryMessages) {
        this.kind = kind;
        this.replacement = replacement;
        this.retryMessages = retryMessages;
    }

    /**
     * The candidate counts and is output unchanged.
     *
     * @return a plain accept with no replacement
     */
    public static FinalAnswerDecision accept() {
        return ACCEPT;
    }

    /**
     * The candidate counts but {@code replacement} is output (and memorized) instead.
     *
     * @param replacement the assistant message to output and memorize instead of the candidate
     * @return an accept carrying the replacement
     * @throws NullPointerException if {@code replacement} is {@code null}
     * @throws IllegalArgumentException if {@code replacement} is not an assistant message — it
     *     takes the candidate's place in the conversation, the turn's answer
     */
    public static FinalAnswerDecision accept(Msg replacement) {
        Objects.requireNonNull(replacement);
        return new FinalAnswerDecision(
                Kind.ACCEPT, requireRole(replacement, MsgRole.ASSISTANT, "replacement"), List.of());
    }

    /**
     * The candidate is rejected; the model gets it back together with {@code msgs} on every
     * request of the retry — the context itself is left untouched — and reasoning re-runs.
     * An empty list is honored: the model gets its draft back with a bare rejection notice and
     * no corrective signal — prefer injecting at least one message explaining what to fix.
     *
     * @param msgs the user messages injected after the rejected candidate
     * @return a retry carrying the injected messages
     * @throws NullPointerException if {@code msgs} or one of its elements is {@code null}
     * @throws IllegalArgumentException if a message is not a user message — it stands between
     *     the rejected draft and the model's next turn, where another role would leave two
     *     assistant turns in a row, or an orphan tool message
     */
    public static FinalAnswerDecision retry(List<Msg> msgs) {
        List<Msg> messages = List.copyOf(Objects.requireNonNull(msgs));
        messages.forEach(message -> requireRole(message, MsgRole.USER, "retry message"));
        return new FinalAnswerDecision(Kind.RETRY, null, messages);
    }

    /**
     * The candidate is rejected; the model gets it back together with {@code msg} on every
     * request of the retry — the context itself is left untouched — and reasoning re-runs.
     *
     * @param msg the user message injected after the rejected candidate
     * @return a retry carrying the injected message
     * @throws NullPointerException if {@code msg} is {@code null}
     * @throws IllegalArgumentException if {@code msg} is not a user message
     */
    public static FinalAnswerDecision retry(Msg msg) {
        return retry(List.of(Objects.requireNonNull(msg)));
    }

    /**
     * Returns {@code message} when it carries {@code role}: what a decision puts into the
     * conversation must keep its roles well-formed.
     */
    private static Msg requireRole(Msg message, MsgRole role, String what) {
        if (message.getRole() != role) {
            throw new IllegalArgumentException(
                    "A final-answer "
                            + what
                            + " must carry the "
                            + role
                            + " role, not "
                            + message.getRole());
        }
        return message;
    }

    /**
     * Returns the decision kind.
     *
     * @return the decision kind
     */
    public Kind kind() {
        return kind;
    }

    /**
     * Returns whether this decision rejects the candidate.
     *
     * @return {@code true} when the decision is a retry
     */
    public boolean isRetry() {
        return kind == Kind.RETRY;
    }

    /**
     * Returns the replacement message.
     *
     * @return the message to output instead of the candidate, or {@code null} on a plain
     *     accept or retry
     */
    public Msg replacement() {
        return replacement;
    }

    /**
     * Returns the messages injected on a retry.
     *
     * @return the injected messages; empty unless {@link Kind#RETRY}
     */
    public List<Msg> retryMessages() {
        return retryMessages;
    }

    /** Returns a debug representation of this decision. */
    @Override
    public String toString() {
        return kind == Kind.RETRY
                ? "FinalAnswerDecision.RETRY" + retryMessages
                : "FinalAnswerDecision.ACCEPT"
                        + (replacement != null ? "(" + replacement.getTextContent() + ")" : "");
    }
}
