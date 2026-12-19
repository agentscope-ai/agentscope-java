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
package io.agentscope.extensions.sandbox.floo;

import io.agentscope.harness.agent.sandbox.SandboxClient;
import io.agentscope.harness.agent.sandbox.SandboxClientOptions;
import okhttp3.OkHttpClient;

/**
 * Options for {@link FlooSandboxClient}.
 *
 * <p>The API key defaults to the {@code FLOO_KEY} environment variable (falling back to {@code
 * FLOO_API_KEY}, the name the Floo sandbox SDK itself reads) and is sent as {@code Authorization:
 * Bearer <key>} to the Floo API.
 */
public class FlooSandboxClientOptions extends SandboxClientOptions {

    private OkHttpClient httpClient;
    private String apiKey = defaultApiKey();
    private String apiBaseUrl = "https://api.getfloo.com";
    private String image;
    private String workspaceRoot = FlooSandboxState.DEFAULT_WORKSPACE_ROOT;
    private int connectTimeoutSeconds = 30;
    private int readTimeoutSeconds = 120;
    private int maxRetries = 3;

    private static String defaultApiKey() {
        String key = System.getenv("FLOO_KEY");
        return key != null ? key : System.getenv("FLOO_API_KEY");
    }

    @Override
    public String getType() {
        return "floo";
    }

    @Override
    public SandboxClient<? extends SandboxClientOptions> createClient() {
        return new FlooSandboxClient(this, null);
    }

    public OkHttpClient getHttpClient() {
        return httpClient;
    }

    public void setHttpClient(OkHttpClient httpClient) {
        this.httpClient = httpClient;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getApiBaseUrl() {
        return apiBaseUrl;
    }

    public void setApiBaseUrl(String apiBaseUrl) {
        this.apiBaseUrl = apiBaseUrl;
    }

    public String getImage() {
        return image;
    }

    public void setImage(String image) {
        this.image = image;
    }

    public String getWorkspaceRoot() {
        return workspaceRoot;
    }

    public void setWorkspaceRoot(String workspaceRoot) {
        this.workspaceRoot =
                workspaceRoot != null ? workspaceRoot : FlooSandboxState.DEFAULT_WORKSPACE_ROOT;
    }

    public int getConnectTimeoutSeconds() {
        return connectTimeoutSeconds;
    }

    public void setConnectTimeoutSeconds(int connectTimeoutSeconds) {
        this.connectTimeoutSeconds = connectTimeoutSeconds;
    }

    public int getReadTimeoutSeconds() {
        return readTimeoutSeconds;
    }

    public void setReadTimeoutSeconds(int readTimeoutSeconds) {
        this.readTimeoutSeconds = readTimeoutSeconds;
    }

    public int getMaxRetries() {
        return maxRetries;
    }

    public void setMaxRetries(int maxRetries) {
        this.maxRetries = maxRetries;
    }
}
