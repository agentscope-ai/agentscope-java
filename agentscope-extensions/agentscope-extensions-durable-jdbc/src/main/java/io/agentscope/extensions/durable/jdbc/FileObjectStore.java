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

import io.agentscope.durable.store.ObjectStore;
import java.nio.file.Path;

/** @deprecated Use {@link io.agentscope.extensions.jdbc.durable.FileObjectStore}. */
@Deprecated(since = "2.1", forRemoval = true)
public final class FileObjectStore implements ObjectStore {
    private final io.agentscope.extensions.jdbc.durable.FileObjectStore delegate;

    public FileObjectStore(Path path) {
        delegate = new io.agentscope.extensions.jdbc.durable.FileObjectStore(path);
    }

    public String id() {
        return delegate.id();
    }

    public Reference put(String scope, byte[] bytes) {
        return delegate.put(scope, bytes);
    }

    public byte[] read(Reference reference) {
        return delegate.read(reference);
    }
}
