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
package io.agentscope.extensions.durable.jdbc;

import io.agentscope.durable.SessionBackend;
import io.agentscope.extensions.jdbc.durable.JdbcDurableBackend;
import java.nio.file.Path;

/** @deprecated Use {@link JdbcDurableBackend#local(Path)}. */
@Deprecated(since = "2.1", forRemoval = true)
public final class LocalBackend {
    private LocalBackend() {}

    public static SessionBackend open(Path directory) {
        return JdbcDurableBackend.local(directory);
    }
}
