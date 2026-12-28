/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.agentscope.core.a2a.server.executor.runner;

import io.agentscope.core.agent.RuntimeContext;

/**
 * The options for each agent requests, such as `taskId`, `sessionId` or `userId` of requests.
 */
public class AgentRequestOptions {

    /**
     * Task id, most likely a UUID.
     */
    private String taskId;

    /**
     * Session identifier passed to the runner. A non-blank legacy message metadata {@code sessionId}
     * takes precedence; otherwise the SDK-resolved A2A {@code contextId} is used. Null or empty means
     * that no session identifier was available.
     */
    private String sessionId;

    /**
     * User id, if null or empty string means not found user id from request.
     */
    private String userId;

    public String getTaskId() {
        return taskId;
    }

    public void setTaskId(String taskId) {
        this.taskId = taskId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    /**
     * Builds the per-call {@link RuntimeContext} from the request options. Blank ids mean "not
     * found" and are left unset, so an anonymous call keeps the null session fields the agent sees
     * without a context.
     */
    RuntimeContext toRuntimeContext() {
        RuntimeContext.Builder builder = RuntimeContext.builder();
        String userId = getUserId();
        String sessionId = getSessionId();
        if (null != userId && !userId.isBlank()) {
            builder.userId(userId);
        }
        if (null != sessionId && !sessionId.isBlank()) {
            builder.sessionId(sessionId);
        }
        return builder.build();
    }
}
