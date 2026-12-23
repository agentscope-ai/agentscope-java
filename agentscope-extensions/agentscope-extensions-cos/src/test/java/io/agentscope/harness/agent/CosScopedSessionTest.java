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
package io.agentscope.harness.agent;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.qcloud.cos.COSClient;
import com.qcloud.cos.exception.CosServiceException;
import com.qcloud.cos.model.COSObject;
import com.qcloud.cos.model.COSObjectInputStream;
import com.qcloud.cos.model.COSObjectSummary;
import com.qcloud.cos.model.DeleteObjectsRequest;
import com.qcloud.cos.model.GetObjectRequest;
import com.qcloud.cos.model.ListObjectsRequest;
import com.qcloud.cos.model.ObjectListing;
import com.qcloud.cos.model.ObjectMetadata;
import com.qcloud.cos.model.PutObjectRequest;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ObjectKeySessionContract;
import io.agentscope.extensions.cos.CosAgentStateStore;
import java.io.ByteArrayInputStream;
import org.apache.http.client.methods.HttpGet;

class CosScopedSessionTest extends ObjectKeySessionContract {
    private final COSClient sdk = mock(COSClient.class);

    CosScopedSessionTest() {
        super(1024);
    }

    @Override
    protected CosAgentStateStore raw() {
        return CosAgentStateStore.builder()
                .cosClient(sdk)
                .bucketName("test-bucket")
                .keyPrefix(prefix)
                .build();
    }

    @Override
    protected AgentStateStore reopen() {
        return AgentScopedStateStore.scope(raw(), "agent");
    }

    @Override
    protected void stubBucket() {
        when(sdk.putObject(any(PutObjectRequest.class)))
                .thenAnswer(
                        call -> {
                            PutObjectRequest req = call.getArgument(0);
                            put(req.getKey(), req.getInputStream());
                            return null;
                        });
        when(sdk.getObjectMetadata(anyString(), anyString()))
                .thenAnswer(
                        call -> {
                            if (objects.containsKey(call.<String>getArgument(1)))
                                return new ObjectMetadata();
                            var missing = new CosServiceException("missing");
                            missing.setStatusCode(404);
                            throw missing;
                        });
        when(sdk.getObject(any(GetObjectRequest.class)))
                .thenAnswer(
                        call -> {
                            gets++;
                            GetObjectRequest req = call.getArgument(0);
                            var obj = new COSObject();
                            obj.setObjectContent(
                                    new COSObjectInputStream(
                                            new ByteArrayInputStream(objects.get(req.getKey())),
                                            mock(HttpGet.class)));
                            return obj;
                        });
        when(sdk.listObjects(any(ListObjectsRequest.class)))
                .thenAnswer(
                        call -> {
                            ListObjectsRequest req = call.getArgument(0);
                            var result = new ObjectListing();
                            objects.keySet().stream()
                                    .filter(key -> key.startsWith(req.getPrefix()))
                                    .forEach(
                                            key -> {
                                                var summary = new COSObjectSummary();
                                                summary.setKey(key);
                                                result.getObjectSummaries().add(summary);
                                            });
                            return result;
                        });
        when(sdk.deleteObjects(any(DeleteObjectsRequest.class)))
                .thenAnswer(
                        call -> {
                            DeleteObjectsRequest req = call.getArgument(0);
                            req.getKeys().forEach(key -> objects.remove(key.getKey()));
                            return null;
                        });
    }
}
