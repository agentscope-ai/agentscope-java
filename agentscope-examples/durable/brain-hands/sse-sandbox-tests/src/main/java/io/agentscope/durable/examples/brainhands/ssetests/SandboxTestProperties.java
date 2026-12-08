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
package io.agentscope.durable.examples.brainhands.ssetests;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Both applications use the same loopback endpoint and separate data directories. */
@ConfigurationProperties("durable.sse-sandbox-tests")
public record SandboxTestProperties(
        @DefaultValue("http://127.0.0.1:8088/hands/") URI endpoint,
        Path dataDirectory,
        @DefaultValue("2m") Duration timeout) {
    public SandboxTestProperties {
        if (!"http".equals(endpoint.getScheme())
                || !"127.0.0.1".equals(endpoint.getHost())
                || endpoint.getPort() < 1
                || endpoint.getPort() > 65535
                || !"/hands/".equals(endpoint.getRawPath())
                || endpoint.getRawQuery() != null
                || endpoint.getRawFragment() != null
                || endpoint.getRawUserInfo() != null)
            throw new IllegalArgumentException(
                    "Use http://127.0.0.1:<port>/hands/ for this local example");
        if (timeout.isZero() || timeout.isNegative())
            throw new IllegalArgumentException("Positive timeout required");
    }

    Path directory(String process) {
        return dataDirectory == null
                ? Path.of("durable-sse-sandbox-tests-data", process)
                : dataDirectory;
    }
}
