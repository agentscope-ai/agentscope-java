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
package io.agentscope.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Registration of tool objects that are runtime-generated subclass proxies.
 *
 * <p>The proxies here are hand-written with the {@code $$} name separator CGLIB-style generators
 * use, and like generated ones they override methods without copying annotations.
 */
@Tag("unit")
@DisplayName("Toolkit proxied tool registration")
class ToolkitProxiedToolTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    static class GreetTools {
        final String greeting;

        GreetTools(String greeting) {
            this.greeting = greeting;
        }

        @Tool(name = "greet", description = "Greets someone")
        public String greet(@ToolParam(name = "who", description = "who to greet") String who) {
            return greeting + " " + who;
        }

        @Tool(name = "final_greet", description = "Cannot be intercepted by a subclass proxy")
        public final String finalGreet() {
            return greeting.trim();
        }

        @Tool(name = "private_greet", description = "Cannot be intercepted by a subclass proxy")
        private String privateGreet() {
            return greeting.trim();
        }
    }

    /** Delegates to a target and leaves its own inherited state unset, as AOP proxies do. */
    static class GreetTools$$SpringCGLIB$$0 extends GreetTools {
        private final GreetTools target;

        GreetTools$$SpringCGLIB$$0(GreetTools target) {
            super(null);
            this.target = target;
        }

        @Override
        public String greet(String who) {
            return "[advised] " + target.greet(who);
        }
    }

    /** A proxy of a proxy, as produced when two frameworks enhance the same bean. */
    static class GreetTools$$SpringCGLIB$$1 extends GreetTools$$SpringCGLIB$$0 {
        GreetTools$$SpringCGLIB$$1(GreetTools target) {
            super(target);
        }
    }

    /** A proxy generator that does copy annotations onto its overrides. */
    static class GreetTools$$Annotated extends GreetTools {
        GreetTools$$Annotated() {
            super("hi");
        }

        @Override
        @Tool(name = "greet", description = "Copied annotation")
        public String greet(@ToolParam(name = "who", description = "who to greet") String who) {
            return super.greet(who);
        }
    }

    /** An ordinary subclass; inherited tools are not registered for it. */
    static class PlainSubclass extends GreetTools {
        PlainSubclass() {
            super("hi");
        }

        @Tool(name = "own", description = "Declared on the subclass")
        public String own() {
            return "own";
        }
    }

    @Test
    void registersToolsDeclaredOnTheProxiedClassAndInvokesThemThroughTheProxy() {
        Toolkit toolkit = new Toolkit();

        toolkit.registerTool(new GreetTools$$SpringCGLIB$$0(new GreetTools("hello")));

        assertTrue(toolkit.getToolNames().contains("greet"));
        assertEquals("Greets someone", toolkit.getTool("greet").getDescription());
        assertTrue(toolkit.getTool("greet").getParameters().toString().contains("who"));
        assertTrue(callGreet(toolkit).contains("[advised] hello bob"));
    }

    @Test
    void resolvesNestedProxies() {
        Toolkit toolkit = new Toolkit();

        toolkit.registerTool(new GreetTools$$SpringCGLIB$$1(new GreetTools("hello")));

        assertTrue(callGreet(toolkit).contains("[advised] hello bob"));
    }

    @Test
    void skipsMethodsTheProxyCannotIntercept() {
        Toolkit toolkit = new Toolkit();

        toolkit.registerTool(new GreetTools$$SpringCGLIB$$0(new GreetTools("hello")));

        // Both would run on the proxy instance itself, whose inherited fields are unset.
        assertEquals(Set.of("greet"), toolkit.getToolNames());
    }

    @Test
    void prefersAnnotationsCopiedOntoTheProxy() {
        Toolkit toolkit = new Toolkit();

        toolkit.registerTool(new GreetTools$$Annotated());

        assertEquals(Set.of("greet"), toolkit.getToolNames());
        assertEquals("Copied annotation", toolkit.getTool("greet").getDescription());
    }

    @Test
    void leavesUnproxiedObjectsUnchanged() {
        Toolkit direct = new Toolkit();
        direct.registerTool(new GreetTools("hello"));
        assertEquals(Set.of("greet", "final_greet", "private_greet"), direct.getToolNames());

        Toolkit subclass = new Toolkit();
        subclass.registerTool(new PlainSubclass());
        assertEquals(Set.of("own"), subclass.getToolNames());
    }

    private static String callGreet(Toolkit toolkit) {
        Map<String, Object> input = Map.of("who", "bob");
        ToolUseBlock use =
                ToolUseBlock.builder()
                        .id("call-1")
                        .name("greet")
                        .input(input)
                        .content("{\"who\":\"bob\"}")
                        .build();
        ToolResultBlock result =
                toolkit.callTool(ToolCallParam.builder().toolUseBlock(use).input(input).build())
                        .block(TIMEOUT);
        return ((TextBlock) result.getOutput().get(0)).getText();
    }
}
