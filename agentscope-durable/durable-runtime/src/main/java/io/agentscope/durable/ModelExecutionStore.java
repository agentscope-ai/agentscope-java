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
package io.agentscope.durable;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.store.RecordStore;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/** Worker-side lease and commit operations for the model ledger. */
public interface ModelExecutionStore extends ModelExecutions {
    record Lease(Request request, String workerId, long epoch) {}

    /** Targeted hints contain no provider payload. The ledger still authorizes each claim. */
    interface Notifications extends Wakeups {
        void modelSubmitted(String route, Key key);

        AutoCloseable subscribeModels(RecordStore records, String route, Consumer<Key> listener);
    }

    /** An empty hint requests a bounded discovery pass on transports without keyed delivery. */
    default AutoCloseable subscribeReady(String route, Consumer<Optional<Key>> listener) {
        return wakeups().subscribe(session -> listener.accept(Optional.empty()));
    }

    List<Key> ready(String route, int limit);

    Optional<Lease> claim(Key key, String workerId, Duration duration);

    /**
     * Stores using ready(route, limit) can delegate to the original claim. Stores delivering
     * individual keys through subscribeReady must also verify the route during the claim.
     */
    default Optional<Lease> claim(Key key, String route, String workerId, Duration duration) {
        return claim(key, workerId, duration);
    }

    void renew(Lease lease, Duration duration);

    /** Records that the provider may have been called. A lease can begin only once. */
    void begin(Lease lease);

    /** Publish one complete response and outcome in the same fenced transaction. */
    void complete(Lease lease, Outcome outcome, JsonNode response);

    default Wakeups wakeups() {
        return Wakeups.none();
    }
}
