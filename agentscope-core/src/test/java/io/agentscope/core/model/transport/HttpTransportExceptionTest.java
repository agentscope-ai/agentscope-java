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
package io.agentscope.core.model.transport;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class HttpTransportExceptionTest {

    @Test
    void responsePreviewsDoNotSplitSurrogatePairs() {
        String prefix = "a".repeat(499);
        String body = prefix + "\uD83D\uDE00" + prefix.substring(1) + "\uD83D\uDE00";
        HttpTransportException error = new HttpTransportException("failed", 500, body);

        assertTrue(error.toString().endsWith(prefix + "...(truncated)"));
        assertTrue(error.getMessage().endsWith(body.substring(0, 999) + "...(truncated)"));
    }
}
