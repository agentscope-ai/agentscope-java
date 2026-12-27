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

package io.agentscope.core.a2a.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.a2a.server.card.ConfigurableAgentCard;
import io.agentscope.core.a2a.server.executor.AgentExecuteProperties;
import io.agentscope.core.a2a.server.executor.runner.AgentRunner;
import io.agentscope.core.a2a.server.registry.AgentRegistry;
import io.agentscope.core.a2a.server.request.AgentScopeA2aRequestHandler;
import io.agentscope.core.a2a.server.transport.DeploymentProperties;
import io.agentscope.core.a2a.server.transport.TransportProperties;
import io.agentscope.core.a2a.server.transport.TransportWrapper;
import io.agentscope.core.a2a.server.transport.TransportWrapperBuilder;
import io.agentscope.core.a2a.server.transport.jsonrpc.JsonRpcTransportWrapper;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.a2aproject.sdk.compat03.json.JsonUtil_v0_3;
import org.a2aproject.sdk.compat03.spec.AgentCard_v0_3;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.server.events.InMemoryQueueManager;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.QueueManager;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.PushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.HTTPAuthSecurityScheme;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TransportProtocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for Builder of AgentScopeA2aServer.
 *
 * <p>Tests cover:
 * <ul>
 *   <li>AgentScopeA2aServer Builder pattern functionality</li>
 *   <li>Server creation with various configurations by Builder</li>
 *   <li>AgentScopeA2aServer Builder method chaining</li>
 *   <li>Error handling for invalid configurations</li>
 * </ul>
 *
 * <p>In this Unit test, will only test to build AgentScopeA2aServer, about Unit test for using
 * AgentScopeA2aServer, see other tests.
 */
@DisplayName("AgentScopeA2aServer Builder Tests")
class AgentScopeA2aServerTest {

    private ReActAgent.Builder agentBuilder;
    private AgentRunner agentRunner;
    private TransportProperties transportProperties;
    private DeploymentProperties deploymentProperties;

    private final List<AgentScopeA2aServer> servers = new ArrayList<>();

    /** Registers a server so that it is closed after the test, whatever the outcome. */
    private AgentScopeA2aServer track(AgentScopeA2aServer server) {
        servers.add(server);
        return server;
    }

    @AfterEach
    void closeServers() {
        servers.forEach(AgentScopeA2aServer::close);
    }

    @BeforeEach
    void setUp() {
        agentBuilder = mock(ReActAgent.Builder.class);
        ReActAgent reActAgent = mock(ReActAgent.class);
        agentRunner = mock(AgentRunner.class);
        transportProperties = mock(TransportProperties.class);
        deploymentProperties = mock(DeploymentProperties.class);

        lenient()
                .when(transportProperties.transportType())
                .thenReturn(TransportProtocol.JSONRPC.asString());
        lenient().when(agentBuilder.build()).thenReturn(reActAgent);
        lenient().when(reActAgent.getName()).thenReturn("unit test agent");
        lenient().when(reActAgent.getDescription()).thenReturn("unit test description");
        lenient().when(agentRunner.getAgentName()).thenReturn("unit test agent");
        lenient().when(agentRunner.getAgentDescription()).thenReturn("unit test description");
    }

    @Nested
    @DisplayName("Builder Creation Tests")
    class BuilderCreationTests {

        @Test
        @DisplayName("Should create builder instance from ReActAgent.Builder")
        void testBuilderCreationFromReActAgentBuilder() {
            when(deploymentProperties.host()).thenReturn("localhost");
            when(deploymentProperties.port()).thenReturn(8080);
            AgentScopeA2aServer.Builder builder = AgentScopeA2aServer.builder(agentBuilder);
            assertNotNull(builder);
            AgentScopeA2aServer server =
                    track(builder.deploymentProperties(deploymentProperties).build());
            assertNotNull(server);
        }

        @Test
        @DisplayName("Should create builder instance from AgentRunner")
        void testBuilderCreationFromAgentRunner() {
            when(deploymentProperties.host()).thenReturn("localhost");
            when(deploymentProperties.port()).thenReturn(8080);
            AgentScopeA2aServer.Builder builder = AgentScopeA2aServer.builder(agentRunner);
            assertNotNull(builder);
            AgentScopeA2aServer server =
                    track(builder.deploymentProperties(deploymentProperties).build());
            assertNotNull(server);
        }

        @Test
        @DisplayName("Should build server with required parameters from AgentRunner")
        void testBuildServerWithRequiredParametersFromAgentRunner() {
            when(deploymentProperties.host()).thenReturn("localhost");
            when(deploymentProperties.port()).thenReturn(8080);

            AgentScopeA2aServer server =
                    track(
                            AgentScopeA2aServer.builder(agentRunner)
                                    .deploymentProperties(deploymentProperties)
                                    .build());

            assertNotNull(server);
        }

        @Test
        @DisplayName("Should throw exception when AgentRunner is missing")
        void testBuildWithoutAgentRunner() {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> AgentScopeA2aServer.builder((AgentRunner) null).build());
        }
    }

    @Nested
    @DisplayName("Builder Configuration Tests")
    class BuilderConfigurationTests {

        @Test
        @DisplayName("Should set agent card")
        void testAgentCard() throws Exception {
            ConfigurableAgentCard configurableAgentCard =
                    new ConfigurableAgentCard.Builder().build();

            AgentScopeA2aServer.Builder builder =
                    AgentScopeA2aServer.builder(agentRunner)
                            .deploymentProperties(deploymentProperties);
            ;
            AgentScopeA2aServer.Builder result = builder.agentCard(configurableAgentCard);

            assertSame(builder, result);
            assertNotNull(track(builder.build()).getAgentCard());
        }

        @Test
        @DisplayName("Should serve the agent card as JSON written by the A2A SDK")
        void testAgentCardJson() throws Exception {
            AgentScopeA2aServer server =
                    AgentScopeA2aServer.builder(agentRunner)
                            .deploymentProperties(deploymentProperties)
                            .build();

            assertEquals(
                    server.getAgentCard(),
                    JsonUtil.fromJson(server.getAgentCardJson(), AgentCard.class));
        }

        @Test
        void servesOneCardForBothJsonRpcVersions() throws Exception {
            String url = "https://public.example/agent";
            ConfigurableAgentCard config =
                    new ConfigurableAgentCard.Builder()
                            .preferredTransport("HTTP+JSON")
                            .url("https://public.example/rest")
                            .additionalInterfaces(List.of(new AgentInterface("JSONRPC", url)))
                            .version("7.4")
                            .build();
            AgentScopeA2aServer server =
                    track(
                            AgentScopeA2aServer.builder(agentRunner)
                                    .deploymentProperties(deploymentProperties)
                                    .agentCard(config)
                                    .build());
            String body = server.getAgentCardJson();
            assertEquals("0.3.0", JsonUtil.fromJson(body, Map.class).get("protocolVersion"));
            AgentCard_v0_3 legacy = JsonUtil_v0_3.fromJson(body, AgentCard_v0_3.class);
            assertEquals(url, legacy.url());
            assertEquals("JSONRPC", legacy.preferredTransport());
            assertEquals("0.3.0", legacy.protocolVersion());
            assertEquals("7.4", legacy.version());
            assertTrue(legacy.capabilities().streaming());

            AgentCard current = JsonUtil.fromJson(body, AgentCard.class);
            assertEquals(server.getAgentCard(), current);
            assertEquals(
                    List.of(
                            new AgentInterface("HTTP+JSON", "https://public.example/rest"),
                            new AgentInterface("JSONRPC", url)),
                    current.supportedInterfaces());
        }

        @Test
        void doesNotPublishLegacyUrlForAProtectedCard() throws Exception {
            ConfigurableAgentCard config =
                    new ConfigurableAgentCard.Builder()
                            .securitySchemes(
                                    Map.of(
                                            "auth",
                                            new HTTPAuthSecurityScheme(null, "bearer", null)))
                            .security(List.of(Map.of("auth", List.of())))
                            .build();
            AgentScopeA2aServer server =
                    track(
                            AgentScopeA2aServer.builder(agentRunner)
                                    .deploymentProperties(deploymentProperties)
                                    .agentCard(config)
                                    .build());
            assertNull(server.getAgentCard().url());
            assertEquals(JsonUtil.toJson(server.getAgentCard()), server.getAgentCardJson());
        }

        @Test
        void doesNotPublishTenantOrOtherBindingsAsLegacyJsonRpc() throws Exception {
            ConfigurableAgentCard config =
                    new ConfigurableAgentCard.Builder()
                            .additionalInterfaces(
                                    List.of(
                                            new AgentInterface(
                                                    "HTTP+JSON", "https://public.example/rest"),
                                            new AgentInterface(
                                                    "JSONRPC",
                                                    "https://public.example/future",
                                                    null,
                                                    "2.0"),
                                            new AgentInterface(
                                                    "JSONRPC",
                                                    "https://public.example/rpc",
                                                    "tenant")))
                            .build();
            AgentScopeA2aServer server =
                    track(
                            AgentScopeA2aServer.builder(agentRunner)
                                    .deploymentProperties(deploymentProperties)
                                    .agentCard(config)
                                    .build());
            assertNull(server.getAgentCard().url());
            assertEquals(JsonUtil.toJson(server.getAgentCard()), server.getAgentCardJson());
        }

        @Test
        void doesNotPublishLegacyUrlWithoutTheJsonRpcTransport() throws Exception {
            ConfigurableAgentCard config =
                    new ConfigurableAgentCard.Builder()
                            .preferredTransport("JSONRPC")
                            .url("https://public.example/agent")
                            .build();
            AgentScopeA2aServer server =
                    track(
                            AgentScopeA2aServer.builder(agentRunner)
                                    .withTransport(
                                            TransportProperties.builder("MOCK_SUCCESS").build())
                                    .agentCard(config)
                                    .build());
            assertNull(server.getAgentCard().url());
            assertEquals(JsonUtil.toJson(server.getAgentCard()), server.getAgentCardJson());
        }

        @Test
        @DisplayName("Should add supported transport")
        void testWithTransport() throws Exception {
            AgentScopeA2aServer.Builder builder = AgentScopeA2aServer.builder(agentRunner);
            AgentScopeA2aServer.Builder result = builder.withTransport(transportProperties);

            assertSame(builder, result);
            assertNotNull(track(builder.build()));
        }

        @Test
        @DisplayName("Should set task store")
        void testTaskStore() throws Exception {
            TaskStore taskStore = mock(TaskStore.class);

            AgentScopeA2aServer.Builder builder =
                    AgentScopeA2aServer.builder(agentRunner)
                            .deploymentProperties(deploymentProperties);
            ;
            AgentScopeA2aServer.Builder result = builder.taskStore(taskStore);

            assertSame(builder, result);
            assertNotNull(track(builder.build()));
        }

        @Test
        @DisplayName("Should set queue manager")
        void testQueueManager() throws Exception {
            QueueManager queueManager = mock(QueueManager.class);

            AgentScopeA2aServer.Builder builder =
                    AgentScopeA2aServer.builder(agentRunner)
                            .deploymentProperties(deploymentProperties);
            ;
            AgentScopeA2aServer.Builder result = builder.queueManager(queueManager);

            assertSame(builder, result);
            builder.mainEventBus(new MainEventBus());
            assertNotNull(track(builder.build()));
        }

        @Test
        @DisplayName("Should set push notification config store")
        void testPushConfigStore() throws Exception {
            PushNotificationConfigStore pushConfigStore = mock(PushNotificationConfigStore.class);

            AgentScopeA2aServer.Builder builder =
                    AgentScopeA2aServer.builder(agentRunner)
                            .deploymentProperties(deploymentProperties);
            ;
            AgentScopeA2aServer.Builder result = builder.pushConfigStore(pushConfigStore);

            assertSame(builder, result);
            assertNotNull(track(builder.build()));
        }

        @Test
        @DisplayName("Should set push notification sender")
        void testPushSender() throws Exception {
            PushNotificationSender pushSender = mock(PushNotificationSender.class);

            AgentScopeA2aServer.Builder builder =
                    AgentScopeA2aServer.builder(agentRunner)
                            .deploymentProperties(deploymentProperties);
            ;
            AgentScopeA2aServer.Builder result = builder.pushSender(pushSender);

            assertSame(builder, result);
            assertNotNull(track(builder.build()));
        }

        @Test
        @DisplayName("Should set executor")
        void testExecutor() throws Exception {
            Executor executor = mock(Executor.class);

            AgentScopeA2aServer.Builder builder =
                    AgentScopeA2aServer.builder(agentRunner)
                            .deploymentProperties(deploymentProperties);
            AgentScopeA2aServer.Builder result = builder.executor(executor);

            assertSame(builder, result);
            assertNotNull(track(builder.build()));
        }

        @Test
        @DisplayName("Should set deployment properties")
        void testDeploymentProperties() throws Exception {
            AgentScopeA2aServer.Builder builder = AgentScopeA2aServer.builder(agentRunner);
            AgentScopeA2aServer.Builder result = builder.deploymentProperties(deploymentProperties);

            assertSame(builder, result);
            assertNotNull(track(builder.build()));
        }

        @Test
        @DisplayName("Should set deployment properties with port only")
        void testDeploymentPropertiesWithSingleArg() throws Exception {
            AgentScopeA2aServer.Builder builder = AgentScopeA2aServer.builder(agentRunner);
            AgentScopeA2aServer.Builder result = builder.deploymentProperties(8080);

            assertSame(builder, result);
            assertNotNull(track(builder.build()));
        }

        @Test
        @DisplayName("Should add agent registry")
        void testWithAgentRegistry() throws Exception {
            AgentRegistry agentRegistry = mock(AgentRegistry.class);

            AgentScopeA2aServer.Builder builder =
                    AgentScopeA2aServer.builder(agentRunner)
                            .deploymentProperties(deploymentProperties);
            AgentScopeA2aServer.Builder result = builder.withAgentRegistry(agentRegistry);

            assertSame(builder, result);
            track(builder.build()).postEndpointReady();
            verify(agentRegistry).register(any(), any());
        }
    }

    @Nested
    @DisplayName("Builder Method Chaining Tests")
    class BuilderMethodChainingTests {

        @Test
        @DisplayName("Should support builder method chaining")
        void testBuilderMethodChaining() throws Exception {
            ConfigurableAgentCard configurableAgentCard =
                    new ConfigurableAgentCard.Builder().build();
            TaskStore taskStore = mock(TaskStore.class);
            QueueManager queueManager = mock(QueueManager.class);
            PushNotificationConfigStore pushConfigStore = mock(PushNotificationConfigStore.class);
            PushNotificationSender pushSender = mock(PushNotificationSender.class);
            Executor executor = mock(Executor.class);
            AgentRegistry agentRegistry = mock(AgentRegistry.class);

            AgentScopeA2aServer.Builder builder = AgentScopeA2aServer.builder(agentRunner);
            AgentScopeA2aServer.Builder result =
                    builder.agentCard(configurableAgentCard)
                            .withTransport(transportProperties)
                            .taskStore(taskStore)
                            .queueManager(queueManager)
                            .pushConfigStore(pushConfigStore)
                            .pushSender(pushSender)
                            .executor(executor)
                            .deploymentProperties(deploymentProperties)
                            .agentExecuteProperties(AgentExecuteProperties.builder().build())
                            .withAgentRegistry(agentRegistry);

            assertNotNull(result);
            assertSame(builder, result);
        }
    }

    @Nested
    @DisplayName("Lifecycle Tests")
    class LifecycleTests {

        @BeforeEach
        void setUpDeployment() {
            when(deploymentProperties.host()).thenReturn("localhost");
            when(deploymentProperties.port()).thenReturn(8080);
        }

        @Test
        @DisplayName("Should stop the threads of its request handler on close")
        void testCloseStopsRequestHandlerThreads() {
            long before = processorThreads();
            AgentScopeA2aServer server =
                    AgentScopeA2aServer.builder(agentRunner)
                            .deploymentProperties(deploymentProperties)
                            .build();
            assertEquals(before + 1, processorThreads());

            server.close();

            assertEquals(before, processorThreads());
        }

        @Test
        @DisplayName("Should not leave threads behind when the build fails")
        void testFailedBuildLeavesNoThreads() {
            long before = processorThreads();

            assertThrows(
                    IllegalArgumentException.class,
                    () -> AgentScopeA2aServer.builder(agentRunner).build());

            assertEquals(before, processorThreads());
        }

        @Test
        @DisplayName("Should process the events of a custom queue manager")
        void testCustomQueueManagerEventsAreProcessed() throws Exception {
            InMemoryTaskStore taskStore = new InMemoryTaskStore();
            MainEventBus mainEventBus = new MainEventBus();
            InMemoryQueueManager queueManager = new InMemoryQueueManager(taskStore, mainEventBus);
            AgentScopeA2aServer server =
                    AgentScopeA2aServer.builder(agentRunner)
                            .taskStore(taskStore)
                            .mainEventBus(mainEventBus)
                            .queueManager(queueManager)
                            .deploymentProperties(deploymentProperties)
                            .build();
            try {
                queueManager
                        .createOrTap("task-1")
                        .enqueueEvent(
                                Task.builder()
                                        .id("task-1")
                                        .contextId("context-1")
                                        .status(new TaskStatus(TaskState.TASK_STATE_WORKING))
                                        .build());

                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (null == taskStore.get("task-1") && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertNotNull(taskStore.get("task-1"), "the event was not processed");
            } finally {
                server.close();
            }
        }

        private long processorThreads() {
            return Thread.getAllStackTraces().keySet().stream()
                    .filter(t -> t.isAlive() && "MainEventBusProcessor".equals(t.getName()))
                    .count();
        }
    }

    @Nested
    @DisplayName("Builder With Transports Tests")
    class BuilderWithTransportsTests {

        @Test
        @DisplayName("Should build transport wrapper with success")
        void testBuildTransportWrapperWithSuccess() throws Exception {
            AgentScopeA2aServer.Builder builder = AgentScopeA2aServer.builder(agentRunner);
            TransportProperties transportProperties =
                    TransportProperties.builder("MOCK_SUCCESS").build();
            builder.withTransport(transportProperties);
            AgentScopeA2aServer agentScopeA2aServer = track(builder.build());
            assertNotNull(
                    agentScopeA2aServer.getTransportWrapper(
                            "MOCK_SUCCESS", TransportWrapper.class));
        }

        @Test
        @DisplayName("Should build transport wrapper with success but get with error type")
        void testBuildTransportWrapperWithSuccessButGetWithErrorType() throws Exception {
            AgentScopeA2aServer.Builder builder = AgentScopeA2aServer.builder(agentRunner);
            TransportProperties transportProperties =
                    TransportProperties.builder("MOCK_SUCCESS").build();
            builder.withTransport(transportProperties);
            AgentScopeA2aServer agentScopeA2aServer = track(builder.build());
            assertThrows(
                    ClassCastException.class,
                    () ->
                            agentScopeA2aServer.getTransportWrapper(
                                    "MOCK_SUCCESS", JsonRpcTransportWrapper.class));
        }

        @Test
        @DisplayName("Should build transport wrapper with exception")
        void testBuildTransportWrapperWithException() throws Exception {
            AgentScopeA2aServer.Builder builder = AgentScopeA2aServer.builder(agentRunner);
            TransportProperties transportProperties =
                    TransportProperties.builder("MOCK_EXCEPTION").build();
            builder.withTransport(transportProperties);
            AgentScopeA2aServer agentScopeA2aServer = track(builder.build());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> agentScopeA2aServer.getTransportWrapper("MOCK_EXCEPTION"));
        }

        @Test
        @DisplayName("Should build transport wrapper with no available transport")
        void testBuildTransportWrapperWithNoAvailableTransport() throws Exception {
            AgentScopeA2aServer.Builder builder = AgentScopeA2aServer.builder(agentRunner);
            TransportProperties transportProperties =
                    TransportProperties.builder("NON_EXIST").build();
            builder.withTransport(transportProperties);
            assertThrows(IllegalArgumentException.class, builder::build);
        }

        @Test
        @DisplayName("Should build transport wrapper for default transport")
        void testBuildTransportWrapperForDefaultTransport() throws Exception {
            when(deploymentProperties.host()).thenReturn("localhost");
            when(deploymentProperties.port()).thenReturn(8080);
            AgentScopeA2aServer.Builder builder =
                    AgentScopeA2aServer.builder(agentRunner)
                            .deploymentProperties(deploymentProperties);
            assertNotNull(track(builder.build()));
        }

        @Test
        @DisplayName("Should build transport wrapper for default transport failure")
        void testBuildTransportWrapperForDefaultTransportFailure() throws Exception {
            AgentScopeA2aServer.Builder builder = AgentScopeA2aServer.builder(agentRunner);
            assertThrows(IllegalArgumentException.class, builder::build);
        }
    }

    @SuppressWarnings("rawtypes")
    @Nested
    @DisplayName("Close Tests")
    class CloseTests {

        private AgentScopeA2aServer.Builder serverBuilder() {
            return AgentScopeA2aServer.builder(agentRunner)
                    .withTransport(TransportProperties.builder("MOCK_SUCCESS").build());
        }

        @Test
        @DisplayName("Should shut down the thread pools it created on close")
        void testCloseShutsDownCreatedExecutors() throws Exception {
            AgentScopeA2aServer server = track(serverBuilder().build());
            ExecutorService transportExecutor = ownedExecutor(server);
            ExecutorService executionExecutor = executionExecutor(server);

            server.close();

            assertTrue(transportExecutor.isShutdown());
            assertTrue(executionExecutor.isShutdown());
        }

        @Test
        @DisplayName("Should leave an executor set by the caller running on close")
        void testCloseKeepsCallerExecutor() throws Exception {
            ExecutorService callerExecutor = Executors.newSingleThreadExecutor();
            try {
                AgentScopeA2aServer server =
                        track(serverBuilder().executor(callerExecutor).build());
                assertNull(ownedExecutor(server));

                server.close();

                assertFalse(callerExecutor.isShutdown());
            } finally {
                callerExecutor.shutdownNow();
            }
        }

        @Test
        @DisplayName("Servers built from the same builder should each own their thread pools")
        void testSameBuilderBuildsIndependentServers() throws Exception {
            AgentScopeA2aServer.Builder builder = serverBuilder();
            AgentScopeA2aServer first = track(builder.build());
            AgentScopeA2aServer second = track(builder.build());
            ExecutorService firstExecutor = ownedExecutor(first);
            ExecutorService secondExecutor = ownedExecutor(second);
            assertNotNull(firstExecutor);
            assertNotNull(secondExecutor);
            assertNotSame(firstExecutor, secondExecutor);

            second.close();

            assertTrue(secondExecutor.isShutdown());
            assertFalse(firstExecutor.isShutdown());
            assertFalse(executionExecutor(first).isShutdown());
        }

        @Test
        @DisplayName("A retry after a failed build should own its default thread pool")
        void testRetryAfterFailedBuildOwnsExecutor() throws Exception {
            AgentScopeA2aServer.Builder builder = AgentScopeA2aServer.builder(agentRunner);
            assertThrows(IllegalArgumentException.class, builder::build);

            AgentScopeA2aServer server =
                    track(
                            builder.withTransport(
                                            TransportProperties.builder("MOCK_SUCCESS").build())
                                    .build());

            assertNotNull(ownedExecutor(server));
        }

        @Test
        @DisplayName("Should pass configured timeouts to the request handler")
        void testTimeoutsReachRequestHandler() throws Exception {
            AgentScopeA2aServer server =
                    track(
                            serverBuilder()
                                    .agentExecuteProperties(
                                            AgentExecuteProperties.builder()
                                                    .agentCompletionTimeoutSeconds(120)
                                                    .consumptionCompletionTimeoutSeconds(30)
                                                    .build())
                                    .build());
            Object requestHandler =
                    readField(
                            AgentScopeA2aRequestHandler.class,
                            readField(AgentScopeA2aServer.class, server, "requestHandler"),
                            "delegate");

            assertEquals(
                    120,
                    readField(
                            DefaultRequestHandler.class,
                            requestHandler,
                            "agentCompletionTimeoutSeconds"));
            assertEquals(
                    30,
                    readField(
                            DefaultRequestHandler.class,
                            requestHandler,
                            "consumptionCompletionTimeoutSeconds"));
        }

        private ExecutorService ownedExecutor(AgentScopeA2aServer server) throws Exception {
            return (ExecutorService) readField(AgentScopeA2aServer.class, server, "ownedExecutor");
        }

        private ExecutorService executionExecutor(AgentScopeA2aServer server) throws Exception {
            return (ExecutorService)
                    readField(
                            AgentScopeA2aRequestHandler.class,
                            readField(AgentScopeA2aServer.class, server, "requestHandler"),
                            "executor");
        }

        private Object readField(Class<?> owner, Object target, String name) throws Exception {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        }
    }

    public static class MockTransportWrapperBuilder
            implements TransportWrapperBuilder<TransportWrapper> {

        @Override
        public String getTransportType() {
            return "MOCK_SUCCESS";
        }

        @Override
        public TransportWrapper build(
                AgentCard agentCard,
                RequestHandler requestHandler,
                Executor executor,
                AgentCard extendedAgentCard) {
            return mock(TransportWrapper.class);
        }
    }

    @SuppressWarnings("rawtypes")
    public static class DuplicateTransportWrapperBuilder
            implements TransportWrapperBuilder<TransportWrapper> {

        @Override
        public String getTransportType() {
            return "MOCK_SUCCESS";
        }

        @Override
        public TransportWrapper build(
                AgentCard agentCard,
                RequestHandler requestHandler,
                Executor executor,
                AgentCard extendedAgentCard) {
            return mock(TransportWrapper.class);
        }
    }

    @SuppressWarnings("rawtypes")
    public static class ExceptionTransportWrapperBuilder
            implements TransportWrapperBuilder<TransportWrapper> {

        @Override
        public String getTransportType() {
            return "MOCK_EXCEPTION";
        }

        @Override
        public TransportWrapper build(
                AgentCard agentCard,
                RequestHandler requestHandler,
                Executor executor,
                AgentCard extendedAgentCard) {
            throw new RuntimeException("mock exception");
        }
    }
}
