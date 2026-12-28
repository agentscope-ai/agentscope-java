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
package io.agentscope.examples.personal;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.SessionKey;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Single writer under the host lock. Retrying a tick submits the same Durable request ID. */
final class LocalTriggers implements AutoCloseable {
    record Rule(
            String id,
            String sessionId,
            String prompt,
            long at,
            long everyMs,
            String event,
            String file) {}

    record Entry(Rule rule, long next, String fingerprint, String lastTurn, String error) {}

    record Request(String action, Rule rule, String id, String event, String eventId) {}

    private static final Logger LOG = LoggerFactory.getLogger(LocalTriggers.class);
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor();
    private final DurableRuntime runtime;
    private final PersonalWorkspace workspace;
    private final Path path;

    LocalTriggers(Path home, DurableRuntime runtime, PersonalWorkspace workspace)
            throws IOException {
        this.runtime = runtime;
        this.workspace = workspace;
        path = home.resolve("triggers.json");
        if (Files.exists(path))
            for (var entry :
                    DurableJson.convert(DurableJson.parse(Files.readString(path)), Entry[].class))
                entries.put(entry.rule.id, entry);
        clock.scheduleWithFixedDelay(this::tick, 500, 1000, TimeUnit.MILLISECONDS);
    }

    private SessionKey key(Rule rule) {
        return new SessionKey("personal", rule.sessionId);
    }

    private String fingerprint(String file) {
        return file == null ? "" : workspace.fingerprint(file);
    }

    synchronized Object handle(Request req) throws IOException {
        switch (req.action()) {
            case "list":
                return List.copyOf(entries.values());
            case "remove":
                {
                    var entry = entries.get(req.id);
                    if (entry == null) throw new IllegalArgumentException("Unknown trigger");
                    save(req.id, null);
                    return Map.of("removed", req.id);
                }
            case "add":
                {
                    var rule = Objects.requireNonNull(req.rule);
                    if (rule.id == null
                            || !rule.id.matches("[a-zA-Z0-9_-]{1,80}")
                            || rule.prompt == null
                            || rule.prompt.isBlank()
                            || rule.everyMs != 0 && rule.everyMs < 1000
                            || (rule.at > 0 ? 1 : 0)
                                            + (rule.event != null ? 1 : 0)
                                            + (rule.file != null ? 1 : 0)
                                    != 1
                            || rule.at <= 0 && rule.everyMs != 0
                            || rule.event != null && rule.event.isBlank())
                        throw new IllegalArgumentException(
                                "Choose one timer, file or event. Minimum interval is 1s");
                    var old = entries.get(rule.id);
                    if (old != null) {
                        if (old.rule.equals(rule)) return old;
                        throw new IllegalArgumentException("Trigger ID already used");
                    }
                    runtime.getSession(key(rule)).view();
                    var entry = new Entry(rule, rule.at, fingerprint(rule.file), null, null);
                    save(rule.id, entry);
                    return entry;
                }
            case "emit":
                {
                    if (req.event == null || req.eventId == null || req.eventId.isBlank())
                        throw new IllegalArgumentException(
                                "Supply an event name and a stable event ID");
                    var receipts = new LinkedHashMap<String, String>();
                    for (var entry : List.copyOf(entries.values()))
                        if (req.event.equals(entry.rule.event)) {
                            var turn = submit(entry, "signal:" + req.eventId);
                            save(entry.rule.id, new Entry(entry.rule, 0, "", turn, null));
                            receipts.put(entry.rule.id, turn);
                        }
                    return receipts;
                }
            default:
                throw new IllegalArgumentException("Unknown trigger operation");
        }
    }

    private String submit(Entry entry, String occurrence) {
        var rule = entry.rule;
        String request = "personal-" + DurableJson.hash(List.of(rule, occurrence));
        return runtime.getSession(key(rule)).submit(request, rule.prompt).turnId();
    }

    private synchronized void tick() {
        long now = System.currentTimeMillis();
        for (var entry : List.copyOf(entries.values())) {
            var rule = entry.rule;
            if (rule.file == null && (entry.next <= 0 || entry.next > now)) continue;
            try {
                String fingerprint = fingerprint(rule.file);
                if (rule.file != null && entry.fingerprint.equals(fingerprint)) continue;
                String turn =
                        submit(
                                entry,
                                rule.file == null
                                        ? "time:" + entry.next
                                        : "change:"
                                                + entry.fingerprint
                                                + ":"
                                                + entry.lastTurn
                                                + ":"
                                                + fingerprint);
                long next =
                        rule.everyMs == 0
                                ? 0
                                : entry.next
                                        + ((now - entry.next) / rule.everyMs + 1) * rule.everyMs;
                save(rule.id, new Entry(rule, next, fingerprint, turn, null));
            } catch (Exception error) {
                if (entry.error == null) {
                    LOG.warn(
                            "Trigger {} paused until its input and session become available",
                            rule.id);
                    try {
                        save(
                                rule.id,
                                new Entry(
                                        rule,
                                        entry.next,
                                        entry.fingerprint,
                                        entry.lastTurn,
                                        "Check the watched file and session"));
                    } catch (IOException e) {
                        LOG.error("Unable to save trigger status", e);
                    }
                }
            }
        }
    }

    private void save(String id, Entry entry) throws IOException {
        var next = new LinkedHashMap<>(entries);
        if (entry == null) next.remove(id);
        else next.put(id, entry);
        Path tmp = Files.createTempFile(path.getParent(), "rules-", ".tmp");
        try {
            Files.writeString(tmp, DurableJson.value(next.values()).toString());
            Files.move(
                    tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            entries.clear();
            entries.putAll(next);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Override
    public void close() {
        clock.shutdownNow();
    }
}
