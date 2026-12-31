/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.jdbc.state;

import io.agentscope.extensions.jdbc.H2TestSupport;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;

/** Runs the slot id tests on H2. */
@DisplayName("JdbcAgentStateStore slot ids on H2")
class JdbcAgentStateStoreSlotIdH2Test extends AbstractJdbcAgentStateStoreSlotIdTest {

    @Override
    protected DataSource newDataSource() {
        return H2TestSupport.createDataSource("state_store_slot_id_test");
    }
}
