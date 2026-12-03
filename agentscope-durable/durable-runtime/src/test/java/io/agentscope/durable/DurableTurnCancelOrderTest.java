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

package io.agentscope.durable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.durable.DurableTypes.CommandReceipt;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import org.junit.jupiter.api.Test;

class DurableTurnCancelOrderTest {
    @Test
    void cancelStopsLocalAttemptBeforeSendingTheControlCommand() {
        var thread = mock(DurableThread.class);
        var runtime = mock(DurableRuntime.class);
        var key = new ThreadKey(new SessionKey("user", "session"), "main");
        var receipt = new CommandReceipt("req", "turn-1", "CANCEL", "accepted", "c1");
        when(thread.runtime()).thenReturn(runtime);
        when(thread.key()).thenReturn(key);
        when(thread.call(eq("control"), eq("command"), any()))
                .thenReturn(DurableJson.value(receipt));

        var turn = new DurableTurn(thread, "turn-1");
        assertEquals(receipt, turn.cancel("req"));

        var order = inOrder(runtime, thread);
        order.verify(runtime).cancelLocal(key, "turn-1");
        order.verify(thread).call(eq("control"), eq("command"), any());
    }
}
