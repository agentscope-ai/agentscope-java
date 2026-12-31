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
import io.agentscope.durable.DurableMessages.Input;
import io.agentscope.durable.DurableTypes.ActiveTurnCancellation;
import io.agentscope.durable.DurableTypes.EventFilter;
import io.agentscope.durable.DurableTypes.EventPage;
import io.agentscope.durable.DurableTypes.HistoryPage;
import io.agentscope.durable.DurableTypes.LiveEvent;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.SessionView;
import io.agentscope.durable.DurableTypes.Snapshot;
import io.agentscope.durable.DurableTypes.ThreadPage;
import io.agentscope.durable.DurableTypes.TurnPage;
import io.agentscope.durable.DurableTypes.TurnView;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/** A business conversation. Context and execution belong to its explicit Threads. */
public final class DurableSession {
    private final DurableRuntime runtime;
    private final SessionKey key;

    DurableSession(DurableRuntime runtime, SessionKey key) {
        this.runtime = runtime;
        this.key = key;
    }

    public SessionKey key() {
        return key;
    }

    Wakeups wakeups() {
        return runtime.wakeups();
    }

    SessionEventPush sessionEventPush() {
        return runtime.sessionEventPush(key());
    }

    LiveEvents liveEvents() {
        return runtime.liveEvents();
    }

    List<LiveEvent> pendingPreviews(List<LiveEvent> batch) {
        var identities = batch.stream().map(DurableTypes.PreviewIdentity::of).toList();
        var eligible =
                DurableJson.convert(
                        call("previewEligibility", "identities", identities), Boolean[].class);
        if (eligible.length != batch.size())
            throw new DurableException(
                    DurableException.Code.INCOMPATIBLE, "Preview response length differs");
        var pending = new ArrayList<LiveEvent>(batch.size());
        for (int i = 0; i < eligible.length; i++)
            if (Boolean.TRUE.equals(eligible[i])) pending.add(batch.get(i));
        return pending;
    }

    JsonNode call(String operation, Object... fields) {
        Object[] values = new Object[fields.length + 2];
        values[0] = "session";
        values[1] = key;
        System.arraycopy(fields, 0, values, 2, fields.length);
        return runtime.call(operation, values);
    }

    /** Committed consumption across all Threads in this Session. */
    public DurableUsage usage() {
        return DurableJson.convert(call("getUsage"), DurableUsage.class);
    }

    public SessionView view() {
        return DurableJson.convert(call("getSession"), SessionView.class);
    }

    public SessionView close() {
        return DurableJson.convert(call("closeSession"), SessionView.class);
    }

    /**
     * Requests cancellation of the started head of one Thread, or of every open Thread when
     * threadId is null. Retrying the same request returns its original targets.
     */
    public ActiveTurnCancellation cancelActiveTurns(String requestId, String threadId) {
        return DurableJson.convert(
                call("cancelActiveTurns", "requestId", requestId, "threadId", threadId),
                ActiveTurnCancellation.class);
    }

    public DurableThread mainThread() {
        return getThread(view().primaryThreadId());
    }

    public DurableThread getThread(String threadId) {
        call("getThread", "threadId", threadId);
        return new DurableThread(runtime, this, threadId);
    }

    public DurableThread createThread(String threadId, String definition) {
        call("createThread", "threadId", threadId, "definition", definition);
        return new DurableThread(runtime, this, threadId);
    }

    public ThreadPage listThreads(String cursor, int limit) {
        return DurableJson.convert(
                call("listThreads", "cursor", cursor, "limit", limit), ThreadPage.class);
    }

    public Snapshot snapshot() {
        return snapshot(EventFilter.all());
    }

    public Snapshot snapshot(EventFilter filter) {
        return DurableJson.convert(call("snapshot", "filter", filter), Snapshot.class);
    }

    public EventPage listEvents(String cursor, int limit) {
        return listEvents(EventFilter.all(), cursor, limit);
    }

    /** Limit bounds scanned Session events; an empty filtered page can still advance its cursor. */
    public EventPage listEvents(EventFilter filter, String cursor, int limit) {
        return DurableJson.convert(
                call("events", "filter", filter, "cursor", cursor, "limit", limit),
                EventPage.class);
    }

    /** Pages committed events newest first, strictly before the supplied Session cursor. */
    public EventPage listEventsBefore(String cursor, int limit) {
        return listEventsBefore(EventFilter.all(), cursor, limit);
    }

    public EventPage listEventsBefore(EventFilter filter, String cursor, int limit) {
        return DurableJson.convert(
                call("eventsBefore", "filter", filter, "cursor", cursor, "limit", limit),
                EventPage.class);
    }

    /** Open a typed event stream. Delta previews are disabled unless enabled in {@code options}. */
    public SessionEventStream streamEvents(EventStreamOptions options) {
        return streamEvents(EventFilter.all(), options);
    }

    /** Open a filtered typed event stream with per-connection delta options. */
    public SessionEventStream streamEvents(EventFilter filter, EventStreamOptions options) {
        return new SessionEventStream(this, filter, options);
    }

    /**
     * Subscribe to one typed event feed. A null cursor replays retained committed history; a saved
     * cursor resumes after it. Deltas are opt-in per subscription.
     */
    public SessionEventSubscription subscribeEvents(
            EventStreamOptions options, Consumer<SessionStreamEvent> events) {
        return subscribeEvents(EventFilter.all(), options, events);
    }

    /** Subscribe to a filtered typed event feed. */
    public SessionEventSubscription subscribeEvents(
            EventFilter filter, EventStreamOptions options, Consumer<SessionStreamEvent> events) {
        return runtime.subscribeEvents(this, filter, options, events);
    }

    /** Submit to the persisted primary Thread. */
    public DurableTurn submit(String requestId, Input input) {
        return mainThread().submit(requestId, input);
    }

    public DurableTurn submit(String requestId, String text) {
        return submit(requestId, Input.text(text));
    }

    /** Resolve a Turn in the persisted primary Thread. */
    public DurableTurn getTurn(String turnId) {
        return mainThread().getTurn(turnId);
    }

    /** List Turns admitted to the persisted primary Thread. */
    public TurnPage listTurns(String cursor, int limit) {
        return mainThread().listTurns(cursor, limit);
    }

    /** Read the context history of the persisted primary Thread. */
    public HistoryPage history(String cursor, int limit) {
        return mainThread().history(cursor, limit);
    }

    public CompletionStage<TurnView> call(String requestId, Input input, Duration timeout) {
        return mainThread().call(requestId, input, timeout);
    }
}
