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
package io.agentscope.extensions.hub.mcp;

import java.util.Map;

/**
 * Registry metadata, not a trusted client configuration. Review the transport and resolve any
 * placeholders before configuring an MCP client. The short client name is not a unique registry ID.
 *
 * @param id stable lookup key for {@link MCPHub#getMcp(String)}
 * @param name suggested client name for the toolkit namespace
 * @param displayName human-readable name
 * @param description registry description
 * @param version server version, if available
 * @param repositoryUrl source repository, if available
 * @param readme optional README, only included on detail requests
 * @param transport first supported remote, otherwise first supported package
 */
public record MCPCard(
        String id,
        String name,
        String displayName,
        String description,
        String version,
        String repositoryUrl,
        String readme,
        Transport transport) {

    /** A transport description, with no connection or process lifecycle. */
    public sealed interface Transport permits Remote, LocalPackage {}

    /** An SSE or Streamable HTTP endpoint with unresolved header templates. */
    public record Remote(String type, String url, Map<String, String> headers)
            implements Transport {
        public Remote {
            headers = Map.copyOf(headers);
        }
    }

    /** Package coordinates and unresolved environment variables for a local stdio server. */
    public record LocalPackage(
            String runtimeHint,
            String registryName,
            String identifier,
            String version,
            Map<String, String> environmentVariables)
            implements Transport {
        public LocalPackage {
            environmentVariables = Map.copyOf(environmentVariables);
        }
    }
}
