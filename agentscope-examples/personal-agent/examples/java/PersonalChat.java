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
import com.fasterxml.jackson.databind.node.TextNode;
import io.ma.managed.client.ServiceClient;
import java.time.Duration;
import java.util.UUID;

/** Continue an existing Managed Agents session from another Java process. */
public class PersonalChat {
    private static String setting(String key) {
        return System.getenv().getOrDefault("AGENTSCOPE_" + key, System.getenv("SAA_" + key));
    }

    public static void main(String[] args) throws Exception {
        var sessions = ServiceClient.builder(setting("URL"))
                .apiToken(setting("TOKEN"))
                .tenant(setting("TENANT"))
                .namespace(setting("NAMESPACE"))
                .timeout(Duration.ofSeconds(45))
                .build().managedSessions();
        String session = args[0];
        var snapshot = sessions.session(session).required("snapshot");
        String cursor = snapshot.required("cursor").asText();
        var receipt = sessions.submit(session, TextNode.valueOf(args[1]), 10, UUID.randomUUID().toString());
        String turn = receipt.required("runId").asText();
        try (var events = sessions.stream(session, cursor)) {
            for (var event = events.nextEvent(); event != null; event = events.nextEvent()) {
                if (!session.equals(event.required("session").required("sessionId").asText())) {
                    throw new IllegalStateException("Unexpected session");
                }
                if (!turn.equals(event.path("turnId").asText())) continue;
                switch (event.required("type").asText()) {
                    case "run.succeeded", "run.failed", "run.cancelled" -> {
                        System.out.println(sessions.run(session, turn));
                        return;
                    }
                    default -> {}
                }
            }
        }
        throw new IllegalStateException("Stream disconnected. Check the existing task " + turn);
    }
}
