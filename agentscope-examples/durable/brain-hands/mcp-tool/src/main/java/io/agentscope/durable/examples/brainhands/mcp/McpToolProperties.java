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
package io.agentscope.durable.examples.brainhands.mcp;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Shared connection and session configuration for the MCP tool applications. */
@ConfigurationProperties("durable.mcp-tool")
public class McpToolProperties {
    private String endpoint = "localhost:8081";
    private String serverUrl = "http://127.0.0.1:8765/mcp";
    private Path dataDirectory;
    private String namespace = "demo";
    private String sessionId = "conversation";
    private String requestId = "request-1";
    private Duration receiveWait = Duration.ofSeconds(8);
    private Duration timeout = Duration.ofSeconds(15);

    public void validate() {
        if (timeout == null
                || receiveWait == null
                || receiveWait.toMillis() < 1
                || timeout.toMillis() < 1
                || endpoint == null
                || endpoint.isBlank()
                || namespace == null
                || namespace.isBlank()
                || sessionId == null
                || sessionId.isBlank()
                || requestId == null
                || requestId.isBlank())
            throw new IllegalArgumentException(
                    "Complete RocketMQ and session configuration is required");
    }

    /** RocketMQ 5 gRPC proxy endpoint. */
    public String getEndpoint() {
        return endpoint;
    }

    public void setEndpoint(String endpoint) {
        this.endpoint = endpoint;
    }

    /** Streamable HTTP endpoint used by Hands. */
    public String getServerUrl() {
        return serverUrl;
    }

    public void setServerUrl(String serverUrl) {
        this.serverUrl = serverUrl;
    }

    public Path getDataDirectory() {
        return dataDirectory;
    }

    public void setDataDirectory(Path dataDirectory) {
        this.dataDirectory = dataDirectory;
    }

    public String getNamespace() {
        return namespace;
    }

    public void setNamespace(String namespace) {
        this.namespace = namespace;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public Duration getReceiveWait() {
        return receiveWait;
    }

    public void setReceiveWait(Duration receiveWait) {
        this.receiveWait = receiveWait;
    }

    public Duration getTimeout() {
        return timeout;
    }

    public void setTimeout(Duration timeout) {
        this.timeout = timeout;
    }
}
