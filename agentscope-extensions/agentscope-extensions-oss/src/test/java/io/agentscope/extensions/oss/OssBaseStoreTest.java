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
package io.agentscope.extensions.oss;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.aliyun.oss.OSS;
import com.aliyun.oss.model.ListObjectsV2Request;
import com.aliyun.oss.model.ListObjectsV2Result;
import com.aliyun.oss.model.OSSObject;
import com.aliyun.oss.model.OSSObjectSummary;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OssBaseStoreTest {

    private OSS mockOss;
    private OssBaseStore store;

    @BeforeEach
    void setUp() {
        mockOss = mock(OSS.class);
        store =
                OssBaseStore.builder()
                        .ossClient(mockOss)
                        .bucketName("test-bucket")
                        .keyPrefix("test/store/")
                        .build();
    }

    @Test
    void listKeysUsesObjectPrefixAndSkipsVersionObjects() {
        OSSObjectSummary a = new OSSObjectSummary();
        a.setKey("test/store/ws/memory/a.md.json");
        OSSObjectSummary b = new OSSObjectSummary();
        b.setKey("test/store/ws/memory/b.md.json");
        OSSObjectSummary version = new OSSObjectSummary();
        version.setKey("test/store/ws/memory/a.md.version");
        OSSObjectSummary deep = new OSSObjectSummary();
        deep.setKey("test/store/ws/memory/sub/c.md.json");

        ListObjectsV2Result page = mock(ListObjectsV2Result.class);
        when(page.getObjectSummaries()).thenReturn(List.of(a, b, version, deep));
        when(page.isTruncated()).thenReturn(false);
        when(mockOss.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(page);

        assertEquals(
                List.of("memory/a.md", "memory/b.md", "memory/sub/c.md"),
                store.listKeys(List.of("ws"), "memory/", 10, 0));
        // A page shorter than the limit ends the walk; offset skips within the listing.
        assertEquals(List.of("memory/b.md"), store.listKeys(List.of("ws"), "memory/", 1, 1));
    }

    @Test
    void listKeysMatchesLogicalPrefixBeforeApplyingLimit() {
        OSSObjectSummary suffixMatch = new OSSObjectSummary();
        suffixMatch.setKey("test/store/ws/a.json");
        OSSObjectSummary keyMatch = new OSSObjectSummary();
        keyMatch.setKey("test/store/ws/a.json-notes.json");
        ListObjectsV2Result page = mock(ListObjectsV2Result.class);
        when(page.getObjectSummaries()).thenReturn(List.of(suffixMatch, keyMatch));
        when(mockOss.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(page);

        assertEquals(List.of("a.json-notes"), store.listKeys(List.of("ws"), "/a.j", 1, 0));
    }

    @Test
    void v1KeepsNamespacesAndV0ObjectsSeparate() {
        mockBucket();
        OssBaseStore exact =
                OssBaseStore.builder()
                        .ossClient(mockOss)
                        .bucketName("test-bucket")
                        .keyPrefix("test/store-v1/")
                        .keyLayoutVersion(OssBaseStore.KeyLayoutVersion.V1)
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
        clearInvocations(mockOss);
        assertEquals(List.of("b/k-extra"), exact.listKeys(parent, "/b/", 1, 1));
        assertEquals(List.of("b/k", "b/k-extra"), exact.listKeys(parent, "", 10, 0));
        verify(mockOss, times(2))
                .listObjectsV2(
                        argThat(
                                (ListObjectsV2Request request) ->
                                        request.getPrefix()
                                                .equals("test/store-v1/ns-61./data/k622f")));
        verify(mockOss, never()).getObject(anyString(), anyString());
        verify(mockOss, never()).doesObjectExist(anyString(), anyString());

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
                        OssBaseStore.builder()
                                .ossClient(mockOss)
                                .bucketName("test-bucket")
                                .keyLayoutVersion(OssBaseStore.KeyLayoutVersion.V1)
                                .build());
    }

    private void mockBucket() {
        Map<String, String> objects = new HashMap<>();
        when(mockOss.doesObjectExist(anyString(), anyString()))
                .thenAnswer(call -> objects.containsKey(call.getArgument(1)));
        when(mockOss.getObject(anyString(), anyString()))
                .thenAnswer(
                        call -> {
                            OSSObject object = new OSSObject();
                            object.setObjectContent(
                                    new ByteArrayInputStream(
                                            objects.get(call.getArgument(1))
                                                    .getBytes(StandardCharsets.UTF_8)));
                            return object;
                        });
        when(mockOss.putObject(anyString(), anyString(), any(InputStream.class)))
                .thenAnswer(
                        call -> {
                            InputStream stream = call.getArgument(2);
                            objects.put(
                                    call.getArgument(1),
                                    new String(stream.readAllBytes(), StandardCharsets.UTF_8));
                            return null;
                        });
        doAnswer(
                        call -> {
                            objects.remove(call.getArgument(1));
                            return null;
                        })
                .when(mockOss)
                .deleteObject(anyString(), anyString());
        when(mockOss.listObjectsV2(any(ListObjectsV2Request.class)))
                .thenAnswer(
                        call -> {
                            ListObjectsV2Request request = call.getArgument(0);
                            String token = request.getContinuationToken();
                            List<String> matching =
                                    objects.keySet().stream()
                                            .filter(key -> key.startsWith(request.getPrefix()))
                                            .filter(
                                                    key ->
                                                            token == null
                                                                    || key.compareTo(
                                                                                    token.substring(
                                                                                            6))
                                                                            > 0)
                                            .sorted()
                                            .limit(2)
                                            .toList();
                            ListObjectsV2Result page = new ListObjectsV2Result();
                            if (!matching.isEmpty()) {
                                OSSObjectSummary object = new OSSObjectSummary();
                                object.setKey(matching.get(0));
                                page.addObjectSummary(object);
                                page.setTruncated(matching.size() == 2);
                                page.setNextContinuationToken("token-" + matching.get(0));
                            }
                            return page;
                        });
    }

    @Test
    void getManyKeepsKeyOrderAndSkipsMissingItems() {
        stubItem("ns1", "a", "{\"name\":\"a\"}", 1);
        stubItem("ns1", "b", "{\"name\":\"b\"}", 2);
        when(mockOss.doesObjectExist("test-bucket", "test/store/ns1/missing.json"))
                .thenReturn(false);

        List<StoreItem> items = store.getMany(List.of("ns1"), List.of("b", "missing", "a"));

        assertEquals(2, items.size());
        assertEquals("b", items.get(0).key());
        assertEquals(2L, items.get(0).version());
        assertEquals("a", items.get(1).key());
        assertEquals("a", items.get(1).value().get("name"));
    }

    @Test
    void getManyOnASingleMissingKeyReturnsEmpty() {
        when(mockOss.doesObjectExist("test-bucket", "test/store/ns1/gone.json")).thenReturn(false);

        assertTrue(store.getMany(List.of("ns1"), List.of("gone")).isEmpty());
    }

    @Test
    void getManyOnASingleKeyStillReturnsOneEntry() {
        stubItem("ns1", "only", "{\"name\":\"only\"}", 7);

        List<StoreItem> items = store.getMany(List.of("ns1"), List.of("only"));

        assertEquals(1, items.size());
        assertEquals(7L, items.get(0).version());
    }

    private void stubItem(String namespace, String key, String json, long version) {
        String dataKey = "test/store/" + namespace + "/" + key + ".json";
        String versionKey = "test/store/" + namespace + "/" + key + ".version";
        when(mockOss.doesObjectExist("test-bucket", dataKey)).thenReturn(true);
        OSSObject dataObj = new OSSObject();
        dataObj.setObjectContent(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
        when(mockOss.getObject("test-bucket", dataKey)).thenReturn(dataObj);
        when(mockOss.doesObjectExist("test-bucket", versionKey)).thenReturn(true);
        OSSObject versionObj = new OSSObject();
        versionObj.setObjectContent(
                new ByteArrayInputStream(String.valueOf(version).getBytes(StandardCharsets.UTF_8)));
        when(mockOss.getObject("test-bucket", versionKey)).thenReturn(versionObj);
    }

    @Test
    void builderRejectsNullClient() {
        assertThrows(
                NullPointerException.class, () -> OssBaseStore.builder().bucketName("b").build());
    }

    @Test
    void builderRejectsBlankBucket() {
        assertThrows(
                IllegalArgumentException.class,
                () -> OssBaseStore.builder().ossClient(mockOss).bucketName("").build());
    }

    @Test
    void putCallsPutObject() {
        store.put(List.of("ns1", "ns2"), "my-key", Map.of("foo", "bar"));
        verify(mockOss)
                .putObject(
                        eq("test-bucket"),
                        eq("test/store/ns1/ns2/my-key.json"),
                        any(InputStream.class));
    }

    @Test
    void getReturnsNull_whenNotExists() {
        when(mockOss.doesObjectExist("test-bucket", "test/store/ns1/my-key.json"))
                .thenReturn(false);

        StoreItem result = store.get(List.of("ns1"), "my-key");
        assertNull(result);
    }

    @Test
    void getReturnsItem_whenExists() {
        String dataKey = "test/store/ns1/my-key.json";
        String versionKey = "test/store/ns1/my-key.version";

        when(mockOss.doesObjectExist("test-bucket", dataKey)).thenReturn(true);
        OSSObject dataObj = new OSSObject();
        dataObj.setObjectContent(
                new ByteArrayInputStream("{\"name\":\"test\"}".getBytes(StandardCharsets.UTF_8)));
        when(mockOss.getObject("test-bucket", dataKey)).thenReturn(dataObj);

        when(mockOss.doesObjectExist("test-bucket", versionKey)).thenReturn(true);
        OSSObject versionObj = new OSSObject();
        versionObj.setObjectContent(new ByteArrayInputStream("3".getBytes(StandardCharsets.UTF_8)));
        when(mockOss.getObject("test-bucket", versionKey)).thenReturn(versionObj);

        StoreItem item = store.get(List.of("ns1"), "my-key");
        assertNotNull(item);
        assertEquals("my-key", item.key());
        assertEquals("test", item.value().get("name"));
        assertEquals(3L, item.version());
    }

    @Test
    void putIfVersion_returnsFalse_onMismatch() {
        String versionKey = "test/store/ns1/my-key.version";
        when(mockOss.doesObjectExist("test-bucket", versionKey)).thenReturn(true);
        OSSObject versionObj = new OSSObject();
        versionObj.setObjectContent(new ByteArrayInputStream("5".getBytes(StandardCharsets.UTF_8)));
        when(mockOss.getObject("test-bucket", versionKey)).thenReturn(versionObj);

        boolean result = store.putIfVersion(List.of("ns1"), "my-key", Map.of("a", "b"), 3);
        assertFalse(result);
    }

    @Test
    void putIfVersion_returnsTrue_onMatch() {
        String versionKey = "test/store/ns1/my-key.version";
        when(mockOss.doesObjectExist("test-bucket", versionKey)).thenReturn(true);
        OSSObject versionObj = new OSSObject();
        versionObj.setObjectContent(new ByteArrayInputStream("5".getBytes(StandardCharsets.UTF_8)));
        when(mockOss.getObject("test-bucket", versionKey)).thenReturn(versionObj);

        boolean result = store.putIfVersion(List.of("ns1"), "my-key", Map.of("a", "b"), 5);
        assertTrue(result);
        verify(mockOss)
                .putObject(
                        eq("test-bucket"),
                        eq("test/store/ns1/my-key.json"),
                        any(InputStream.class));
    }

    @Test
    void deleteCallsDeleteObject() {
        when(mockOss.doesObjectExist("test-bucket", "test/store/ns1/my-key.version"))
                .thenReturn(true);

        store.delete(List.of("ns1"), "my-key");
        verify(mockOss).deleteObject("test-bucket", "test/store/ns1/my-key.json");
        verify(mockOss).deleteObject("test-bucket", "test/store/ns1/my-key.version");
    }

    @Test
    void putStripsLeadingSlashFromKey() {
        store.put(List.of("ns1", "ns2"), "/my-key", Map.of("foo", "bar"));
        verify(mockOss)
                .putObject(
                        eq("test-bucket"),
                        eq("test/store/ns1/ns2/my-key.json"),
                        any(InputStream.class));
    }

    @Test
    void getStripsLeadingSlashFromKey() {
        String dataKey = "test/store/ns1/my-key.json";
        String versionKey = "test/store/ns1/my-key.version";

        when(mockOss.doesObjectExist("test-bucket", dataKey)).thenReturn(true);
        OSSObject dataObj = new OSSObject();
        dataObj.setObjectContent(
                new ByteArrayInputStream("{\"v\":1}".getBytes(StandardCharsets.UTF_8)));
        when(mockOss.getObject("test-bucket", dataKey)).thenReturn(dataObj);

        when(mockOss.doesObjectExist("test-bucket", versionKey)).thenReturn(false);

        StoreItem item = store.get(List.of("ns1"), "/my-key");
        assertNotNull(item);
        assertEquals("/my-key", item.key());
    }
}
