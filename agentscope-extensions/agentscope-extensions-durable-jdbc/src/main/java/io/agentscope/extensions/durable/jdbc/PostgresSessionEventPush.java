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

package io.agentscope.extensions.durable.jdbc;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.SessionCommittedLog.Published;
import io.agentscope.durable.SessionEventPush;
import io.agentscope.durable.store.ObjectStore;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.postgresql.PGConnection;

final class PostgresSessionEventPush implements SessionEventPush, AutoCloseable {
    private static final int MAX_PAYLOAD = 7_900;
    private static final int NONCE_BYTES = 12;
    private static final int HEADER_BYTES = 24;
    private static final int CHUNK_BYTES = (MAX_PAYLOAD / 4) * 3 - NONCE_BYTES - 16 - HEADER_BYTES;
    private static final int MAX_NOTICE_BYTES = 256 * 1024;
    private static final int MAX_FRAGMENTS = (MAX_NOTICE_BYTES + CHUNK_BYTES - 1) / CHUNK_BYTES;
    private static final Update REPAIR = new Update(null, null, null, 0, true);
    private static final System.Logger LOG =
            System.getLogger(PostgresSessionEventPush.class.getName());

    record Notice(SessionKey session, Update update) {}

    private final DataSource listeners;
    private final String channel;
    private final SecretKeySpec secret;
    private final SecureRandom random = new SecureRandom();
    private final ConcurrentHashMap<SessionKey, CopyOnWriteArrayList<Consumer<Update>>>
            subscribers = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private Thread thread;

    PostgresSessionEventPush(DataSource listeners, byte[] key) {
        this.listeners = Objects.requireNonNull(listeners);
        if (key.length != 32) throw new IllegalArgumentException("Use a 32-byte Session push key");
        this.secret = new SecretKeySpec(key, "AES");
        // LISTEN is database-wide, not schema-scoped. Each deployment has its own shared key.
        this.channel = "agentscope_events_" + ObjectStore.digest(key).substring(0, 36);
    }

    void publish(Connection connection, SessionKey session, List<Published> events)
            throws SQLException {
        if (events.isEmpty()) return;
        var frames = new ArrayList<String>();
        for (var value : events) {
            var event = value.event();
            frames.addAll(
                    encode(
                            new Notice(
                                    session,
                                    new Update(event, value.threadEvent(), null, 0, false))));
        }
        var last = events.get(events.size() - 1).event();
        var watermark =
                encode(
                        new Notice(
                                session,
                                new Update(
                                        null,
                                        null,
                                        last.cursor(),
                                        Long.parseLong(last.sequence()),
                                        false)));
        // Even an oversized cursor still gets a repair signal.
        frames.addAll(watermark.isEmpty() ? encode(new Notice(session, REPAIR)) : watermark);
        var array = connection.createArrayOf("text", frames.toArray(String[]::new));
        try (var statement =
                connection.prepareStatement(
                        "SELECT pg_notify(?, payload) FROM unnest(?::text[]) WITH ORDINALITY AS"
                                + " frame(payload, position) ORDER BY position")) {
            statement.setString(1, channel);
            statement.setArray(2, array);
            statement.execute();
        } finally {
            array.free();
        }
    }

    @Override
    public synchronized AutoCloseable subscribe(SessionKey session, Consumer<Update> receiver) {
        if (closed.get()) throw new IllegalStateException("PostgreSQL Session push is closed");
        subscribers.compute(
                session,
                (key, current) -> {
                    var callbacks =
                            current == null
                                    ? new CopyOnWriteArrayList<Consumer<Update>>()
                                    : current;
                    callbacks.add(receiver);
                    return callbacks;
                });
        if (thread == null) {
            thread = new Thread(this::listen, "durable-postgres-session-events");
            thread.setDaemon(true);
            thread.start();
        }
        return () ->
                subscribers.computeIfPresent(
                        session,
                        (key, current) -> {
                            current.remove(receiver);
                            return current.isEmpty() ? null : current;
                        });
    }

    private void listen() {
        while (!closed.get()) {
            try (var connection = listeners.getConnection()) {
                connection.setAutoCommit(true);
                var pg = connection.unwrap(PGConnection.class);
                try (var statement = connection.createStatement()) {
                    statement.execute("LISTEN " + channel);
                }
                // Now that LISTEN is active, repair before using notifications received during it.
                subscribers.forEach((key, callbacks) -> deliver(callbacks, REPAIR));
                var assembler = new Assembler();
                long healthAt = System.nanoTime() + 5_000_000_000L;
                while (!closed.get()) {
                    var notifications = pg.getNotifications(1_000);
                    if (notifications != null) {
                        for (var notification : notifications) {
                            if (channel.equals(notification.getName()))
                                receive(assembler, notification.getParameter());
                        }
                    }
                    if (System.nanoTime() >= healthAt) {
                        // One transport liveness check per node. It does not read Session rows.
                        if (!connection.isValid(3))
                            throw new SQLException("Session push connection lost");
                        healthAt = System.nanoTime() + 5_000_000_000L;
                    }
                }
                try (var statement = connection.createStatement()) {
                    statement.execute("UNLISTEN " + channel);
                }
            } catch (SQLException | RuntimeException failure) {
                if (closed.get()) break;
                LOG.log(
                        System.Logger.Level.WARNING,
                        "PostgreSQL Session listener will reconnect",
                        failure);
                try {
                    Thread.sleep(250);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private void receive(Assembler assembler, String message) {
        Notice notice;
        try {
            notice = assembler.append(decode(message));
        } catch (IllegalArgumentException | GeneralSecurityException ignored) {
            // Database notifications are visible to other DB roles; authenticate before routing.
            return;
        }
        if (notice == null) return;
        var callbacks = subscribers.get(notice.session());
        if (callbacks != null) deliver(callbacks, notice.update());
    }

    private static void deliver(List<Consumer<Update>> callbacks, Update update) {
        for (var callback : callbacks) {
            try {
                callback.accept(update);
            } catch (RuntimeException failed) {
                LOG.log(System.Logger.Level.WARNING, "Session push consumer failed", failed);
            }
        }
    }

    private List<String> encode(Notice notice) {
        byte[] bytes = DurableJson.value(notice).toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_NOTICE_BYTES) return List.of();
        UUID id = UUID.randomUUID();
        int count = (bytes.length + CHUNK_BYTES - 1) / CHUNK_BYTES;
        var frames = new ArrayList<String>(count);
        for (int part = 0; part < count; part++) {
            int offset = part * CHUNK_BYTES;
            int size = Math.min(CHUNK_BYTES, bytes.length - offset);
            var content = ByteBuffer.allocate(HEADER_BYTES + size);
            content.putLong(id.getMostSignificantBits())
                    .putLong(id.getLeastSignificantBits())
                    .putInt(part)
                    .putInt(count)
                    .put(bytes, offset, size);
            try {
                byte[] nonce = new byte[NONCE_BYTES];
                random.nextBytes(nonce);
                byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, nonce).doFinal(content.array());
                frames.add(
                        Base64.getEncoder()
                                .encodeToString(
                                        ByteBuffer.allocate(nonce.length + encrypted.length)
                                                .put(nonce)
                                                .put(encrypted)
                                                .array()));
            } catch (GeneralSecurityException failure) {
                throw new IllegalStateException("Cannot seal Session push frame", failure);
            }
        }
        return frames;
    }

    private ByteBuffer decode(String message) throws GeneralSecurityException {
        var raw = ByteBuffer.wrap(Base64.getDecoder().decode(message));
        if (raw.remaining() < NONCE_BYTES + 16 + HEADER_BYTES)
            throw new IllegalArgumentException("Invalid Session push frame");
        var nonce = new byte[NONCE_BYTES];
        raw.get(nonce);
        return ByteBuffer.wrap(
                cipher(Cipher.DECRYPT_MODE, nonce)
                        .doFinal(raw.array(), raw.position(), raw.remaining()));
    }

    /** Frame groups are contiguous on one PostgreSQL listener. Keep at most one partial group. */
    private static final class Assembler {
        private UUID id;
        private int next;
        private int count;
        private ByteArrayOutputStream message;

        Notice append(ByteBuffer frame) {
            var current = new UUID(frame.getLong(), frame.getLong());
            int index = frame.getInt();
            int parts = frame.getInt();
            if (index == 0 && parts > 0 && parts <= MAX_FRAGMENTS) {
                id = current;
                next = 0;
                count = parts;
                message = new ByteArrayOutputStream();
            }
            if (!current.equals(id) || index != next || parts != count) {
                id = null;
                message = null;
                return null;
            }
            message.write(frame.array(), frame.position(), frame.remaining());
            if (++next < count) return null;
            var value = message.toString(StandardCharsets.UTF_8);
            id = null;
            message = null;
            return DurableJson.convert(DurableJson.parse(value), Notice.class);
        }
    }

    private Cipher cipher(int mode, byte[] nonce) throws GeneralSecurityException {
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, secret, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(channel.getBytes(StandardCharsets.US_ASCII));
        return cipher;
    }

    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) return;
        subscribers.clear();
        if (thread != null) thread.interrupt();
    }
}
