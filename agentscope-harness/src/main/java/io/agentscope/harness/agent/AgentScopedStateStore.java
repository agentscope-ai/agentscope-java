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
package io.agentscope.harness.agent;

import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.NamedSessionStore;
import io.agentscope.core.state.State;
import io.agentscope.core.state.VersionedState;
import io.agentscope.core.util.JsonUtils;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Adapts the store's user/session buckets to agent/user/session buckets for remote workspaces. */
final class AgentScopedStateStore implements AgentStateStore {

    private final AgentStateStore delegate;
    private final String agentId;

    private record ListHeader(String sessionId) implements State {}

    private record Entry(String sessionId, List<String> items) implements State {
        static Entry single(String id, State value) {
            return new Entry(id, List.of(JsonUtils.getJsonCodec().toJson(value)));
        }

        <T extends State> T value(Class<T> type) {
            return JsonUtils.getJsonCodec().fromJson(items.get(0), type);
        }
    }

    private AgentScopedStateStore(AgentStateStore delegate, String agentId) {
        this.delegate = delegate;
        this.agentId = agentId;
    }

    static AgentStateStore scope(AgentStateStore store, String agentId) {
        if (store instanceof AgentScopedStateStore scoped) {
            // A copied builder may change agent IDs. Rebind to the raw store, not a nested scope.
            return scoped.agentId.equals(agentId)
                    ? scoped
                    : new AgentScopedStateStore(scoped.delegate, agentId);
        }
        return new AgentScopedStateStore(store, agentId);
    }

    private String userBucket(String userId) {
        String user = userId == null || userId.isBlank() || "__anon__".equals(userId) ? "" : userId;
        return "ra1-" + encode(Arrays.copyOf(digest(agentId + "\n" + user), 16));
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private record Slot(String user, String session, boolean bounded) {
        String key(String key, boolean list) {
            if (!bounded) {
                return key;
            }
            if (key == null || key.isBlank()) {
                throw new IllegalArgumentException("State key must not be blank");
            }
            return (list ? "l-" : "s-") + encode(digest(key));
        }
    }

    private Slot slot(String user, String session) {
        String bucket = userBucket(user);
        if (!delegate.requiresBoundedSessionId(bucket, session)) {
            return new Slot(bucket, session, false);
        }
        if (!(delegate instanceof NamedSessionStore)) {
            throw new IllegalArgumentException(
                    "Session ID exceeds the store limit; "
                            + "this store does not support named session records");
        }
        // This bucket contains the business records themselves, never a detached dictionary.
        return new Slot(bucket + "-long", encode(digest(session)), true);
    }

    @Override
    public boolean supportsVersioning() {
        return delegate.supportsVersioning();
    }

    @Override
    public void save(String userId, String sessionId, String key, State value) {
        Slot s = slot(userId, sessionId);
        delegate.save(
                s.user,
                s.session,
                s.key(key, false),
                s.bounded ? Entry.single(sessionId, value) : value);
    }

    @Override
    public void save(String userId, String sessionId, String key, List<? extends State> values) {
        Slot s = slot(userId, sessionId);
        if (s.bounded && delegate instanceof NamedSessionStore.WithListHeader) {
            var rows = new ArrayList<State>(values.size() + 1);
            rows.add(new ListHeader(sessionId));
            rows.addAll(values);
            delegate.save(s.user, s.session, s.key(key, true), rows);
        } else if (s.bounded) {
            delegate.save(
                    s.user,
                    s.session,
                    s.key(key, true),
                    new Entry(
                            sessionId,
                            values.stream().map(JsonUtils.getJsonCodec()::toJson).toList()));
        } else {
            delegate.save(s.user, s.session, key, values);
        }
    }

    @Override
    public long saveIfVersion(
            String userId, String sessionId, String key, State value, long expectedVersion) {
        Slot s = slot(userId, sessionId);
        return delegate.saveIfVersion(
                s.user,
                s.session,
                s.key(key, false),
                s.bounded ? Entry.single(sessionId, value) : value,
                expectedVersion);
    }

    @Override
    public <T extends State> Optional<T> get(
            String userId, String sessionId, String key, Class<T> type) {
        Slot s = slot(userId, sessionId);
        return s.bounded
                ? delegate.get(s.user, s.session, s.key(key, false), Entry.class)
                        .map(entry -> entry.value(type))
                : delegate.get(s.user, s.session, key, type);
    }

    @Override
    public <T extends State> VersionedState<T> getVersioned(
            String userId, String sessionId, String key, Class<T> type) {
        Slot s = slot(userId, sessionId);
        if (!s.bounded) {
            return delegate.getVersioned(s.user, s.session, key, type);
        }
        var result = delegate.getVersioned(s.user, s.session, s.key(key, false), Entry.class);
        return new VersionedState<>(
                result.isPresent() ? result.value().value(type) : null, result.version());
    }

    @Override
    public <T extends State> List<T> getList(
            String userId, String sessionId, String key, Class<T> itemType) {
        Slot s = slot(userId, sessionId);
        if (!s.bounded) {
            return delegate.getList(s.user, s.session, key, itemType);
        }
        if (delegate instanceof NamedSessionStore.WithListHeader lists) {
            return lists.getList(s.user, s.session, s.key(key, true), itemType, true);
        }
        return delegate.get(s.user, s.session, s.key(key, true), Entry.class).stream()
                .flatMap(entry -> entry.items.stream())
                .map(item -> JsonUtils.getJsonCodec().fromJson(item, itemType))
                .toList();
    }

    @Override
    public boolean exists(String userId, String sessionId) {
        Slot s = slot(userId, sessionId);
        return s.bounded
                ? ((NamedSessionStore) delegate).hasNamedState(s.user, s.session)
                : delegate.exists(s.user, s.session);
    }

    @Override
    public void delete(String userId, String sessionId) {
        Slot s = slot(userId, sessionId);
        delegate.delete(s.user, s.session);
    }

    @Override
    public void delete(String userId, String sessionId, String key) {
        Slot s = slot(userId, sessionId);
        if (s.bounded) {
            ((NamedSessionStore) delegate)
                    .deleteStatePair(s.user, s.session, s.key(key, false), s.key(key, true));
        } else {
            delegate.delete(s.user, s.session, key);
        }
    }

    @Override
    public Set<String> listSessionIds(String userId) {
        String bucket = userBucket(userId);
        Set<String> sessions = delegate.listSessionIds(bucket);
        if (delegate instanceof NamedSessionStore named) {
            sessions = new HashSet<>(sessions);
            sessions.addAll(named.listSessionNames(bucket + "-long"));
        }
        return sessions;
    }

    @Override
    public void close() {
        delegate.close();
    }
}
