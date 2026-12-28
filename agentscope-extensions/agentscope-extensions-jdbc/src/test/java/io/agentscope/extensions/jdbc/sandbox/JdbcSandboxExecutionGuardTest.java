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
package io.agentscope.extensions.jdbc.sandbox;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.agentscope.extensions.jdbc.dialect.SandboxLockStrategy;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.sandbox.SandboxIsolationKey;
import java.time.Duration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class JdbcSandboxExecutionGuardTest {

    private final SandboxLockStrategy strategy = mock(SandboxLockStrategy.class);

    @ParameterizedTest
    @CsvSource({"1, 1", "500, 1", "1000, 1", "1500, 1", "3000, 3"})
    void passesAtLeastOneSecondToTheDialect(long millis, int seconds) throws Exception {
        var guard =
                JdbcSandboxExecutionGuard.builder(strategy)
                        .lockTimeout(Duration.ofMillis(millis))
                        .build();
        var key = SandboxIsolationKey.resolve(IsolationScope.AGENT, null, "agent").orElseThrow();

        guard.tryEnter(key);

        verify(strategy).tryEnter(anyString(), eq(seconds));
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, Integer.MAX_VALUE + 1L})
    void rejectsTimeoutsOutsidePositiveIntRange(long seconds) {
        var builder = JdbcSandboxExecutionGuard.builder(strategy);
        assertThrows(
                IllegalArgumentException.class,
                () -> builder.lockTimeout(Duration.ofSeconds(seconds)));
    }
}
