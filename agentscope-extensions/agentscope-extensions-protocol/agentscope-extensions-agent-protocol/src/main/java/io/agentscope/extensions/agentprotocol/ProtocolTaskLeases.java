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
package io.agentscope.extensions.agentprotocol;

import java.util.List;

/**
 * Key construction and release helpers for the two kinds of run lease.
 *
 * <p>The registry is a flat key space, so a task lease and a session lease with the same id would
 * otherwise collide. The kind is prefixed together with the id length: the length is what makes the
 * encoding unambiguous, because ids are caller-supplied strings and may contain the separator.
 */
final class ProtocolTaskLeases {

    private ProtocolTaskLeases() {}

    /** Lease key for one task's execution ownership. */
    static String taskKey(String taskId) {
        return key("task", taskId);
    }

    /** Lease key for one session's writer slot. */
    static String sessionKey(String sessionId) {
        return key("session", sessionId);
    }

    private static String key(String kind, String id) {
        return kind + ":" + id.length() + ":" + id;
    }

    /** The leases one run holds; the session lease is absent when the session is the task id. */
    static List<ProtocolTaskLease> both(
            ProtocolTaskLease taskLease, ProtocolTaskLease sessionLease) {
        return sessionLease == null ? List.of(taskLease) : List.of(taskLease, sessionLease);
    }

    /** Releases both leases in the order that keeps a waiting submission from seeing a gap. */
    static void release(
            ProtocolTaskRunRegistry runRegistry,
            ProtocolTaskLease taskLease,
            ProtocolTaskLease sessionLease) {
        if (sessionLease != null) {
            runRegistry.release(sessionLease);
        }
        runRegistry.release(taskLease);
    }
}
