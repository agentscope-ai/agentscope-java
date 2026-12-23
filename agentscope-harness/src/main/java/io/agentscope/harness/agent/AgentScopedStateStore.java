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
import io.agentscope.core.state.State;
import io.agentscope.core.state.VersionedState;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Adapts the store's user/session buckets to agent/user/session buckets for remote workspaces. */
final class AgentScopedStateStore implements AgentStateStore {

    private static final String LONG_SESSION_PREFIX = "ra1s-";
    private static final String SESSION_ID_ENTRY = "__remote_workspace_session_id";
    // 255-character SQL slot minus the 26-character user bucket and separator.
    private static final int DIRECT_SESSION_LIMIT = 228;

    private final AgentStateStore delegate;
    private final String agentId;

    private record SessionIdentity(String sessionId) implements State {}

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
        String user = userId == null || userId.isBlank() ? "" : userId;
        return "ra1-" + encode(Arrays.copyOf(digest(agentId + "\n" + user), 16));
    }

    private static String sessionSlot(String sessionId) {
        return sessionId != null
                        && (sessionId.length() > DIRECT_SESSION_LIMIT
                                || sessionId.startsWith(LONG_SESSION_PREFIX))
                ? LONG_SESSION_PREFIX + encode(digest(sessionId))
                : sessionId;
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

    private String writableSessionSlot(String userBucket, String sessionId) {
        String slot = sessionSlot(sessionId);
        if (slot != null
                && slot.startsWith(LONG_SESSION_PREFIX)
                && delegate.get(userBucket, slot, SESSION_ID_ENTRY, SessionIdentity.class)
                        .isEmpty()) {
            // Record the identity in the same physical session, independently of which Thread
            // writes first. Session deletion removes both the state and this entry.
            delegate.save(userBucket, slot, SESSION_ID_ENTRY, new SessionIdentity(sessionId));
        }
        return slot;
    }

    @Override
    public boolean supportsVersioning() {
        return delegate.supportsVersioning();
    }

    @Override
    public void save(String userId, String sessionId, String key, State value) {
        String bucket = userBucket(userId);
        delegate.save(bucket, writableSessionSlot(bucket, sessionId), key, value);
    }

    @Override
    public void save(String userId, String sessionId, String key, List<? extends State> values) {
        String bucket = userBucket(userId);
        delegate.save(bucket, writableSessionSlot(bucket, sessionId), key, values);
    }

    @Override
    public long saveIfVersion(
            String userId, String sessionId, String key, State value, long expectedVersion) {
        String bucket = userBucket(userId);
        return delegate.saveIfVersion(
                bucket, writableSessionSlot(bucket, sessionId), key, value, expectedVersion);
    }

    @Override
    public <T extends State> Optional<T> get(
            String userId, String sessionId, String key, Class<T> type) {
        return delegate.get(userBucket(userId), sessionSlot(sessionId), key, type);
    }

    @Override
    public <T extends State> VersionedState<T> getVersioned(
            String userId, String sessionId, String key, Class<T> type) {
        return delegate.getVersioned(userBucket(userId), sessionSlot(sessionId), key, type);
    }

    @Override
    public <T extends State> List<T> getList(
            String userId, String sessionId, String key, Class<T> itemType) {
        return delegate.getList(userBucket(userId), sessionSlot(sessionId), key, itemType);
    }

    @Override
    public boolean exists(String userId, String sessionId) {
        return delegate.exists(userBucket(userId), sessionSlot(sessionId));
    }

    @Override
    public void delete(String userId, String sessionId) {
        delegate.delete(userBucket(userId), sessionSlot(sessionId));
    }

    @Override
    public void delete(String userId, String sessionId, String key) {
        delegate.delete(userBucket(userId), sessionSlot(sessionId), key);
    }

    @Override
    public Set<String> listSessionIds(String userId) {
        String bucket = userBucket(userId);
        Set<String> sessions = new HashSet<>();
        for (String slot : delegate.listSessionIds(bucket)) {
            if (!slot.startsWith(LONG_SESSION_PREFIX)) {
                sessions.add(slot);
                continue;
            }
            delegate.get(bucket, slot, SESSION_ID_ENTRY, SessionIdentity.class)
                    .map(SessionIdentity::sessionId)
                    .filter(id -> slot.equals(sessionSlot(id)))
                    .ifPresent(sessions::add);
        }
        return sessions;
    }

    @Override
    public void close() {
        delegate.close();
    }
}
