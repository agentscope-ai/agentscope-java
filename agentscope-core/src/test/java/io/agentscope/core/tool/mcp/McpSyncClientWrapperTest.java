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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.Version;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.Disposable;

class McpSyncClientWrapperTest {

    private McpSyncClient mockClient;
    private McpSyncClientWrapper wrapper;

    @BeforeEach
    void setUp() {
        mockClient = mock(McpSyncClient.class);
        wrapper = new McpSyncClientWrapper("test-sync-client", mockClient);
    }

    @Test
    void testConstructor() {
        assertNotNull(wrapper);
        assertEquals("test-sync-client", wrapper.getName());
        assertFalse(wrapper.isInitialized());
    }

    @Test
    void testInitialize_Success() {
        // Mock initialization with correct constructors
        McpSchema.Implementation serverInfo =
                McpSchema.Implementation.builder("TestServer", Version.VERSION)
                        .title("Test Server")
                        .build();
        McpSchema.InitializeResult initResult =
                new McpSchema.InitializeResult(
                        "1.0",
                        McpSchema.ServerCapabilities.builder().build(),
                        serverInfo,
                        null,
                        null);

        McpSchema.Tool tool1 =
                McpSchema.Tool.builder("tool1", Map.of("type", "object"))
                        .description("First tool")
                        .build();
        McpSchema.Tool tool2 =
                McpSchema.Tool.builder("tool2", Map.of("type", "object"))
                        .description("Second tool")
                        .build();
        McpSchema.ListToolsResult toolsResult =
                new McpSchema.ListToolsResult(List.of(tool1, tool2), null);

        when(mockClient.initialize()).thenReturn(initResult);
        when(mockClient.listTools()).thenReturn(toolsResult);

        // Execute
        wrapper.initialize().block();

        // Verify
        assertTrue(wrapper.isInitialized());
        assertEquals(2, wrapper.cachedTools.size());
        assertNotNull(wrapper.getCachedTool("tool1"));
        assertNotNull(wrapper.getCachedTool("tool2"));
    }

    @Test
    void testInitialize_AlreadyInitialized() {
        McpSchema.Implementation serverInfo =
                McpSchema.Implementation.builder("TestServer", Version.VERSION)
                        .title("Test Server")
                        .build();
        McpSchema.InitializeResult initResult =
                new McpSchema.InitializeResult(
                        "1.0",
                        McpSchema.ServerCapabilities.builder().build(),
                        serverInfo,
                        null,
                        null);
        McpSchema.ListToolsResult toolsResult =
                McpSchema.ListToolsResult.builder(List.of()).build();

        when(mockClient.initialize()).thenReturn(initResult);
        when(mockClient.listTools()).thenReturn(toolsResult);

        wrapper.initialize().block();
        assertTrue(wrapper.isInitialized());

        // Second initialization should complete without calling client
        wrapper.initialize().block();

        verify(mockClient, times(1)).initialize();
        verify(mockClient, times(1)).listTools();
    }

    @Test
    void testInitialize_Failure() {
        // Mock initialization failure
        when(mockClient.initialize()).thenThrow(new RuntimeException("Connection failed"));

        // Execute and expect error
        Exception exception =
                assertThrows(RuntimeException.class, () -> wrapper.initialize().block());

        assertEquals("Connection failed", exception.getMessage());
        assertFalse(wrapper.isInitialized());
    }

    @Test
    void testListTools_Success() {
        setupSuccessfulInitialization();
        wrapper.initialize().block();

        McpSchema.Tool tool =
                McpSchema.Tool.builder("test-tool", Map.of("type", "object"))
                        .description("Test tool")
                        .build();
        McpSchema.ListToolsResult toolsResult =
                McpSchema.ListToolsResult.builder(List.of(tool)).build();

        when(mockClient.listTools()).thenReturn(toolsResult);

        List<McpSchema.Tool> tools = wrapper.listTools().block();
        assertNotNull(tools);
        assertEquals(1, tools.size());
        assertEquals("test-tool", tools.get(0).name());
    }

    @Test
    void testListTools_NotInitialized() {
        Exception exception =
                assertThrows(IllegalStateException.class, () -> wrapper.listTools().block());

        assertTrue(exception.getMessage().contains("not initialized"));
    }

    @Test
    void testCallTool_Success() {
        setupSuccessfulInitialization();
        wrapper.initialize().block();

        Map<String, Object> args = new HashMap<>();
        args.put("param1", "value1");

        McpSchema.TextContent resultContent =
                McpSchema.TextContent.builder("Tool executed successfully").build();
        McpSchema.CallToolResult callResult =
                McpSchema.CallToolResult.builder()
                        .content(List.of(resultContent))
                        .isError(false)
                        .build();

        when(mockClient.callTool(any(McpSchema.CallToolRequest.class))).thenReturn(callResult);

        McpSchema.CallToolResult result = wrapper.callTool("test-tool", args).block();
        assertNotNull(result);
        assertFalse(Boolean.TRUE.equals(result.isError()));
        assertEquals(1, result.content().size());
    }

    @Test
    void testCallTool_ReturnsError() {
        setupSuccessfulInitialization();
        wrapper.initialize().block();

        McpSchema.TextContent errorContent =
                McpSchema.TextContent.builder("Tool execution failed").build();
        McpSchema.CallToolResult callResult =
                McpSchema.CallToolResult.builder()
                        .content(List.of(errorContent))
                        .isError(true)
                        .build();

        when(mockClient.callTool(any(McpSchema.CallToolRequest.class))).thenReturn(callResult);

        McpSchema.CallToolResult result = wrapper.callTool("test-tool", new HashMap<>()).block();
        assertNotNull(result);
        assertTrue(Boolean.TRUE.equals(result.isError()));
    }

    @Test
    void testCallTool_NotInitialized() {
        Exception exception =
                assertThrows(
                        IllegalStateException.class,
                        () -> wrapper.callTool("test-tool", new HashMap<>()).block());

        assertTrue(exception.getMessage().contains("not initialized"));
    }

    @Test
    void testCallTool_ThrowsException() {
        setupSuccessfulInitialization();
        wrapper.initialize().block();

        when(mockClient.callTool(any(McpSchema.CallToolRequest.class)))
                .thenThrow(new RuntimeException("Network error"));

        Exception exception =
                assertThrows(
                        RuntimeException.class,
                        () -> wrapper.callTool("test-tool", new HashMap<>()).block());

        assertEquals("Network error", exception.getMessage());
    }

    @Test
    void testGetCachedTool() {
        setupSuccessfulInitialization();
        wrapper.initialize().block();

        McpSchema.Tool cached = wrapper.getCachedTool("tool1");
        assertNotNull(cached);
        assertEquals("tool1", cached.name());

        assertNull(wrapper.getCachedTool("non-existent"));
    }

    @Test
    void testClose_Success() {
        setupSuccessfulInitialization();
        wrapper.initialize().block();
        assertTrue(wrapper.isInitialized());
        assertFalse(wrapper.cachedTools.isEmpty());

        wrapper.close();

        assertFalse(wrapper.isInitialized());
        assertTrue(wrapper.cachedTools.isEmpty());
        verify(mockClient, times(1)).closeGracefully();
    }

    @Test
    void testClose_GracefulCloseFails() {
        setupSuccessfulInitialization();
        wrapper.initialize().block();

        doThrow(new RuntimeException("Close failed")).when(mockClient).closeGracefully();

        wrapper.close();

        assertFalse(wrapper.isInitialized());
        assertTrue(wrapper.cachedTools.isEmpty());
        verify(mockClient, times(1)).closeGracefully();
        verify(mockClient, times(1)).close();
    }

    @Test
    void testClose_NullClient() {
        McpSyncClientWrapper nullWrapper = new McpSyncClientWrapper("null-client", null);

        nullWrapper.close();

        assertFalse(nullWrapper.isInitialized());
    }

    @Test
    void testClose_MultipleCallsSafe() {
        setupSuccessfulInitialization();
        wrapper.initialize().block();

        wrapper.close();
        wrapper.close();
        wrapper.close();

        assertFalse(wrapper.isInitialized());
        assertTrue(wrapper.cachedTools.isEmpty());
    }

    @Test
    void testCallTool_WithNullArguments() {
        setupSuccessfulInitialization();
        wrapper.initialize().block();

        McpSchema.TextContent resultContent = McpSchema.TextContent.builder("Success").build();
        McpSchema.CallToolResult callResult =
                McpSchema.CallToolResult.builder()
                        .content(List.of(resultContent))
                        .isError(false)
                        .build();

        when(mockClient.callTool(any(McpSchema.CallToolRequest.class))).thenReturn(callResult);

        McpSchema.CallToolResult result = wrapper.callTool("test-tool", null).block();
        assertNotNull(result);
        assertFalse(Boolean.TRUE.equals(result.isError()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void clearsTransportContextAfterSuccessOrFailure(boolean fail) {
        ThreadLocal<McpTransportContext> transportContext = new ThreadLocal<>();
        McpSyncClientWrapper scopedWrapper =
                new McpSyncClientWrapper("scoped", mockClient, List.of(), transportContext);
        scopedWrapper.initialized = true;
        McpTransportContext expected = McpTransportContext.create(Map.of("token", "alice"));
        RuntimeException failure = new RuntimeException("SDK call failed");
        McpSchema.CallToolResult result =
                McpSchema.CallToolResult.builder().content(List.of()).build();
        when(mockClient.callTool(any(McpSchema.CallToolRequest.class)))
                .thenAnswer(
                        invocation -> {
                            assertSame(expected, transportContext.get());
                            assertTrue(
                                    Thread.currentThread().getName().startsWith("boundedElastic-"));
                            if (fail) {
                                throw failure;
                            }
                            return result;
                        });

        var call =
                scopedWrapper
                        .callTool("echo", Map.of())
                        .contextWrite(ctx -> ctx.put(McpTransportContext.KEY, expected))
                        .doOnSuccess(value -> assertNull(transportContext.get()))
                        .doOnError(error -> assertNull(transportContext.get()));
        if (fail) {
            assertSame(
                    failure,
                    assertThrows(RuntimeException.class, () -> call.block(Duration.ofSeconds(5))));
        } else {
            assertSame(result, call.block(Duration.ofSeconds(5)));
        }
    }

    @Test
    void clearsTransportContextWhenCancelledBlockingCallReturns() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch cleared = new CountDownLatch(1);
        AtomicBoolean removed = new AtomicBoolean();
        ThreadLocal<McpTransportContext> transportContext =
                new ThreadLocal<>() {
                    @Override
                    public void remove() {
                        super.remove();
                        removed.set(get() == null);
                        cleared.countDown();
                    }
                };
        McpSyncClientWrapper scopedWrapper =
                new McpSyncClientWrapper("scoped", mockClient, List.of(), transportContext);
        scopedWrapper.initialized = true;
        McpTransportContext expected = McpTransportContext.create(Map.of("token", "alice"));
        CountDownLatch waiting = new CountDownLatch(1);
        when(mockClient.callTool(any(McpSchema.CallToolRequest.class)))
                .thenAnswer(
                        invocation -> {
                            assertSame(expected, transportContext.get());
                            entered.countDown();
                            try {
                                waiting.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            return McpSchema.CallToolResult.builder().content(List.of()).build();
                        });

        Disposable subscription =
                scopedWrapper
                        .callTool("echo", Map.of())
                        .contextWrite(ctx -> ctx.put(McpTransportContext.KEY, expected))
                        .subscribe();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            subscription.dispose();
            assertTrue(cleared.await(5, TimeUnit.SECONDS));
            assertTrue(removed.get());
        } finally {
            subscription.dispose();
            waiting.countDown();
        }
    }

    private void setupSuccessfulInitialization() {
        McpSchema.Implementation serverInfo =
                McpSchema.Implementation.builder("TestServer", Version.VERSION)
                        .title("Test Server")
                        .build();
        McpSchema.InitializeResult initResult =
                new McpSchema.InitializeResult(
                        "1.0",
                        McpSchema.ServerCapabilities.builder().build(),
                        serverInfo,
                        null,
                        null);

        McpSchema.Tool tool1 =
                McpSchema.Tool.builder("tool1", Map.of("type", "object"))
                        .description("First tool")
                        .build();
        McpSchema.ListToolsResult toolsResult =
                McpSchema.ListToolsResult.builder(List.of(tool1)).build();

        when(mockClient.initialize()).thenReturn(initResult);
        when(mockClient.listTools()).thenReturn(toolsResult);
    }
}
