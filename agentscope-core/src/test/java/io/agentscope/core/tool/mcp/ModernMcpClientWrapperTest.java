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
package io.agentscope.core.tool.mcp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import io.modelcontextprotocol.modern.client.McpAsyncClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.StdioMcpClientTransport;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ModernMcpClientWrapperTest {

    @Test
    void syncCloseClosesOwnedTransportOnce() {
        McpSyncClient client = mock(McpSyncClient.class);
        StdioMcpClientTransport transport = mock(StdioMcpClientTransport.class);
        ModernMcpSyncClientWrapper wrapper =
                new ModernMcpSyncClientWrapper("sync", client, transport, List.of());

        wrapper.close();
        wrapper.close();

        verify(transport, times(1)).close();
        assertFalse(wrapper.isInitialized());
    }

    @Test
    void asyncCloseClosesOwnedTransportOnce() {
        McpAsyncClient client = mock(McpAsyncClient.class);
        StdioMcpClientTransport transport = mock(StdioMcpClientTransport.class);
        ModernMcpAsyncClientWrapper wrapper =
                new ModernMcpAsyncClientWrapper("async", client, transport, List.of());

        wrapper.close();
        wrapper.close();

        verify(transport, times(1)).close();
        assertFalse(wrapper.isInitialized());
    }

    @Test
    void callsRequireToolDiscovery() {
        McpSyncClient syncClient = mock(McpSyncClient.class);
        ModernMcpSyncClientWrapper sync =
                new ModernMcpSyncClientWrapper(
                        "sync", syncClient, mock(StdioMcpClientTransport.class), List.of());
        McpAsyncClient asyncClient = mock(McpAsyncClient.class);
        ModernMcpAsyncClientWrapper async =
                new ModernMcpAsyncClientWrapper(
                        "async", asyncClient, mock(StdioMcpClientTransport.class), List.of());

        assertThrows(IllegalStateException.class, () -> sync.listTools().block());
        assertThrows(IllegalStateException.class, () -> sync.callTool("echo", Map.of()).block());
        assertThrows(IllegalStateException.class, () -> async.listTools().block());
        assertThrows(IllegalStateException.class, () -> async.callTool("echo", Map.of()).block());
        verifyNoInteractions(syncClient, asyncClient);
    }
}
