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

import io.agentscope.durable.DurableException;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.Wakeups;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.durable.store.RecordObjectStore;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Objects;

/** Complete embedded backend: persistent SQLite records and process-local notifications. */
public final class LocalBackend {
    private LocalBackend() {}

    /**
     * Opens or creates directory/durable.db, preserving the same sessions across restarts.
     * New objects are stored in SQLite on Windows and in directory/objects elsewhere.
     * Both object formats remain readable when reopening a copied directory.
     * Close the returned backend after its runtimes/observers. No external services are required.
     */
    public static SessionBackend open(Path directory) {
        var path = Objects.requireNonNull(directory).toAbsolutePath().normalize();
        var records = JdbcRecordStore.sqlite(path.resolve("durable.db"));
        return new TransactionalSessionBackend(
                        records, localObjects(path.resolve("objects"), records))
                .withWakeups(Wakeups.local());
    }

    private static ObjectStore localObjects(Path directory, JdbcRecordStore records) {
        var files = new FileObjectStore(directory);
        var database = new RecordObjectStore(records);
        // Windows cannot fsync a directory. Keep the write destination platform-specific,
        // and read both formats for data directories copied between hosts.
        boolean windows = directory.getFileSystem().getSeparator().equals("\\");
        ObjectStore primary = windows ? database : files;
        ObjectStore secondary = windows ? files : database;
        return new ObjectStore() {
            @Override
            public String id() {
                return files.id();
            }

            @Override
            public Reference put(String scope, byte[] bytes) {
                return withStore(primary.put(scope, bytes), id());
            }

            @Override
            public byte[] read(Reference reference) {
                if (!id().equals(reference.store()))
                    throw new DurableException(
                            DurableException.Code.INVALID, "Object store differs");
                try {
                    return primary.read(withStore(reference, primary.id()));
                } catch (DurableException failure) {
                    if (failure.code() != DurableException.Code.NOT_FOUND
                            && !(failure.getCause() instanceof NoSuchFileException)) throw failure;
                    return secondary.read(withStore(reference, secondary.id()));
                }
            }
        };
    }

    private static ObjectStore.Reference withStore(ObjectStore.Reference reference, String store) {
        return new ObjectStore.Reference(
                store, reference.scope(), reference.digest(), reference.size());
    }
}
