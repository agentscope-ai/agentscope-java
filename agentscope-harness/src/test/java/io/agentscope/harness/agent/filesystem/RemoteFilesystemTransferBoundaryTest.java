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
package io.agentscope.harness.agent.filesystem;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.remote.RemoteFilesystem;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import java.util.AbstractMap.SimpleImmutableEntry;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RemoteFilesystemTransferBoundaryTest {
    private static final RuntimeContext RC = RuntimeContext.empty();
    private static final List<String> NS = List.of("transfer-boundary");

    @Test
    void mixedUploadReturnsOneResultPerInputWithoutStoringInvalidKeys() {
        var store = new InMemoryStore();
        var fs = new RemoteFilesystem(store, NS);
        byte[] binary = new byte[] {0, (byte) 0xff, 10};
        var result =
                fs.uploadFiles(
                        RC,
                        List.of(
                                Map.entry("/empty.txt", new byte[0]),
                                Map.entry("../outside.bin", binary),
                                new SimpleImmutableEntry<>("/null.bin", null),
                                Map.entry("/资料/blob.bin", binary)));

        assertEquals(4, result.size());
        assertEquals(
                List.of("/empty.txt", "../outside.bin", "/null.bin", "/资料/blob.bin"),
                result.stream().map(r -> r.path()).toList());
        assertTrue(result.get(0).isSuccess());
        assertFalse(result.get(1).isSuccess());
        assertFalse(result.get(2).isSuccess());
        assertTrue(result.get(3).isSuccess());
        assertEquals(2, store.size());
        assertNull(store.get(NS, "/../outside.bin"));
        assertArrayEquals(binary, fs.downloadFiles(RC, List.of("/资料/blob.bin")).get(0).content());
    }

    @Test
    void mixedDownloadKeepsOrderAcrossInvalidMissingAndMalformedFiles() {
        var store = new InMemoryStore();
        var fs = new RemoteFilesystem(store, NS);
        fs.write(RC, "/empty.txt", "");
        store.put(NS, "/broken.bin", Map.of("content", "A", "encoding", "base64"));
        var result =
                fs.downloadFiles(
                        RC,
                        List.of(
                                "../outside.bin",
                                "/empty.txt",
                                "/missing.bin",
                                "/broken.bin",
                                "/empty.txt"));

        assertEquals(5, result.size());
        assertFalse(result.get(0).isSuccess());
        assertTrue(result.get(1).isSuccess());
        assertArrayEquals(new byte[0], result.get(1).content());
        assertFalse(result.get(2).isSuccess());
        assertFalse(result.get(3).isSuccess());
        assertTrue(result.get(4).isSuccess());
    }

    @Test
    void legacyTransfersRetainRawKeySemantics() {
        var store =
                new InMemoryStore() {
                    @Override
                    public boolean requiresLegacyFilesystemReplay() {
                        return true;
                    }
                };
        var fs = new RemoteFilesystem(store, NS);
        byte[] content = new byte[] {1, 2, 3};
        assertTrue(
                fs.uploadFiles(RC, List.of(Map.entry("../historical.bin", content)))
                        .get(0)
                        .isSuccess());
        assertArrayEquals(
                content, fs.downloadFiles(RC, List.of("../historical.bin")).get(0).content());
        assertNull(store.get(NS, "/../historical.bin"));
    }

    @Test
    void nullEntryFailsOnlyItsPositionInDirectTransfers() {
        var store = new InMemoryStore();
        var fs = new RemoteFilesystem(store, NS);
        var result =
                fs.uploadFiles(
                        RC,
                        Arrays.asList(
                                Map.entry("first.md", new byte[0]),
                                null,
                                Map.entry("last.md", new byte[0])));
        assertEquals(3, result.size());
        assertTrue(result.get(0).isSuccess());
        assertFalse(result.get(1).isSuccess());
        assertNull(result.get(1).path());
        assertTrue(result.get(2).isSuccess());
        assertEquals(2, store.size());
    }

    @Test
    void nullEntryPreservesHistoricalWritesBeforeFailure() {
        var store = new InMemoryStore();
        var fs = new RemoteFilesystem(store, NS);
        assertThrows(
                NullPointerException.class,
                () ->
                        RemoteFilesystem.withLegacyKeySemantics(
                                () ->
                                        fs.uploadFiles(
                                                RC,
                                                Arrays.asList(
                                                        Map.entry("first.md", new byte[0]),
                                                        null,
                                                        Map.entry("last.md", new byte[0])))));
        assertEquals(1, store.size());
        assertTrue(store.get(NS, "first.md") != null);
        assertNull(store.get(NS, "/first.md"));
        assertNull(store.get(NS, "last.md"));
    }
}
