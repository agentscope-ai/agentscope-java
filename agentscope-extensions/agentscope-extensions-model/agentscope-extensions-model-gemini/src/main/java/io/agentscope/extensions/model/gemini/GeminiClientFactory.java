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
package io.agentscope.extensions.model.gemini;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.genai.Client;
import com.google.genai.types.ClientOptions;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.ProxyOptions;
import com.google.genai.types.ProxyType;
import io.agentscope.core.model.transport.ProxyConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared internal factory for building Google GenAI SDK {@link Client}, {@link HttpOptions}, and
 * {@link ClientOptions} instances for Gemini model adapters.
 *
 * @hidden
 */
public final class GeminiClientFactory {

    private static final Logger log = LoggerFactory.getLogger(GeminiClientFactory.class);

    private GeminiClientFactory() {}

    /**
     * Merges an optional {@code baseUrl} override into the supplied {@link HttpOptions}.
     *
     * @param baseUrl optional base URL override
     * @param httpOptions optional existing HTTP options
     * @return resolved HTTP options, or {@code null} if neither was provided
     */
    public static HttpOptions resolveHttpOptions(String baseUrl, HttpOptions httpOptions) {
        if (baseUrl == null) {
            return httpOptions;
        }
        if (httpOptions == null) {
            return HttpOptions.builder().baseUrl(baseUrl).build();
        }
        return httpOptions.toBuilder().baseUrl(baseUrl).build();
    }

    /**
     * Resolves the final {@link ClientOptions} by merging {@code proxyConfig} into
     * {@code clientOptions} when needed.
     *
     * @param proxyConfig optional AgentScope proxy configuration
     * @param clientOptions optional Google SDK client options
     * @param callerName model name prefix used in warning messages when both specify a proxy
     * @return resolved client options, or {@code null} if neither was provided
     */
    public static ClientOptions resolveClientOptions(
            ProxyConfig proxyConfig, ClientOptions clientOptions, String callerName) {
        if (proxyConfig == null) {
            return clientOptions;
        }

        ProxyOptions googleProxy = toGoogleProxy(proxyConfig);

        if (clientOptions == null) {
            return ClientOptions.builder().proxyOptions(googleProxy).build();
        }

        if (clientOptions.proxyOptions().isEmpty()) {
            return clientOptions.toBuilder().proxyOptions(googleProxy).build();
        }

        log.warn(
                "{}: both proxy() and clientOptions.proxyOptions() are set. "
                        + "clientOptions.proxyOptions() takes precedence, proxy() is ignored.",
                callerName);
        return clientOptions;
    }

    /**
     * Converts AgentScope {@link ProxyConfig} to Google GenAI SDK {@link ProxyOptions}.
     *
     * <p><b>Note:</b> {@code nonProxyHosts} on {@link ProxyConfig} is not supported by the Google
     * GenAI SDK and is ignored.
     *
     * @param config the AgentScope proxy configuration
     * @return the Google GenAI SDK proxy options
     */
    public static ProxyOptions toGoogleProxy(ProxyConfig config) {
        ProxyOptions.Builder builder =
                ProxyOptions.builder().host(config.getHost()).port(config.getPort());

        switch (config.getType()) {
            case SOCKS4:
            case SOCKS5:
                builder.type(ProxyType.Known.SOCKS);
                break;
            default:
                builder.type(ProxyType.Known.HTTP);
        }

        if (config.hasAuthentication()) {
            builder.username(config.getUsername()).password(config.getPassword());
        }

        return builder.build();
    }

    /**
     * Builds a configured Google GenAI SDK {@link Client}.
     *
     * @param apiKey optional Gemini Developer API key
     * @param project optional Google Cloud project for Vertex AI
     * @param location optional Google Cloud location for Vertex AI
     * @param vertexAI optional flag enabling Vertex AI mode
     * @param resolvedHttpOptions optional resolved HTTP options
     * @param credentials optional Google credentials for Vertex AI
     * @param resolvedClientOptions optional resolved client options
     * @return a built SDK {@link Client}
     */
    public static Client createClient(
            String apiKey,
            String project,
            String location,
            Boolean vertexAI,
            HttpOptions resolvedHttpOptions,
            GoogleCredentials credentials,
            ClientOptions resolvedClientOptions) {
        Client.Builder clientBuilder = Client.builder();

        if (apiKey != null) {
            clientBuilder.apiKey(apiKey);
        }
        if (project != null) {
            clientBuilder.project(project);
        }
        if (location != null) {
            clientBuilder.location(location);
        }
        if (vertexAI != null) {
            clientBuilder.vertexAI(vertexAI);
        }
        if (credentials != null) {
            clientBuilder.credentials(credentials);
        }
        if (resolvedHttpOptions != null) {
            clientBuilder.httpOptions(resolvedHttpOptions);
        }
        if (resolvedClientOptions != null) {
            clientBuilder.clientOptions(resolvedClientOptions);
        }

        return clientBuilder.build();
    }
}
