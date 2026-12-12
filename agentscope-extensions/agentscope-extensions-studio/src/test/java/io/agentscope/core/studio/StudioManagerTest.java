/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.core.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentBase;
import io.agentscope.core.hook.Hook;
import io.agentscope.core.hook.PostCallEvent;
import io.agentscope.core.interruption.InterruptContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import java.lang.reflect.Field;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

@DisplayName("StudioManager Tests")
class StudioManagerTest {

    @AfterEach
    void tearDown() {
        // Always clean up after each test
        StudioManager.shutdown();
    }

    @Test
    @DisplayName("init() should return a new builder")
    void testInit() {
        StudioManager.Builder builder = StudioManager.init();
        assertNotNull(builder);
    }

    @Test
    @DisplayName("getClient() should return null before initialization")
    void testGetClientBeforeInit() {
        assertNull(StudioManager.getClient());
    }

    @Test
    @DisplayName("getWebSocketClient() should return null before initialization")
    void testGetWebSocketClientBeforeInit() {
        assertNull(StudioManager.getWebSocketClient());
    }

    @Test
    @DisplayName("getConfig() should return null before initialization")
    void testGetConfigBeforeInit() {
        assertNull(StudioManager.getConfig());
    }

    @Test
    @DisplayName("isInitialized() should return false before initialization")
    void testIsInitializedBeforeInit() {
        assertFalse(StudioManager.isInitialized());
    }

    @Test
    @DisplayName("shutdown() should be safe to call before initialization")
    void testShutdownBeforeInit() {
        // Should not throw
        StudioManager.shutdown();

        assertNull(StudioManager.getClient());
        assertNull(StudioManager.getWebSocketClient());
        assertNull(StudioManager.getConfig());
        assertFalse(StudioManager.isInitialized());
    }

    @Test
    @DisplayName("shutdown() should clear all state")
    void testShutdownClearsState() {
        // This test doesn't actually initialize (to avoid network calls)
        // Just tests that shutdown resets state
        StudioManager.shutdown();

        assertNull(StudioManager.getClient());
        assertNull(StudioManager.getWebSocketClient());
        assertNull(StudioManager.getConfig());
        assertFalse(StudioManager.isInitialized());
    }

    @Test
    @DisplayName("Builder should support method chaining")
    void testBuilderChaining() {
        StudioManager.Builder builder =
                StudioManager.init()
                        .studioUrl("http://localhost:3000")
                        .project("TestProject")
                        .runName("test_run")
                        .maxRetries(5)
                        .reconnectAttempts(3);

        assertNotNull(builder);
    }

    @Test
    @DisplayName("Multiple init() calls should return independent builders")
    void testMultipleInitCalls() {
        StudioManager.Builder builder1 = StudioManager.init();
        StudioManager.Builder builder2 = StudioManager.init();

        assertNotNull(builder1);
        assertNotNull(builder2);
        // They should be different instances
        assertFalse(builder1 == builder2);
    }

    @Test
    @DisplayName("shutdown() should be idempotent")
    void testShutdownIdempotent() {
        // Multiple shutdown calls should be safe
        StudioManager.shutdown();
        StudioManager.shutdown();
        StudioManager.shutdown();

        assertNull(StudioManager.getClient());
        assertFalse(StudioManager.isInitialized());
    }

    @Test
    @DisplayName("shutdown() should unregister the StudioMessageHook it registered")
    void testShutdownRemovesMessageHook() throws Exception {
        List<Hook> hooks = systemHooks();
        long before = countStudioHooks(hooks);
        setClient(mock(StudioClient.class));

        StudioManager.registerMessageHook();
        StudioManager.registerMessageHook();

        assertEquals(before + 1, countStudioHooks(hooks));

        StudioManager.shutdown();

        assertEquals(before, countStudioHooks(hooks));
    }

    @Test
    @DisplayName("registerMessageHook() should not add a hook after shutdown")
    void testRegisterMessageHookAfterShutdown() throws Exception {
        List<Hook> hooks = systemHooks();
        long before = countStudioHooks(hooks);
        setClient(mock(StudioClient.class));

        StudioManager.shutdown();
        StudioManager.registerMessageHook();

        assertEquals(before, countStudioHooks(hooks));
    }

    @Test
    @DisplayName("shutdown() should stop forwarding from hooks held by existing agents")
    void testShutdownDeactivatesHookHeldByExistingAgent() throws Exception {
        StudioClient client = mock(StudioClient.class);
        when(client.pushMessage(any(Msg.class))).thenReturn(Mono.empty());
        setClient(client);
        StudioManager.registerMessageHook();
        StudioMessageHook agentHook = studioHookOf(new TestAgent());

        StudioManager.shutdown();

        PostCallEvent event = postCallEvent();
        StepVerifier.create(agentHook.onEvent(event)).expectNext(event).verifyComplete();
        verify(client, never()).pushMessage(any(Msg.class));
    }

    @Test
    @DisplayName("registerMessageHook() should reuse one hook and point it at the new client")
    void testRegisterMessageHookReusesHookAndUpdatesClient() throws Exception {
        StudioClient first = mock(StudioClient.class);
        setClient(first);
        StudioManager.registerMessageHook();
        StudioMessageHook hook = singleStudioHook();
        long count = countStudioHooks(systemHooks());

        StudioClient second = mock(StudioClient.class);
        when(second.pushMessage(any(Msg.class))).thenReturn(Mono.empty());
        setClient(second);
        StudioManager.registerMessageHook();

        assertEquals(count, countStudioHooks(systemHooks()));
        assertSame(hook, singleStudioHook());
        assertSame(hook, studioHookOf(new TestAgent()));

        PostCallEvent event = postCallEvent();
        StepVerifier.create(hook.onEvent(event)).expectNext(event).verifyComplete();
        verify(second).pushMessage(any(Msg.class));
        verify(first, never()).pushMessage(any(Msg.class));
    }

    @Test
    @DisplayName("registerMessageHook() should restore a hook removed from the registry")
    void testRegisterMessageHookAfterExplicitRemoval() throws Exception {
        setClient(mock(StudioClient.class));
        StudioManager.registerMessageHook();
        StudioMessageHook hook = singleStudioHook();

        AgentBase.removeSystemHook(hook);
        StudioManager.registerMessageHook();

        assertSame(hook, singleStudioHook());
        assertSame(hook, studioHookOf(new TestAgent()));
    }

    private static StudioMessageHook singleStudioHook() throws Exception {
        return systemHooks().stream()
                .filter(StudioMessageHook.class::isInstance)
                .map(StudioMessageHook.class::cast)
                .findFirst()
                .orElseThrow();
    }

    private static StudioMessageHook studioHookOf(AgentBase agent) {
        return agent.getHooks().stream()
                .filter(StudioMessageHook.class::isInstance)
                .map(StudioMessageHook.class::cast)
                .findFirst()
                .orElseThrow();
    }

    private static PostCallEvent postCallEvent() {
        Msg msg =
                Msg.builder()
                        .name("agent")
                        .role(MsgRole.ASSISTANT)
                        .content(TextBlock.builder().text("hello").build())
                        .build();
        return new PostCallEvent(mock(Agent.class), msg);
    }

    private static final class TestAgent extends AgentBase {
        TestAgent() {
            super("studio-test-agent", "test", List.of());
        }

        @Override
        protected Mono<Msg> doCall(List<Msg> msgs) {
            return Mono.empty();
        }

        @Override
        protected Mono<Msg> handleInterrupt(InterruptContext context, Msg... originalArgs) {
            return Mono.empty();
        }
    }

    private static long countStudioHooks(List<Hook> hooks) {
        return hooks.stream().filter(StudioMessageHook.class::isInstance).count();
    }

    private static void setClient(StudioClient client) throws Exception {
        Field field = StudioManager.class.getDeclaredField("client");
        field.setAccessible(true);
        field.set(null, client);
    }

    @SuppressWarnings("unchecked")
    private static List<Hook> systemHooks() throws Exception {
        Field field = AgentBase.class.getDeclaredField("systemHooks");
        field.setAccessible(true);
        return (List<Hook>) field.get(null);
    }
}
