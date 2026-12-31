/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * You may not use this file except in compliance with the License.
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
package io.agentscope.spring.boot.chat.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for the Chat Completions Web Starter.
 *
 * <p>Example configuration:
 *
 * <pre>{@code
 * agentscope:
 *   chat-completions:
 *     enabled: true
 *     base-path: /v1/chat/completions
 *     models-path: /v1/models
 *     models:  # Optional; defaults to the ReActAgent's model name
 *       - qwen-max
 *     allow-remote-image-urls: false  # Enable only when SSRF risk is mitigated
 *     session-manager:
 *       type: in-memory  # Options: in-memory, redis, mysql (future)
 * }</pre>
 */
@ConfigurationProperties(prefix = "agentscope.chat-completions")
public class ChatCompletionsProperties {

    /** Whether the chat completions HTTP API is enabled. */
    private boolean enabled = true;

    /** Base path for the chat completions endpoint. */
    private String basePath = "/v1/chat/completions";

    /** Path for the model discovery endpoint. */
    private String modelsPath = "/v1/models";

    /**
     * Explicit list of model IDs exposed by {@code GET /v1/models}.
     *
     * <p>When not configured ({@code null}), the endpoint falls back to the model name of the
     * {@code ReActAgent}. Blank entries are ignored and duplicates are removed while preserving
     * order.
     */
    private List<String> models;

    /**
     * Whether to allow remote HTTP(S) image URLs in message content.
     *
     * <p>When false (default), only inline base64 data URLs are accepted to prevent server-side
     * request forgery (SSRF) attacks. Enable this only when:
     *
     * <ul>
     *   <li>The endpoint is not exposed to untrusted clients, or
     *   <li>Outbound network access is restricted by infrastructure controls (firewall, egress
     *       proxy)
     * </ul>
     */
    private boolean allowRemoteImageUrls = false;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getBasePath() {
        return basePath;
    }

    public void setBasePath(String basePath) {
        this.basePath = basePath;
    }

    public String getModelsPath() {
        return modelsPath;
    }

    public void setModelsPath(String modelsPath) {
        this.modelsPath = modelsPath;
    }

    public List<String> getModels() {
        return models;
    }

    public void setModels(List<String> models) {
        this.models = models;
    }

    public boolean isAllowRemoteImageUrls() {
        return allowRemoteImageUrls;
    }

    public void setAllowRemoteImageUrls(boolean allowRemoteImageUrls) {
        this.allowRemoteImageUrls = allowRemoteImageUrls;
    }
}
