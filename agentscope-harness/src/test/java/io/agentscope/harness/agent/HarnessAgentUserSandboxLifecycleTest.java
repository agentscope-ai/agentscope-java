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
package io.agentscope.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.MiddlewareBase.ExtensionPoint;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.sandbox.SandboxBackedFilesystem;
import io.agentscope.harness.agent.middleware.SandboxLifecycleMiddleware;
import io.agentscope.harness.agent.sandbox.Sandbox;
import io.agentscope.harness.agent.sandbox.SandboxAcquireResult;
import io.agentscope.harness.agent.sandbox.SandboxManager;
import io.agentscope.harness.agent.testing.HarnessQuiescence;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

@HarnessQuiescence
class HarnessAgentUserSandboxLifecycleTest {

    @TempDir Path workspace;

    @Test
    void callDrivesUserRegisteredSandboxLifecycleMiddleware() {
        Fixture fixture = fixture();

        fixture.agent.call("hi", RuntimeContext.empty()).block();

        fixture.assertLifecycleRanOnce();
    }

    @Test
    void streamEventsDrivesUserRegisteredSandboxLifecycleMiddleware() {
        Fixture fixture = fixture();
        Msg input =
                Msg.builder()
                        .role(MsgRole.USER)
                        .content(TextBlock.builder().text("hi").build())
                        .build();

        fixture.agent.streamEvents(input).blockLast();

        fixture.assertLifecycleRanOnce();
    }

    @Test
    void hookDrivenSandboxLifecycleMiddlewareIsNotAutoDriven() {
        SandboxBackedFilesystem filesystem = new SandboxBackedFilesystem();
        HookDrivenLifecycleMiddleware lifecycle = new HookDrivenLifecycleMiddleware(filesystem);
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .middleware(lifecycle)
                        .build();

        agent.call("hi", RuntimeContext.empty()).block();

        assertEquals(0, lifecycle.acquires.get());
        assertEquals(0, lifecycle.releases.get());
    }

    @Test
    void preBoundSandboxContextIsNotAcquiredAgain() {
        Fixture fixture = fixture();
        RuntimeContext bound =
                RuntimeContext.builder()
                        .sessionId("s1")
                        .put(
                                SandboxAcquireResult.class,
                                SandboxAcquireResult.userManaged(mock(Sandbox.class)))
                        .build();

        fixture.agent.call("hi", bound).block();

        assertEquals(0, fixture.lifecycle.acquires.get());
        assertEquals(0, fixture.lifecycle.releases.get());
    }

    @Test
    void releasedSandboxBindingIsReplacedByFreshAcquisition() {
        Fixture fixture = fixture();
        SandboxAcquireResult released = SandboxAcquireResult.selfManaged(mock(Sandbox.class));
        released.beginRelease();
        RuntimeContext reused =
                RuntimeContext.builder()
                        .sessionId("s1")
                        .put(SandboxAcquireResult.class, released)
                        .build();

        fixture.agent.call("hi", reused).block();

        assertEquals(1, fixture.lifecycle.acquires.get());
        assertEquals(1, fixture.lifecycle.releases.get());
    }

    private Fixture fixture() {
        CountingLifecycleMiddleware lifecycle =
                new CountingLifecycleMiddleware(new SandboxBackedFilesystem());
        HarnessAgent agent =
                HarnessAgent.builder()
                        .name("t")
                        .model(stubModel())
                        .workspace(workspace)
                        .abstractFilesystem(new LocalFilesystem(workspace))
                        .middleware(lifecycle)
                        .build();
        return new Fixture(agent, lifecycle);
    }

    private static Model stubModel() {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("stub-model");
        ChatResponse chunk =
                new ChatResponse(
                        "stub-id",
                        List.of(TextBlock.builder().text("ok").build()),
                        null,
                        Map.of(),
                        "stop");
        when(model.stream(anyList(), any(), any())).thenReturn(Flux.just(chunk));
        return model;
    }

    private record Fixture(HarnessAgent agent, CountingLifecycleMiddleware lifecycle) {

        void assertLifecycleRanOnce() {
            assertEquals(1, lifecycle.acquires.get());
            assertEquals(1, lifecycle.releases.get());
            assertEquals(
                    1,
                    agent.getDelegate().getMiddlewares().stream()
                            .filter(CountingLifecycleMiddleware.class::isInstance)
                            .count(),
                    "the user middleware must stay in the chain exactly once");
        }
    }

    private static final class HookDrivenLifecycleMiddleware extends CountingLifecycleMiddleware {

        private HookDrivenLifecycleMiddleware(SandboxBackedFilesystem filesystem) {
            super(filesystem);
        }

        @Override
        public Set<ExtensionPoint> activePoints() {
            return EnumSet.of(ExtensionPoint.ON_AGENT);
        }
    }

    private static class CountingLifecycleMiddleware extends SandboxLifecycleMiddleware {

        final AtomicInteger acquires = new AtomicInteger();
        final AtomicInteger releases = new AtomicInteger();

        private CountingLifecycleMiddleware(SandboxBackedFilesystem filesystem) {
            super(mock(SandboxManager.class), filesystem);
        }

        @Override
        public void acquireForCall(RuntimeContext ctx) {
            acquires.incrementAndGet();
            ctx.put(
                    SandboxAcquireResult.class,
                    SandboxAcquireResult.userManaged(mock(Sandbox.class)));
        }

        @Override
        public void releaseForCall(RuntimeContext ctx) {
            releases.incrementAndGet();
        }
    }
}
