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
package io.agentscope.spring.boot;

import static org.assertj.core.api.Assertions.assertThat;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;

/** Registers a tool bean that Spring AOP has wrapped in a class-based proxy. */
class ProxiedToolRegistrationTest {

    static class OrderTools {
        private final String prefix;

        OrderTools(String prefix) {
            this.prefix = prefix;
        }

        @Tool(name = "find_order", description = "Finds an order")
        public String findOrder(@ToolParam(name = "id", description = "order id") String id) {
            return prefix + id;
        }
    }

    @Test
    void registersProxiedBeanAndAppliesItsAdvice() {
        AtomicInteger advised = new AtomicInteger();
        ProxyFactory factory = new ProxyFactory(new OrderTools("order-"));
        factory.setProxyTargetClass(true);
        factory.addAdvice(
                (MethodInterceptor)
                        invocation -> {
                            advised.incrementAndGet();
                            return invocation.proceed();
                        });
        Object proxy = factory.getProxy();
        assertThat(proxy.getClass()).isNotEqualTo(OrderTools.class);

        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(proxy);

        assertThat(toolkit.getToolNames()).containsExactly("find_order");
        Map<String, Object> input = Map.of("id", "42");
        ToolUseBlock use =
                ToolUseBlock.builder()
                        .id("call-1")
                        .name("find_order")
                        .input(input)
                        .content("{\"id\":\"42\"}")
                        .build();
        ToolResultBlock result =
                toolkit.callTool(ToolCallParam.builder().toolUseBlock(use).input(input).build())
                        .block(Duration.ofSeconds(10));

        assertThat(((TextBlock) result.getOutput().get(0)).getText()).contains("order-42");
        assertThat(advised).hasValue(1);
    }
}
