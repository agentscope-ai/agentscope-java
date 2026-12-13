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
package io.agentscope.extensions.cos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.qcloud.cos.COSClient;
import com.qcloud.cos.exception.CosServiceException;
import com.qcloud.cos.model.COSObject;
import com.qcloud.cos.model.COSObjectInputStream;
import com.qcloud.cos.model.COSObjectSummary;
import com.qcloud.cos.model.GetObjectRequest;
import com.qcloud.cos.model.ListObjectsRequest;
import com.qcloud.cos.model.ObjectListing;
import com.qcloud.cos.model.ObjectMetadata;
import com.qcloud.cos.model.PutObjectRequest;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CosBaseStoreTest {

    private COSClient mockCos;
    private CosBaseStore store;

    @BeforeEach
    void setUp() {
        mockCos = mock(COSClient.class);
        store =
                CosBaseStore.builder()
                        .cosClient(mockCos)
                        .bucketName("test-bucket")
                        .keyPrefix("test/store/")
                        .build();
    }

    @Test
    void listKeysUsesObjectPrefixAndSkipsVersionObjects() {
        COSObjectSummary a = new COSObjectSummary();
        a.setKey("test/store/ws/memory/a.md.json");
        COSObjectSummary b = new COSObjectSummary();
        b.setKey("test/store/ws/memory/b.md.json");
        COSObjectSummary version = new COSObjectSummary();
        version.setKey("test/store/ws/memory/a.md.version");

        ObjectListing page = mock(ObjectListing.class);
        when(page.getObjectSummaries()).thenReturn(List.of(a, b, version));
        when(page.isTruncated()).thenReturn(false);
        when(mockCos.listObjects(any(ListObjectsRequest.class))).thenReturn(page);

        assertEquals(
                List.of("memory/a.md", "memory/b.md"),
                store.listKeys(List.of("ws"), "memory/", 10, 0));
        assertEquals(List.of("memory/b.md"), store.listKeys(List.of("ws"), "memory/", 1, 1));
    }

    @Test
    void listKeysMatchesLogicalPrefixBeforeApplyingLimit() {
        COSObjectSummary suffixMatch = new COSObjectSummary();
        suffixMatch.setKey("test/store/ws/a.json");
        COSObjectSummary keyMatch = new COSObjectSummary();
        keyMatch.setKey("test/store/ws/a.json-notes.json");
        ObjectListing page = mock(ObjectListing.class);
        when(page.getObjectSummaries()).thenReturn(List.of(suffixMatch, keyMatch));
        when(mockCos.listObjects(any(ListObjectsRequest.class))).thenReturn(page);

        assertEquals(List.of("a.json-notes"), store.listKeys(List.of("ws"), "/a.j", 1, 0));
    }

    @Test
    void v1KeepsNamespacesAndV0ObjectsSeparate() {
        mockBucket();
        CosBaseStore exact =
                CosBaseStore.builder()
                        .cosClient(mockCos)
                        .bucketName("test-bucket")
                        .keyPrefix("test/store-v1/")
                        .keyLayoutVersion(CosBaseStore.KeyLayoutVersion.V1)
                        .build();
        List<String> parent = List.of("a");
        List<String> child = List.of("a", "b");
        List<String> slashComponent = List.of("a/b");
        store.put(child, "/k", Map.of("name", "legacy"));
        assertNull(exact.get(child, "k"));
        assertFalse(store.supportsNativeKeyListing());
        assertTrue(exact.supportsNativeKeyListing());
        assertFalse(exact.supportsAtomicJournalStorage());

        exact.put(parent, "//b/k", Map.of("name", "parent"));
        exact.put(parent, "b/k-extra", Map.of("name", "extra"));
        exact.put(child, "k", Map.of("name", "child"));
        exact.put(slashComponent, "k", Map.of("name", "slash"));
        clearInvocations(mockCos);
        assertEquals(List.of("b/k-extra"), exact.listKeys(parent, "/b/", 1, 1));
        assertEquals(List.of("b/k", "b/k-extra"), exact.listKeys(parent, "", 10, 0));
        verify(mockCos, times(2))
                .listObjects(
                        argThat(
                                (ListObjectsRequest request) ->
                                        request.getPrefix()
                                                .equals("test/store-v1/ns-61./data/k622f")));
        verify(mockCos, never()).getObject(any(GetObjectRequest.class));
        verify(mockCos, never()).getObjectMetadata(anyString(), anyString());

        assertEquals("parent", exact.get(parent, "b/k").value().get("name"));
        assertEquals("child", exact.search(child, 10, 0).get(0).value().get("name"));
        assertEquals("slash", exact.get(slashComponent, "k").value().get("name"));
        assertTrue(exact.putIfVersion(parent, "/b/k", Map.of("name", "updated"), 1));
        exact.delete(child, "/k");
        assertNull(exact.get(child, "k"));
        assertEquals(2L, exact.get(parent, "b/k").version());
        assertEquals("legacy", store.get(child, "/k").value().get("name"));
    }

    @Test
    void v1RequiresDedicatedPrefix() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        CosBaseStore.builder()
                                .cosClient(mockCos)
                                .bucketName("test-bucket")
                                .keyLayoutVersion(CosBaseStore.KeyLayoutVersion.V1)
                                .build());
    }

    private void mockBucket() {
        Map<String, String> objects = new HashMap<>();
        when(mockCos.getObjectMetadata(anyString(), anyString()))
                .thenAnswer(
                        call -> {
                            if (objects.containsKey(call.getArgument(1))) {
                                return new ObjectMetadata();
                            }
                            CosServiceException notFound = new CosServiceException("not found");
                            notFound.setStatusCode(404);
                            throw notFound;
                        });
        when(mockCos.getObject(any(GetObjectRequest.class)))
                .thenAnswer(
                        call -> {
                            GetObjectRequest request = call.getArgument(0);
                            return cosObjectWith(objects.get(request.getKey()));
                        });
        when(mockCos.putObject(any(PutObjectRequest.class)))
                .thenAnswer(
                        call -> {
                            PutObjectRequest request = call.getArgument(0);
                            objects.put(
                                    request.getKey(),
                                    new String(
                                            request.getInputStream().readAllBytes(),
                                            StandardCharsets.UTF_8));
                            return null;
                        });
        doAnswer(
                        call -> {
                            objects.remove(call.getArgument(1));
                            return null;
                        })
                .when(mockCos)
                .deleteObject(anyString(), anyString());
        when(mockCos.listObjects(any(ListObjectsRequest.class)))
                .thenAnswer(
                        call -> {
                            ListObjectsRequest request = call.getArgument(0);
                            String marker = request.getMarker();
                            List<String> matching =
                                    objects.keySet().stream()
                                            .filter(key -> key.startsWith(request.getPrefix()))
                                            .filter(
                                                    key ->
                                                            marker == null
                                                                    || key.compareTo(marker) > 0)
                                            .sorted()
                                            .limit(2)
                                            .toList();
                            ObjectListing page = new ObjectListing();
                            if (!matching.isEmpty()) {
                                COSObjectSummary object = new COSObjectSummary();
                                object.setKey(matching.get(0));
                                page.getObjectSummaries().add(object);
                                page.setTruncated(matching.size() == 2);
                                page.setNextMarker(matching.get(0));
                            }
                            return page;
                        });
    }

    @Test
    void builderRejectsNullClient() {
        assertThrows(
                NullPointerException.class, () -> CosBaseStore.builder().bucketName("b").build());
    }

    @Test
    void builderRejectsBlankBucket() {
        assertThrows(
                IllegalArgumentException.class,
                () -> CosBaseStore.builder().cosClient(mockCos).bucketName("").build());
    }

    @Test
    void putCallsPutObject() {
        // version key does not exist
        notFound("test/store/ns1/ns2/my-key.version");

        store.put(List.of("ns1", "ns2"), "my-key", Map.of("foo", "bar"));

        // put writes data + version
        verify(mockCos, times(2)).putObject(any(PutObjectRequest.class));
    }

    @Test
    void getReturnsNull_whenNotExists() {
        notFound("test/store/ns1/my-key.json");

        StoreItem result = store.get(List.of("ns1"), "my-key");
        assertNull(result);
    }

    @Test
    void getReturnsItem_whenExists() {
        String dataKey = "test/store/ns1/my-key.json";
        String versionKey = "test/store/ns1/my-key.version";

        when(mockCos.getObjectMetadata("test-bucket", dataKey)).thenReturn(new ObjectMetadata());
        when(mockCos.getObjectMetadata("test-bucket", versionKey)).thenReturn(new ObjectMetadata());
        when(mockCos.getObject(any(GetObjectRequest.class)))
                .thenAnswer(
                        inv -> {
                            GetObjectRequest req = inv.getArgument(0);
                            if (req.getKey().equals(dataKey))
                                return cosObjectWith("{\"name\":\"test\"}");
                            return cosObjectWith("3");
                        });

        StoreItem item = store.get(List.of("ns1"), "my-key");
        assertNotNull(item);
        assertEquals("my-key", item.key());
        assertEquals("test", item.value().get("name"));
        assertEquals(3L, item.version());
    }

    @Test
    void putIfVersion_returnsFalse_onMismatch() {
        String versionKey = "test/store/ns1/my-key.version";
        when(mockCos.getObjectMetadata("test-bucket", versionKey)).thenReturn(new ObjectMetadata());
        when(mockCos.getObject(any(GetObjectRequest.class))).thenReturn(cosObjectWith("5"));

        boolean result = store.putIfVersion(List.of("ns1"), "my-key", Map.of("a", "b"), 3);
        assertFalse(result);
        verify(mockCos, never()).putObject(any(PutObjectRequest.class));
    }

    @Test
    void putIfVersion_returnsTrue_onMatch() {
        String versionKey = "test/store/ns1/my-key.version";
        when(mockCos.getObjectMetadata("test-bucket", versionKey)).thenReturn(new ObjectMetadata());
        when(mockCos.getObject(any(GetObjectRequest.class))).thenReturn(cosObjectWith("5"));

        boolean result = store.putIfVersion(List.of("ns1"), "my-key", Map.of("a", "b"), 5);
        assertTrue(result);
        verify(mockCos, times(2)).putObject(any(PutObjectRequest.class));
    }

    @Test
    void deleteCallsDeleteObject_dataOnly_whenVersionAbsent() {
        notFound("test/store/ns1/my-key.version");

        store.delete(List.of("ns1"), "my-key");
        verify(mockCos).deleteObject("test-bucket", "test/store/ns1/my-key.json");
        verify(mockCos, never()).deleteObject("test-bucket", "test/store/ns1/my-key.version");
    }

    @Test
    void deleteCallsDeleteObjectForVersion_whenExists() {
        when(mockCos.getObjectMetadata("test-bucket", "test/store/ns1/my-key.version"))
                .thenReturn(new ObjectMetadata());

        store.delete(List.of("ns1"), "my-key");
        verify(mockCos).deleteObject("test-bucket", "test/store/ns1/my-key.json");
        verify(mockCos).deleteObject("test-bucket", "test/store/ns1/my-key.version");
    }

    @Test
    void putStripsLeadingSlashFromKey() {
        notFound("test/store/ns1/ns2/my-key.version");

        store.put(List.of("ns1", "ns2"), "/my-key", Map.of("foo", "bar"));
        verify(mockCos, times(2)).putObject(any(PutObjectRequest.class));
    }

    @Test
    void getStripsLeadingSlashFromKey() {
        String dataKey = "test/store/ns1/my-key.json";
        when(mockCos.getObjectMetadata("test-bucket", dataKey)).thenReturn(new ObjectMetadata());
        notFound("test/store/ns1/my-key.version");
        when(mockCos.getObject(any(GetObjectRequest.class))).thenReturn(cosObjectWith("{\"v\":1}"));

        StoreItem item = store.get(List.of("ns1"), "/my-key");
        assertNotNull(item);
        assertEquals("/my-key", item.key());
    }

    @Test
    void search_returnsEmpty_whenNoMatches() {
        String prefix = "test/store/ns1/";
        ObjectListing listing = mock(ObjectListing.class);
        when(listing.getObjectSummaries()).thenReturn(List.of());
        when(listing.isTruncated()).thenReturn(false);
        when(mockCos.listObjects(any(ListObjectsRequest.class))).thenReturn(listing);

        List<StoreItem> items = store.search(List.of("ns1"), 10, 0);
        assertTrue(items.isEmpty());
    }

    @Test
    void search_returnsSinglePage() {
        String prefix = "test/store/ns1/";
        COSObjectSummary s1 = new COSObjectSummary();
        s1.setKey("test/store/ns1/k1.json");
        COSObjectSummary s2 = new COSObjectSummary();
        s2.setKey("test/store/ns1/k2.json");

        ObjectListing listing = mock(ObjectListing.class);
        when(listing.getObjectSummaries()).thenReturn(List.of(s1, s2));
        when(listing.isTruncated()).thenReturn(false);
        when(mockCos.listObjects(any(ListObjectsRequest.class))).thenReturn(listing);

        // All data keys exist
        when(mockCos.getObjectMetadata(any(), any(String.class))).thenReturn(new ObjectMetadata());
        // Version for k1 exists, version for k2 does not
        notFound("test/store/ns1/k2.version");

        when(mockCos.getObject(any(GetObjectRequest.class)))
                .thenAnswer(
                        inv -> {
                            GetObjectRequest req = inv.getArgument(0);
                            String k = req.getKey();
                            if (k.endsWith("k1.json")) return cosObjectWith("{\"val\":1}");
                            if (k.endsWith("k1.version")) return cosObjectWith("5");
                            // k2.json - valid JSON object
                            return cosObjectWith("{\"val\":2}");
                        });

        List<StoreItem> items = store.search(List.of("ns1"), 10, 0);
        assertEquals(2, items.size());
        assertEquals("k1", items.get(0).key());
        assertEquals("k2", items.get(1).key());
    }

    @Test
    void search_respectsOffsetAndLimit() {
        String prefix = "test/store/ns1/";
        COSObjectSummary s1 = new COSObjectSummary();
        s1.setKey("test/store/ns1/a.json");
        COSObjectSummary s2 = new COSObjectSummary();
        s2.setKey("test/store/ns1/b.json");
        COSObjectSummary s3 = new COSObjectSummary();
        s3.setKey("test/store/ns1/c.json");

        ObjectListing listing = mock(ObjectListing.class);
        when(listing.getObjectSummaries()).thenReturn(List.of(s1, s2, s3));
        when(listing.isTruncated()).thenReturn(false);
        when(mockCos.listObjects(any(ListObjectsRequest.class))).thenReturn(listing);

        when(mockCos.getObjectMetadata(any(), any())).thenReturn(new ObjectMetadata());
        when(mockCos.getObject(any(GetObjectRequest.class)))
                .thenAnswer(
                        inv -> {
                            GetObjectRequest req = inv.getArgument(0);
                            if (req.getKey().endsWith(".json")) return cosObjectWith("{}");
                            return cosObjectWith("1");
                        });

        List<StoreItem> items = store.search(List.of("ns1"), 1, 1);
        assertEquals(1, items.size());
        assertEquals("b", items.get(0).key());
    }

    @Test
    void putIfVersion_firstPut_whenVersionNotExists() {
        notFound("test/store/ns1/my-key.version");

        boolean result = store.putIfVersion(List.of("ns1"), "my-key", Map.of("a", 1), 0);
        assertTrue(result);
        verify(mockCos, times(2)).putObject(any(PutObjectRequest.class));
    }

    @Test
    void emptyNamespace_usesPrefixOnly() {
        notFound("test/store/my-key.version");

        store.put(List.of(), "/my-key", Map.of("foo", "bar"));
        verify(mockCos, times(2)).putObject(any(PutObjectRequest.class));
    }

    // ---- helpers ----

    @Test
    void getManyKeepsKeyOrderAndSkipsMissingItems() {
        String aData = "test/store/ns1/a.json";
        String bData = "test/store/ns1/b.json";
        when(mockCos.getObjectMetadata(any(String.class), any(String.class)))
                .thenReturn(new ObjectMetadata());
        notFound("test/store/ns1/missing.json");
        when(mockCos.getObject(any(GetObjectRequest.class)))
                .thenAnswer(
                        inv -> {
                            String key = ((GetObjectRequest) inv.getArgument(0)).getKey();
                            if (key.equals(aData)) {
                                return cosObjectWith("{\"name\":\"a\"}");
                            }
                            if (key.equals(bData)) {
                                return cosObjectWith("{\"name\":\"b\"}");
                            }
                            return cosObjectWith("5");
                        });

        List<StoreItem> items = store.getMany(List.of("ns1"), List.of("b", "missing", "a"));

        assertEquals(2, items.size());
        assertEquals("b", items.get(0).key());
        assertEquals("a", items.get(1).key());
        assertEquals("a", items.get(1).value().get("name"));
    }

    @Test
    void getManyOnASingleMissingKeyReturnsEmpty() {
        notFound("test/store/ns1/gone.json");

        assertTrue(store.getMany(List.of("ns1"), List.of("gone")).isEmpty());
    }

    @Test
    void getManyOnASingleKeyStillReturnsOneEntry() {
        when(mockCos.getObjectMetadata(any(String.class), any(String.class)))
                .thenReturn(new ObjectMetadata());
        when(mockCos.getObject(any(GetObjectRequest.class)))
                .thenAnswer(
                        inv -> {
                            String key = ((GetObjectRequest) inv.getArgument(0)).getKey();
                            return cosObjectWith(
                                    key.endsWith(".json") ? "{\"name\":\"only\"}" : "7");
                        });

        List<StoreItem> items = store.getMany(List.of("ns1"), List.of("only"));

        assertEquals(1, items.size());
        assertEquals(7L, items.get(0).version());
    }

    private void notFound(String key) {
        CosServiceException ex = new CosServiceException("not found");
        ex.setStatusCode(404);
        when(mockCos.getObjectMetadata("test-bucket", key)).thenThrow(ex);
    }

    private static COSObject cosObjectWith(String content) {
        COSObject obj = new COSObject();
        InputStream is = new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
        org.apache.http.client.methods.HttpGet req =
                mock(org.apache.http.client.methods.HttpGet.class);
        obj.setObjectContent(new COSObjectInputStream(is, req));
        return obj;
    }
}
