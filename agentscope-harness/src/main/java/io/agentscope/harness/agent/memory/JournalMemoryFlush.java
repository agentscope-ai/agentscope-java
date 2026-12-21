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
package io.agentscope.harness.agent.memory;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.journal.InvocationRecorder;
import io.agentscope.core.journal.JournalEvent;
import io.agentscope.core.journal.ThreadJournal;
import io.agentscope.core.message.Msg;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.Model;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.context.ContextTokenEstimator;
import io.agentscope.harness.agent.filesystem.AtomicTextFile;
import io.agentscope.harness.agent.middleware.MemoryFlushMiddleware;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Journal consumer; only committed delivery advances the independent extraction position. */
final class JournalMemoryFlush {
    private static final Set<String> SOURCE_TYPES =
            Set.of("message/user", "message/assistant", "tool/result");
    private static final int MAX_SOURCES = 256;
    private static final int MAX_SOURCE_SCAN_EVENTS = 4096;

    // Extraction output is capped, so a dense page can truncate; halving the input budget makes
    // room without giving up the facts it already covers.
    private static final int SHRINK_ATTEMPTS = 3;
    private static final long MIN_BATCH_TOKENS = 512;
    private final WorkspaceManager workspace;
    private final MemoryFlushManager extractor;
    private final Model model;
    private final Duration timeout;

    JournalMemoryFlush(
            WorkspaceManager workspace,
            MemoryFlushManager extractor,
            Model model,
            Duration timeout) {
        this.workspace = workspace;
        this.extractor = extractor;
        this.model = model;
        this.timeout = timeout;
    }

    record Position(String anchor, long after, int offset) {
        Position {
            if (after < 0 || offset < 0)
                throw new IllegalArgumentException("Invalid memory position");
        }
    }

    private record Batch(Position next, String text) {}

    private record Extraction(Batch batch, String content) {}

    private record Cutoff(long through, String unrecordedKey) {}

    private record Delivery(Position next, String daily, String entry) {}

    // The top-level fields retain the old cursor format. Only an unfinished delivery adds data.
    private record PendingCursor(String anchor, long after, int offset, Delivery delivery) {
        PendingCursor(Position position, Delivery delivery) {
            this(position.anchor(), position.after(), position.offset(), delivery);
        }

        Position position() {
            return new Position(anchor, after, offset);
        }
    }

    private record FlushPlan(
            String identity,
            AtomicTextFile progress,
            String before,
            Position start,
            Delivery pending,
            Cutoff cutoff) {}

    private static final class FlushProgress {
        volatile Position start;
        volatile Position confirmed;
        volatile Long through;

        TimeoutException timeout(ThreadKey key) {
            Position last = confirmed;
            Position first = start;
            boolean advanced = last != null && !last.equals(first);
            return new TimeoutException(
                    ("Memory extraction timed out %s (thread=%s, startAfter=%d, startOffset=%d,"
                         + " after=%d, offset=%d, through=%s); increase flushTimeout or reduce"
                         + " admission budget")
                            .formatted(
                                    advanced ? "after partial progress" : "without progress",
                                    key.storagePath(),
                                    first == null ? 0 : first.after(),
                                    first == null ? 0 : first.offset(),
                                    last == null ? 0 : last.after(),
                                    last == null ? 0 : last.offset(),
                                    Objects.toString(through, "unknown")));
        }
    }

    /** Inputs shared by every retry of one page: only the budget changes when it shrinks. */
    private record BatchSpec(
            ThreadJournal journal,
            Position position,
            long through,
            String known,
            String recent,
            int output,
            Mono<Map<String, Object>> completed) {}

    Mono<Void> flush(RuntimeContext rc, ThreadKey key, ThreadJournal journal, boolean enabled) {
        return Mono.defer(
                () -> {
                    var state = new FlushProgress();
                    return Mono.fromCallable(() -> prepare(rc, key, journal, enabled, state))
                            .subscribeOn(Schedulers.boundedElastic())
                            .flatMap(
                                    plan -> {
                                        long through = plan.cutoff().through();
                                        state.through = through;
                                        Clock clock =
                                                Objects.requireNonNullElseGet(
                                                        rc.get(Clock.class),
                                                        Clock::systemDefaultZone);
                                        if (plan.cutoff().unrecordedKey() != null) {
                                            InvocationRecorder recorder =
                                                    InvocationRecorder.from(rc);
                                            recorder.append(
                                                    "memory/extraction",
                                                    Map.of(
                                                            "key",
                                                            plan.cutoff().unrecordedKey(),
                                                            "through",
                                                            through),
                                                    false);
                                            recorder.flushNow();
                                        }
                                        Instant now = clock.instant();
                                        String before = plan.before();
                                        Position position = plan.start();
                                        Delivery pending = plan.pending();
                                        if (pending != null) {
                                            append(
                                                    plan.progress(),
                                                    before,
                                                    workspace.atomicMemoryFile(rc, pending.daily()),
                                                    marker(plan.identity(), position),
                                                    pending);
                                            position = pending.next();
                                            before =
                                                    confirm(
                                                            plan.progress(),
                                                            before,
                                                            position,
                                                            state);
                                        }
                                        return consume(
                                                rc,
                                                journal,
                                                plan.progress(),
                                                before,
                                                position,
                                                through,
                                                plan.identity(),
                                                "memory/"
                                                        + LocalDate.ofInstant(now, clock.getZone())
                                                        + ".md",
                                                now,
                                                state);
                                    })
                            .timeout(timeout)
                            .onErrorMap(TimeoutException.class, error -> state.timeout(key));
                });
    }

    private FlushPlan prepare(
            RuntimeContext rc,
            ThreadKey key,
            ThreadJournal journal,
            boolean enabled,
            FlushProgress state) {
        String identity = hash(key.storagePath());
        AtomicTextFile progress =
                workspace.atomicMemoryFile(rc, "memory/.flush-state/" + identity + ".json");
        String before = progress.read();
        PendingCursor cursor =
                before == null
                        ? new PendingCursor("", 0, 0, null)
                        : JsonUtils.getJsonCodec().fromJson(before, PendingCursor.class);
        if (cursor == null) throw new IllegalStateException("Invalid memory progress: null");
        Position position = cursor.position();
        String anchor = validatePosition(journal, position, before != null);
        if (before == null) position = new Position(anchor, 0, 0);
        if (cursor.delivery() != null) validatePosition(journal, cursor.delivery().next(), true);
        state.start = position;
        state.confirmed = position;
        return new FlushPlan(
                identity,
                progress,
                before,
                position,
                cursor.delivery(),
                target(rc, journal, position, enabled));
    }

    private static String validatePosition(
            ThreadJournal journal, Position position, boolean saved) {
        String anchor =
                journal.readMetadataAfter(Math.max(0, position.after() - 1), 1).stream()
                        .findFirst()
                        .map(JournalEvent::eventId)
                        .orElse("");
        boolean anchorMismatch =
                saved
                        && (position.after() > 0 || !position.anchor().isEmpty())
                        && !anchor.equals(position.anchor());
        if (anchorMismatch || position.after() > journal.head().seq())
            throw new IllegalStateException("Memory progress does not match this Thread journal");
        return anchor;
    }

    private Cutoff target(
            RuntimeContext rc, ThreadJournal journal, Position position, boolean enabled) {
        long head = journal.head().seq();
        if (!Boolean.TRUE.equals(rc.get(MemoryFlushMiddleware.INLINE_CONTEXT_KEY)))
            return new Cutoff(
                    enabled ? prefixThrough(journal, position.after(), head) : position.after(),
                    null);
        if (InvocationRecorder.from(rc) == null)
            throw new IllegalStateException("Inline extraction requires a recorder");
        String key = invocationKey(rc);
        // Decisions belong to the unfinished invocation, not the old source backlog.
        for (JournalEvent event : journal.scanMetadata(replayFloor(journal, position), head)) {
            if (event.type().equals("memory/extraction") && key.equals(event.data().get("key")))
                return new Cutoff(((Number) event.data().get("through")).longValue(), null);
        }
        long through = enabled ? prefixThrough(journal, position.after(), head) : position.after();
        return new Cutoff(through, key);
    }

    private static long prefixThrough(ThreadJournal journal, long after, long head) {
        long limit = after + Math.min(head - after, MAX_SOURCE_SCAN_EVENTS);
        int messages = 0;
        for (JournalEvent event : journal.scanMetadata(after, limit)) {
            if (SOURCE_TYPES.contains(event.type()) && ++messages == MAX_SOURCES)
                return event.seq();
        }
        return limit;
    }

    private static long replayFloor(ThreadJournal journal, Position position) {
        return Math.max(position.after(), journal.recoveryPosition());
    }

    private Mono<Void> consume(
            RuntimeContext rc,
            ThreadJournal journal,
            AtomicTextFile progress,
            String before,
            Position position,
            long through,
            String identity,
            String daily,
            Instant now,
            FlushProgress state) {
        return Mono.defer(
                () -> {
                    if (position.after() >= through) return Mono.empty();
                    AtomicTextFile ledger = workspace.atomicMemoryFile(rc, daily);
                    String memory = workspace.atomicMemoryFile(rc, "MEMORY.md").read();
                    String entries = ledger.read();
                    String marker = marker(identity, position);
                    Position delivered = delivered(entries, marker);
                    int window = model.getContextWindowSize();
                    int output = window > 0 ? Math.min(1024, Math.max(1, window / 8)) : 1024;
                    // Match ContextModelCalls' default context policy, with an 8K input cap.
                    long limit =
                            window > 0
                                    ? Math.min(
                                            8192,
                                            window
                                                    - Math.min(4096, Math.max(1, window / 8))
                                                    - Math.max(1, window / 50))
                                    : 8192;
                    int contextChars = (int) Math.max(0, Math.min(4000, limit / 4));
                    BatchSpec spec =
                            new BatchSpec(
                                    journal,
                                    position,
                                    through,
                                    edges(memory, contextChars),
                                    tail(entries, contextChars),
                                    output,
                                    completedDecisions(journal, position));
                    Mono<Extraction> extraction =
                            delivered != null
                                    ? Mono.just(new Extraction(new Batch(delivered, ""), ""))
                                    : extractBatch(
                                            rc, spec, batch(spec, limit), limit, SHRINK_ATTEMPTS);
                    return extraction
                            .publishOn(Schedulers.boundedElastic())
                            .flatMap(
                                    result -> {
                                        Position landed = result.batch().next();
                                        String expected = before;
                                        if (!result.content().isBlank()) {
                                            Delivery delivery =
                                                    new Delivery(
                                                            landed,
                                                            daily,
                                                            entry(
                                                                    marker,
                                                                    landed,
                                                                    result.content(),
                                                                    now));
                                            expected =
                                                    JsonUtils.getJsonCodec()
                                                            .toJson(
                                                                    new PendingCursor(
                                                                            position, delivery));
                                            // Decide the outcome before publishing. A NO_REPLY can
                                            // win the same CAS without creating a ledger entry.
                                            update(progress, before, expected);
                                            append(progress, expected, ledger, marker, delivery);
                                        }
                                        String next = confirm(progress, expected, landed, state);
                                        return consume(
                                                rc, journal, progress, next, landed, through,
                                                identity, daily, now, state);
                                    });
                });
    }

    /** Admission decisions already recorded for this Thread; an inline replay consumes them. */
    private Mono<Map<String, Object>> completedDecisions(ThreadJournal journal, Position position) {
        return Mono.fromSupplier(
                        () -> {
                            Map<String, Object> decisions = new HashMap<>();
                            for (JournalEvent event :
                                    journal.scanMetadata(
                                            replayFloor(journal, position), journal.head().seq()))
                                if (event.type().equals("memory/admission"))
                                    decisions.put(
                                            (String) event.data().get("key"),
                                            event.data().get("decision"));
                            return decisions;
                        })
                .cache();
    }

    /**
     * Extracts one page. A page the model cannot finish within its output limit is retried with
     * half the input budget, so a dense Thread keeps advancing instead of pinning its position on
     * the same oversized page. A retry that would send the same messages is skipped.
     */
    private Mono<Extraction> extractBatch(
            RuntimeContext rc, BatchSpec spec, Batch batch, long limit, int shrinks) {
        if (batch.text().isBlank()) return Mono.just(new Extraction(batch, ""));
        return extractor
                .extract(
                        batch.text(),
                        spec.known(),
                        spec.recent(),
                        model.outputLimitOptions(spec.output()).build())
                .flatMap(
                        content ->
                                extractor
                                        .admit(
                                                rc,
                                                content,
                                                batch.text(),
                                                spec.known(),
                                                spec.recent(),
                                                input ->
                                                        assess(
                                                                rc,
                                                                spec.position(),
                                                                input,
                                                                spec.completed()))
                                        .map(admitted -> new Extraction(batch, admitted)))
                .onErrorResume(
                        MemoryFlushManager.TruncatedExtraction.class,
                        error -> shrink(rc, spec, limit, shrinks, batch, error));
    }

    private Mono<Extraction> shrink(
            RuntimeContext rc,
            BatchSpec spec,
            long limit,
            int shrinks,
            Batch rejected,
            Throwable error) {
        for (long smaller = limit / 2;
                shrinks > 0 && smaller >= MIN_BATCH_TOKENS;
                smaller /= 2, shrinks--) {
            Batch candidate;
            try {
                candidate = batch(spec, smaller);
            } catch (RuntimeException tooSmall) {
                return Mono.error(error);
            }
            if (candidate.text().length() < rejected.text().length()) {
                return extractBatch(rc, spec, candidate, smaller, shrinks - 1);
            }
        }
        return Mono.error(error);
    }

    private Mono<MemoryAdmission.Decision> assess(
            RuntimeContext rc,
            Position position,
            MemoryAdmission.Input input,
            Mono<Map<String, Object>> completed) {
        if (!Boolean.TRUE.equals(rc.get(MemoryFlushMiddleware.INLINE_CONTEXT_KEY)))
            return Mono.defer(() -> extractor.assess(input))
                    .subscribeOn(Schedulers.boundedElastic());
        String key = hash(invocationKey(rc) + position + JsonUtils.getJsonCodec().toJson(input));
        return completed
                .flatMap(
                        decisions -> {
                            Object recorded = decisions.get(key);
                            if (recorded != null)
                                return Mono.just(
                                        JsonUtils.getJsonCodec()
                                                .convertValue(
                                                        recorded, MemoryAdmission.Decision.class));
                            return extractor
                                    .assess(input)
                                    .publishOn(Schedulers.boundedElastic())
                                    .flatMap(
                                            decision -> {
                                                InvocationRecorder recorder =
                                                        InvocationRecorder.from(rc);
                                                recorder.append(
                                                        "memory/admission",
                                                        Map.of("key", key, "decision", decision),
                                                        false);
                                                return recorder.flush().thenReturn(decision);
                                            })
                                    .doOnNext(decision -> decisions.put(key, decision));
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    private static String invocationKey(RuntimeContext rc) {
        InvocationRecorder recorder = InvocationRecorder.from(rc);
        Clock clock = rc.get(Clock.class);
        return recorder.turnId() + ":" + (clock == null ? recorder.runId() : clock.instant());
    }

    private Batch batch(BatchSpec spec, long limit) {
        StringBuilder text = new StringBuilder();
        Position next = spec.position();
        for (JournalEvent event :
                spec.journal().scanMetadata(spec.position().after(), spec.through())) {
            String rendered = "";
            if (SOURCE_TYPES.contains(event.type())) {
                Msg message =
                        JsonUtils.getJsonCodec()
                                .convertValue(event.data().get("message"), Msg.class);
                rendered = extractor.serializeMessages(List.of(message));
            }
            int offset = event.seq() == spec.position().after() + 1 ? spec.position().offset() : 0;
            if (offset > rendered.length())
                throw new IllegalStateException("Memory source changed");
            String remaining = rendered.substring(offset);
            int count =
                    remaining.isEmpty()
                            ? 0
                            : prefix(
                                    text.toString(), remaining, spec.known(), spec.recent(), limit);
            if (count == 0 && !remaining.isEmpty()) {
                if (!text.isEmpty()) break;
                throw new IllegalStateException(
                        "Memory prompt leaves no room for a source character");
            }
            text.append(remaining, 0, count);
            if (count < remaining.length()) {
                next = new Position(next.anchor(), event.seq() - 1, offset + count);
                break;
            }
            if (!remaining.isEmpty()) text.append('\n');
            next = new Position(event.eventId(), event.seq(), 0);
        }
        return new Batch(next, text.toString());
    }

    /**
     * Longest prefix of {@code remaining} that still fits the budget. The estimate counts the whole
     * prompt, so a message that fits costs one estimate; only an oversized one pays for a binary
     * search over code-point boundaries.
     */
    private int prefix(String accepted, String remaining, String known, String recent, long limit) {
        if (fits(accepted + remaining, known, recent, limit)) return remaining.length();
        int low = 0, high = remaining.codePointCount(0, remaining.length());
        while (low < high) {
            int mid = low + (high - low + 1) / 2;
            int end = remaining.offsetByCodePoints(0, mid);
            if (fits(accepted + remaining.substring(0, end), known, recent, limit)) low = mid;
            else high = mid - 1;
        }
        return remaining.offsetByCodePoints(0, low);
    }

    private boolean fits(String text, String known, String recent, long limit) {
        var input =
                new ModelCallInput(
                        extractor.input(text + "\n", known, recent), List.of(), null, model);
        return ContextTokenEstimator.approximate().estimate(input).tokens() <= limit;
    }

    private static Position delivered(String entries, String marker) {
        if (entries == null) return null;
        int start = entries.indexOf(marker);
        if (start < 0) return null;
        int end = entries.indexOf(" -->", start);
        if (end < 0) throw new IllegalStateException("Incomplete memory delivery marker");
        return JsonUtils.getJsonCodec()
                .fromJson(entries.substring(start + marker.length(), end), Position.class);
    }

    private static String marker(String identity, Position position) {
        return "<!-- memory:" + hash(identity + position) + " next:";
    }

    private static String entry(String marker, Position next, String content, Instant now) {
        return "\n"
                + marker
                + JsonUtils.getJsonCodec().toJson(next)
                + " -->\n## Memory Flush — "
                + now
                + "\n"
                + content
                + "\n";
    }

    private static void append(
            AtomicTextFile progress,
            String claim,
            AtomicTextFile ledger,
            String marker,
            Delivery delivery) {
        for (int attempt = 0; attempt < 20; attempt++) {
            String before = ledger.read();
            Position delivered = delivered(before, marker);
            if (delivered != null) {
                if (!delivered.equals(delivery.next())) {
                    throw new IllegalStateException(
                            "Memory ledger disagrees with pending delivery");
                }
                return;
            }
            if (!Objects.equals(claim, progress.read())) throw concurrentExtraction();
            if (ledger.compareAndSet(before, Objects.toString(before, "") + delivery.entry()))
                return;
        }
        throw new IllegalStateException("Repeated memory ledger conflict");
    }

    private static String confirm(
            AtomicTextFile progress, String before, Position position, FlushProgress state) {
        String next = JsonUtils.getJsonCodec().toJson(position);
        update(progress, before, next);
        state.confirmed = position;
        return next;
    }

    private static void update(AtomicTextFile progress, String before, String updated) {
        if (!progress.compareAndSet(before, updated)) throw concurrentExtraction();
    }

    private static IllegalStateException concurrentExtraction() {
        return new IllegalStateException("Concurrent memory extraction; retry on the next trigger");
    }

    private static String tail(String value, int size) {
        if (value == null) return "";
        int start = Math.max(0, value.length() - size);
        // Never start inside a surrogate pair: a lone half encodes as a replacement character.
        if (start > 0 && Character.isLowSurrogate(value.charAt(start))) start++;
        return value.substring(start);
    }

    private static String edges(String value, int size) {
        if (value == null) return "";
        if (value.length() <= size) return value;
        int head = size / 2;
        if (head > 0 && Character.isHighSurrogate(value.charAt(head - 1))) head--;
        return value.substring(0, head) + "\n…\n" + tail(value, size / 2);
    }

    private static String hash(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
