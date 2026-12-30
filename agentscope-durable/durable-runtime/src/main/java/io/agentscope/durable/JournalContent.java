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
package io.agentscope.durable;

import io.agentscope.durable.store.ObjectStore;
import io.agentscope.durable.store.ObjectStore.Reference;
import io.agentscope.durable.store.RecordStore;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/** Content-defined chunks let successive full-history journal entries share their stable bytes. */
final class JournalContent {
    private static final int MIN = 1024;
    private static final int MAX = 8192;
    private static final int DESCRIPTOR = 36;
    // The manifest changes on every append. Small, descriptor-aligned pages allow the
    // stable interior of the index to be reused before it reaches data-chunk size.
    private static final int MAX_INDEX = 32 * DESCRIPTOR;
    private static final HexFormat HEX = HexFormat.of();

    record Root(Reference reference, int levels, int size, String digest) {}

    private static final String ID = "journal";
    private final RecordStore records;

    JournalContent(RecordStore records) {
        this.records = records;
    }

    // Published only after the transaction commits. At most 2048 x 8 KiB per backend.
    private final LinkedHashMap<Reference, byte[]> cache = new LinkedHashMap<>(64, 0.75f, true);

    private synchronized byte[] cached(Reference ref) {
        return cache.get(ref);
    }

    private synchronized void remember(Map<Reference, byte[]> verified) {
        verified.forEach(
                (ref, bytes) -> {
                    cache.put(ref, bytes);
                    if (cache.size() > 2048) cache.remove(cache.keySet().iterator().next());
                });
    }

    private Reference stage(Map<Reference, byte[]> pending, String scope, byte[] bytes) {
        var ref = ObjectStore.reference(ID, scope, bytes);
        if (cached(ref) == null) pending.putIfAbsent(ref, bytes);
        return ref;
    }

    // One batch per append or restore. The owning transaction may retry its callback.
    final class Batch {
        private final String scope;
        private final Map<Reference, byte[]> pending = new LinkedHashMap<>();
        private boolean flushed;

        Batch(String scope) {
            this.scope = scope;
        }

        Root stage(byte[] bytes) {
            return JournalContent.this.stageRoot(scope, bytes, pending);
        }

        void flush(RecordStore.Transaction owner) {
            if (pending.isEmpty()) return;
            var tx = owner.scope("journal-chunks:" + scope);
            tx.prefetch(pending.keySet().stream().map(Reference::digest).toList());
            pending.forEach(
                    (ref, bytes) -> {
                        var existing = tx.get(ref.digest());
                        if (existing == null)
                            tx.put(ref.digest(), DurableJson.value(encode(bytes)));
                        else ObjectStore.verify(ID, ref, decode(existing.asText(), bytes.length));
                    });
            flushed = true;
        }

        void committed() {
            if (flushed) remember(pending);
        }
    }

    private Map<Reference, byte[]> load(String scope, List<Reference> refs) {
        var available = new LinkedHashMap<Reference, byte[]>();
        var missing = new java.util.LinkedHashSet<Reference>();
        for (var ref : refs) {
            var bytes = cached(ref);
            if (bytes == null) missing.add(ref);
            else available.put(ref, bytes);
        }
        if (!missing.isEmpty()) {
            var loaded =
                    records.snapshot(
                            "journal-chunks:" + scope,
                            tx -> {
                                tx.prefetch(missing.stream().map(Reference::digest).toList());
                                var verified = new LinkedHashMap<Reference, byte[]>();
                                for (var ref : missing) {
                                    var part = tx.get(ref.digest());
                                    if (part == null)
                                        throw new DurableException(
                                                DurableException.Code.INVALID,
                                                "Missing journal chunk");
                                    verified.put(
                                            ref,
                                            ObjectStore.verify(
                                                    ID,
                                                    ref,
                                                    decode(part.asText(), (int) ref.size())));
                                }
                                return verified;
                            });
            remember(loaded);
            available.putAll(loaded);
        }
        return available;
    }

    // Keep incompressible objects raw. The marker is outside the Base64 alphabet.
    private static String encode(byte[] chunk) {
        if (chunk.length >= 256) {
            var encoder = new Deflater(Deflater.BEST_SPEED);
            try {
                encoder.setInput(chunk);
                encoder.finish();
                byte[] compressed = new byte[chunk.length - 16];
                int length = encoder.deflate(compressed);
                if (encoder.finished())
                    return "~"
                            + Base64.getEncoder().encodeToString(Arrays.copyOf(compressed, length));
            } finally {
                encoder.end();
            }
        }
        return Base64.getEncoder().encodeToString(chunk);
    }

    private static byte[] decode(String stored, int size) {
        if (!stored.startsWith("~")) return Base64.getDecoder().decode(stored);
        var decoder = new Inflater();
        try {
            decoder.setInput(Base64.getDecoder().decode(stored.substring(1)));
            byte[] bytes = new byte[size];
            if (decoder.inflate(bytes) == size && decoder.finished() && decoder.getRemaining() == 0)
                return bytes;
            throw new DurableException(
                    DurableException.Code.INVALID, "Invalid compressed object size");
        } catch (DataFormatException invalid) {
            throw new DurableException(
                    DurableException.Code.INVALID, "Invalid compressed object", invalid);
        } finally {
            decoder.end();
        }
    }

    private Root stageRoot(String scope, byte[] bytes, Map<Reference, byte[]> pending) {
        if (bytes.length > ObjectStore.MAX_BYTES)
            throw new IllegalArgumentException("Journal content too large");
        byte[] layer = bytes.length <= MAX ? bytes.clone() : bytes;
        int levels = 0;
        if (layer.length > MAX) {
            var index = new ByteArrayOutputStream();
            int hash = 0;
            int start = 0;
            for (int i = 0; i < layer.length; i++) {
                hash = (hash << 1) + GEAR[layer[i] & 255];
                int length = i - start + 1;
                if (length >= MAX
                        || (length >= MIN && (hash & 2047) == 0)
                        || i == layer.length - 1) {
                    appendChunk(pending, scope, layer, start, i + 1, index);
                    start = i + 1;
                    hash = 0;
                }
            }
            layer = index.toByteArray();
            levels++;
        }
        while (levels > 0 && layer.length > MAX_INDEX) {
            var index = new ByteArrayOutputStream();
            int start = 0;
            for (int end = DESCRIPTOR; end <= layer.length; end += DESCRIPTOR) {
                int length = end - start;
                // The last digest byte is stable even when preceding descriptors change.
                if (length == MAX_INDEX
                        || (length >= 4 * DESCRIPTOR && (layer[end - 1] & 7) == 0)
                        || end == layer.length) {
                    appendChunk(pending, scope, layer, start, end, index);
                    start = end;
                }
            }
            layer = index.toByteArray();
            levels++;
        }
        var top = stage(pending, scope, layer);
        return new Root(top, levels, bytes.length, ObjectStore.digest(bytes));
    }

    private void appendChunk(
            Map<Reference, byte[]> pending,
            String scope,
            byte[] layer,
            int start,
            int end,
            ByteArrayOutputStream index) {
        var chunk = stage(pending, scope, Arrays.copyOfRange(layer, start, end));
        index.writeBytes(
                ByteBuffer.allocate(DESCRIPTOR)
                        .putInt(end - start)
                        .put(HEX.parseHex(chunk.digest()))
                        .array());
    }

    private static final int[] GEAR = gearTable();

    private static int[] gearTable() {
        var random = new java.util.Random(0x4167656e74L);
        var table = new int[256];
        for (int i = 0; i < table.length; i++) table[i] = random.nextInt();
        return table;
    }

    byte[] read(String scope, Root root) {
        return readPage(scope, List.of(root)).get(0);
    }

    // Fetch the missing references for all active roots together, even when depths differ.
    List<byte[]> readPage(String scope, List<Root> roots) {
        var refs = new ArrayList<Reference>();
        for (var root : roots) {
            if (!ID.equals(root.reference().store())
                    || root.reference().size() > MAX
                    || !root.reference().scope().equals(scope)
                    || root.levels() < 0
                    || root.levels() > 8
                    || root.size() < 0
                    || root.size() > ObjectStore.MAX_BYTES)
                throw new DurableException(DurableException.Code.INVALID, "Invalid journal index");
            refs.add(root.reference());
        }
        var chunks = load(scope, refs);
        var layers = new ArrayList<byte[]>(roots.size());
        for (var ref : refs) layers.add(chunks.get(ref).clone());
        for (int level = 0; ; level++) {
            refs.clear();
            var ends = new int[roots.size()];
            for (int i = 0; i < roots.size(); i++) {
                if (level < roots.get(i).levels()) {
                    descriptors(scope, roots.get(i), layers.get(i), refs);
                }
                ends[i] = refs.size();
            }
            if (refs.isEmpty()) break;
            chunks = load(scope, refs);
            int offset = 0;
            for (int i = 0; i < roots.size(); i++) {
                if (offset == ends[i]) continue;
                var out = new ByteArrayOutputStream();
                while (offset < ends[i]) out.writeBytes(chunks.get(refs.get(offset++)));
                layers.set(i, out.toByteArray());
            }
        }
        for (int i = 0; i < roots.size(); i++) {
            var root = roots.get(i);
            ObjectStore.verify(
                    ID, new Reference(ID, scope, root.digest(), root.size()), layers.get(i));
        }
        return layers;
    }

    private static void descriptors(String scope, Root root, byte[] layer, List<Reference> refs) {
        if (layer.length == 0 || layer.length % DESCRIPTOR != 0)
            throw new DurableException(DurableException.Code.INVALID, "Incomplete journal index");
        var index = ByteBuffer.wrap(layer);
        int restored = 0;
        while (index.hasRemaining()) {
            int length = index.getInt();
            if (length <= 0 || length > MAX || length > root.size() - restored)
                throw new DurableException(
                        DurableException.Code.INVALID, "Invalid journal chunk size");
            byte[] digest = new byte[32];
            index.get(digest);
            refs.add(new Reference(ID, scope, HEX.formatHex(digest), length));
            restored += length;
        }
    }
}
