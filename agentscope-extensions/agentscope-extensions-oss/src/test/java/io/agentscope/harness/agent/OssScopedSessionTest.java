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

import com.aliyun.oss.OSS;
import com.aliyun.oss.model.DeleteObjectsRequest;
import com.aliyun.oss.model.ListObjectsV2Request;
import com.aliyun.oss.model.ListObjectsV2Result;
import com.aliyun.oss.model.OSSObject;
import com.aliyun.oss.model.OSSObjectSummary;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ObjectKeySessionContract;
import io.agentscope.extensions.oss.OssAgentStateStore;
import java.io.ByteArrayInputStream;
import java.io.InputStream;

class OssScopedSessionTest extends ObjectKeySessionContract {
    private final OSS sdk = mock(OSS.class);

    OssScopedSessionTest() {
        super(1023);
    }

    @Override
    protected OssAgentStateStore raw() {
        return OssAgentStateStore.builder()
                .ossClient(sdk)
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
        when(sdk.putObject(anyString(), anyString(), any(InputStream.class)))
                .thenAnswer(
                        call -> {
                            put(call.getArgument(1), call.getArgument(2));
                            return null;
                        });
        when(sdk.doesObjectExist(anyString(), anyString()))
                .thenAnswer(call -> objects.containsKey(call.<String>getArgument(1)));
        when(sdk.getObject(anyString(), anyString()))
                .thenAnswer(
                        call -> {
                            gets++;
                            var obj = new OSSObject();
                            obj.setObjectContent(
                                    new ByteArrayInputStream(
                                            objects.get(call.<String>getArgument(1))));
                            return obj;
                        });
        when(sdk.listObjectsV2(any(ListObjectsV2Request.class)))
                .thenAnswer(
                        call -> {
                            ListObjectsV2Request req = call.getArgument(0);
                            var result = new ListObjectsV2Result();
                            objects.keySet().stream()
                                    .filter(key -> key.startsWith(req.getPrefix()))
                                    .forEach(
                                            key -> {
                                                var summary = new OSSObjectSummary();
                                                summary.setKey(key);
                                                result.getObjectSummaries().add(summary);
                                            });
                            return result;
                        });
        when(sdk.deleteObjects(any(DeleteObjectsRequest.class)))
                .thenAnswer(
                        call -> {
                            DeleteObjectsRequest req = call.getArgument(0);
                            req.getKeys().forEach(objects::remove);
                            return null;
                        });
    }
}
