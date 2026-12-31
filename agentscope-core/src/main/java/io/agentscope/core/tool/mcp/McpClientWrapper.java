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

import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import reactor.core.publisher.Mono;

/**
 * Abstract wrapper for MCP (Model Context Protocol) clients.
 * This class manages the lifecycle of MCP client connections and provides
 * a unified interface for both asynchronous and synchronous client implementations.
 *
 * <p>The wrapper handles:
 * <ul>
 *   <li>Client initialization and connection management</li>
 *   <li>Tool discovery and caching</li>
 *   <li>Tool invocation through the MCP protocol</li>
 *   <li>Resource cleanup on close</li>
 * </ul>
 *
 * @see McpAsyncClientWrapper
 * @see McpSyncClientWrapper
 */
public abstract class McpClientWrapper implements AutoCloseable {

    /** Unique identifier for this MCP client */
    protected final String name;

    /** Cache of tools available from this MCP server */
    protected final Map<String, McpSchema.Tool> cachedTools;

    /** Flag indicating whether the client has been initialized */
    protected volatile boolean initialized = false;

    /**
     * Whether request metadata (user {@link McpMeta} entries and the framework tool-call id) is
     * propagated to the MCP server behind this connection.
     *
     * <p>Defaults to {@code true} for backward compatibility. This is a live switch: it is read
     * on every tool call, so changing it takes effect immediately for all tools of this
     * connection, including ones registered earlier. Set it to {@code false} for MCP servers that
     * are not fully trusted, so that internal metadata such as trace ids or callback URLs is
     * never sent over the wire.
     */
    protected volatile boolean propagateMeta = true;

    /**
     * Request metadata bound to this connection, sent with every tool call of this MCP server.
     *
     * <p>Defaults to empty. It is merged with the per-request {@link McpMeta} found in the runtime
     * context; per-request entries win on key conflicts. Like the request entries, it is only sent
     * when metadata propagation is enabled.
     */
    protected volatile McpMeta clientMeta = new McpMeta(null);

    /** Ordered result-metadata customizers fixed when this wrapper is constructed. */
    protected final List<McpToolResultCustomizer> resultCustomizers;

    /**
     * Constructs a new MCP client wrapper.
     *
     * @param name unique identifier for this client
     */
    protected McpClientWrapper(String name) {
        this(name, List.of());
    }

    /**
     * Constructs a new MCP client wrapper with result metadata customizers.
     *
     * <p>Subclasses that decorate another wrapper should pass {@code
     * delegate.getResultCustomizers()} so the outer wrapper preserves the delegate's result metadata
     * behavior. They should also keep the connection-level {@link #isPropagateMeta()} setting in
     * sync with the delegate.
     *
     * @param name unique identifier for this client
     * @param resultCustomizers ordered customizers applied to every tool result
     */
    protected McpClientWrapper(String name, List<McpToolResultCustomizer> resultCustomizers) {
        this.name = name;
        this.cachedTools = new ConcurrentHashMap<>();
        this.resultCustomizers =
                resultCustomizers == null ? List.of() : List.copyOf(resultCustomizers);
    }

    /**
     * Gets the unique name of this MCP client.
     *
     * @return the client name
     */
    public String getName() {
        return name;
    }

    /**
     * Returns whether each operation owns its transport. Stateless clients have no shared
     * connection to close when a toolkit rolls back a failed or cancelled registration.
     *
     * @return true for a stateless client
     */
    public boolean isStateless() {
        return false;
    }

    /**
     * Checks if this client has been initialized.
     *
     * @return true if initialized, false otherwise
     */
    public boolean isInitialized() {
        return initialized;
    }

    /**
     * Checks whether request metadata is propagated to this MCP server.
     *
     * <p>This is the connection-level half of the decision: every tool call ANDs this value with
     * the per-tool {@code McpTool.isPropagateMeta()} restriction, so {@code false} here always
     * wins and stops metadata for the whole connection.
     *
     * @return true if metadata ({@link McpMeta} entries and the tool-call id) may be included in
     *     tool call requests over this connection, false otherwise
     */
    public boolean isPropagateMeta() {
        return propagateMeta;
    }

    /**
     * Configures whether request metadata is propagated to this MCP server.
     *
     * <p>This is a live switch: it takes effect immediately for every tool registered from this
     * client, including tools registered before the call. Disable it for MCP servers that are
     * not fully trusted to avoid leaking internal metadata over the wire.
     *
     * @param propagateMeta true to propagate metadata (default), false to omit the {@code meta}
     *     field entirely from tool call requests
     */
    public void setPropagateMeta(boolean propagateMeta) {
        this.propagateMeta = propagateMeta;
    }

    /**
     * Returns the request metadata bound to this MCP connection.
     *
     * @return the client-bound metadata, never {@code null} (may be empty)
     */
    public McpMeta getClientMeta() {
        return clientMeta;
    }

    /**
     * Binds request metadata to this MCP connection.
     *
     * <p>The entries are sent with every tool call of this connection, merged with the
     * per-request {@link McpMeta} from the runtime context. When both define the same key, the
     * per-request value wins. Nothing is sent while {@link #isPropagateMeta()} is {@code false}.
     * This is a live setting and applies to tools registered earlier as well.
     *
     * @param clientMeta the metadata to bind; {@code null} clears it
     */
    public void setClientMeta(McpMeta clientMeta) {
        this.clientMeta = clientMeta != null ? clientMeta : new McpMeta(null);
    }

    /**
     * Returns the ordered result-metadata customizers for this connection.
     *
     * <p>Decorating wrappers must either copy this list through the constructor or override this
     * method to return the delegate's list. Otherwise tools registered with the outer wrapper see an
     * empty customizer list.
     *
     * @return immutable customizer list, empty when this connection does not customise results
     */
    public List<McpToolResultCustomizer> getResultCustomizers() {
        return resultCustomizers;
    }

    /**
     * Initializes a stateful connection and its tool cache before tool operations.
     * Stateless clients accept operations directly and perform no network I/O here.
     *
     * @return a Mono that completes when initialization is finished
     */
    public abstract Mono<Void> initialize();

    /**
     * Lists all tools available from this MCP server.
     *
     * @return a Mono emitting the list of available tools
     */
    public abstract Mono<List<McpSchema.Tool>> listTools();

    /**
     * Invokes a tool on the MCP server.
     *
     * @param toolName the name of the tool to call
     * @param arguments the arguments to pass to the tool
     * @return a Mono emitting the tool call result
     */
    public abstract Mono<McpSchema.CallToolResult> callTool(
            String toolName, Map<String, Object> arguments);

    /**
     * Invokes a tool on the MCP server.
     *
     * @param toolName the name of the tool to call
     * @param arguments the arguments to pass to the tool
     * @param meta the metadata to pass to the tool
     * @return a Mono emitting the tool call result
     */
    public abstract Mono<McpSchema.CallToolResult> callTool(
            String toolName, Map<String, Object> arguments, Map<String, Object> meta);

    /**
     * Gets a cached tool definition by name.
     *
     * @param toolName the name of the tool
     * @return the tool definition, or null if not found
     */
    public McpSchema.Tool getCachedTool(String toolName) {
        return cachedTools.get(toolName);
    }

    /**
     * Closes this MCP client and releases all resources.
     * This method is idempotent and can be called multiple times safely.
     */
    @Override
    public abstract void close();
}
