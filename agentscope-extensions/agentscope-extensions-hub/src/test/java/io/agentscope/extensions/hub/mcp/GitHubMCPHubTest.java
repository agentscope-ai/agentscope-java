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
package io.agentscope.extensions.hub.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.test.StepVerifier;

@Timeout(15)
class GitHubMCPHubTest {
    private static final String ID = "org.example/team.calendar";
    private static final String REMOTE =
            """
            {
              "server": {
                "name": "org.example/team.calendar",
                "title": "Team schedule",
                "description": "Shared events",
                "version": "2.0.0",
                "repository": {"url": "https://example.org/src", "readme": "Details"},
                "remotes": [
                  {"type": "sse", "url": "not a URL"},
                  {"type": "streamable-http", "url": "https://example.org/{TEAM}/mcp",
                    "headers": [{"name": "X-Key", "value": "${KEY}"}, {"value": "Bearer {TOKEN}"}]}
                ],
                "packages": [{"runtimeHint":"npx", "identifier":"example"}]
              }
            }
            """;

    private final MockWebServer server = new MockWebServer();
    private MCPHub hub;

    @BeforeEach
    void start() throws IOException {
        server.start();
        hub = new GitHubMCPHub(server.url("/"), null);
    }

    @AfterEach
    void stop() throws IOException {
        server.shutdown();
    }

    private void respond(String json) {
        server.enqueue(new MockResponse().setBody(json));
    }

    private RecordedRequest request() throws InterruptedException {
        RecordedRequest request = server.takeRequest(3, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals("GET", request.getMethod());
        assertEquals("application/json", request.getHeader("Accept"));
        return request;
    }

    @Test
    void keepsOpaqueCursorAcrossEmptyPagesWithoutFetchingAhead() throws Exception {
        respond(
                """
                {"servers": [{"server":{"name":"example/other","remotes":[{"url":"https://example.org"}]}}],
                 "metadata":{"nextCursor":"a+/=&?#% x"}}
                """);
        respond(
                """
                {"servers":[{"server":{"name":"example/unsupported","packages":[{"name":"unknown"}]}}],
                 "metadata":{"next_cursor":"page3"}}
                """);
        respond("{\"servers\": [" + REMOTE + "]}");
        var page = hub.listMcps("EVENT", null, 1);
        assertEquals(0, server.getRequestCount());
        MCPHub.Page first = page.block();
        assertTrue(first.cards().isEmpty());
        assertEquals("a+/=&?#% x", first.nextCursor());
        assertEquals(1, server.getRequestCount());
        RecordedRequest initial = request();
        assertNull(initial.getHeader("Authorization"));
        assertEquals("/v0.1/servers?version=latest&limit=1", initial.getPath());

        MCPHub.Page second = hub.listMcps("EVENT", first.nextCursor(), 1).block();
        assertTrue(second.cards().isEmpty());
        assertEquals("page3", second.nextCursor());
        var url = request().getRequestUrl();
        assertEquals(3, url.querySize());
        assertEquals(first.nextCursor(), url.queryParameter("cursor"));
        assertEquals("latest", url.queryParameter("version"));
        assertEquals("1", url.queryParameter("limit"));

        MCPHub.Page last = hub.listMcps("EVENT", second.nextCursor(), 1).block();
        assertEquals("page3", request().getRequestUrl().queryParameter("cursor"));
        assertEquals(1, last.cards().size());
        assertEquals(ID, last.cards().get(0).id());
        assertNull(last.cards().get(0).readme());
        assertNull(last.nextCursor());
        assertThrows(UnsupportedOperationException.class, last.cards()::clear);
    }

    @ParameterizedTest
    @ValueSource(strings = {"nextCursor", "next_cursor"})
    void onlyAnEmptyCursorEndsPagination(String key) throws Exception {
        respond(
                """
                {"servers":[],"metadata":{"%s":"   "}}
                """
                        .formatted(key));
        respond(
                """
                {"servers":[],"metadata":{"%s":""}}
                """
                        .formatted(key));
        var first = hub.listMcps(null, null, 1).block();
        assertEquals("   ", first.nextCursor());
        request();
        var last = hub.listMcps(null, first.nextCursor(), 1).block();
        assertEquals("   ", request().getRequestUrl().queryParameter("cursor"));
        assertNull(last.nextCursor());
    }

    @ParameterizedTest
    @ValueSource(strings = {"org.EXAMPLE", "team-Calendar", "schedule", "EVENTS", ""})
    void filtersEachPageLocally(String q) throws Exception {
        respond("{\"servers\": [" + REMOTE + "]}");
        assertEquals(1, hub.listMcps(q, null, 20).block().cards().size());
        assertEquals("/v0.1/servers?version=latest&limit=20", request().getPath());
    }

    @Test
    void prefersRemoteAndKeepsRegistryAuthOutOfTheCard() throws Exception {
        respond(REMOTE);
        var authenticated = new GitHubMCPHub(server.url("/"), "fixture-token");
        MCPCard card = authenticated.getMcp(ID).block();
        var detail = request();
        assertEquals("Bearer fixture-token", detail.getHeader("Authorization"));
        assertEquals("/v0.1/servers/org.example%2Fteam.calendar/versions/latest", detail.getPath());
        assertEquals(ID, card.id());
        assertEquals("team-calendar", card.name());
        assertEquals("Team schedule", card.displayName());
        assertEquals("2.0.0", card.version());
        assertEquals("https://example.org/src", card.repositoryUrl());
        assertEquals("Details", card.readme());
        var remote = assertInstanceOf(MCPCard.Remote.class, card.transport());
        assertEquals("streamable-http", remote.type());
        assertEquals("https://example.org/${TEAM}/mcp", remote.url());
        assertEquals(
                Map.of("Authorization", "Bearer ${TOKEN}", "X-Key", "${KEY}"), remote.headers());
        assertThrows(UnsupportedOperationException.class, remote.headers()::clear);
        assertFalse(card.toString().contains("fixture-token"));
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void acceptsGithubMetadataAndSse() {
        respond(
                """
                {"server":{"name":"org.example/team.calendar","version_detail":{"version":"1"},
                  "remotes":[{"type":"sse", "url":"https://example.org/events"}]},
                  "x-github":{"display_name":"Calendar","readme":"Guide"}}
                """);
        MCPCard card = hub.getMcp(ID).block();
        assertEquals("1", card.version());
        assertEquals("Calendar", card.displayName());
        assertEquals("Guide", card.readme());
        assertEquals("sse", assertInstanceOf(MCPCard.Remote.class, card.transport()).type());
    }

    @ParameterizedTest
    @CsvSource({"uvx,pypi", "npx,npm", "uv,pypi", "docker,oci"})
    void normalizesSupportedPackageMetadata(String runtime, String registry) {
        respond(
                """
                {"server":{"name":"org.example/team.calendar",
                  "remotes":[{"url":"file:///not-http"},{"url":"https://user@example.org"}],
                  "packages":[
                    {"runtimeHint":"unsupported","identifier":"ignore"},
                    {"runtimeHint":"npx"},
                    {"runtimeHint":"npx","identifier":"wrong-transport","transport":{"type":"sse"}},
                    {"runtimeHint":"%s","registryType":"%s","identifier":"example","version":"1.2.0",
                     "transport":{"type":"stdio"},
                     "environmentVariables":[{"name":"KEY"},{"name":"REGION","value":"us-{ZONE}"}]}
                  ]}}
                """
                        .formatted(runtime, registry));
        MCPCard card = hub.getMcp(ID).block();
        var pkg = assertInstanceOf(MCPCard.LocalPackage.class, card.transport());
        assertEquals(runtime, pkg.runtimeHint());
        assertEquals(registry, pkg.registryName());
        assertEquals("example", pkg.identifier());
        assertEquals("1.2.0", pkg.version());
        assertEquals(Map.of("KEY", "${KEY}", "REGION", "us-${ZONE}"), pkg.environmentVariables());
        assertThrows(UnsupportedOperationException.class, pkg.environmentVariables()::clear);
    }

    @Test
    void skipsUnusableEntriesAndNormalizesSnakeCasePackages() {
        respond(
                """
                {"servers":[null, {}, {"server":{"name":"bad/name/#","remotes":[{"url":"https://example.org"}]}},
                 {"server":{"name":"a/b","packages":[{"name":"missing-runtime"}]}},
                  {"server":{"name":"x/y","packages":[{"runtime_hint":"other","name":"unsupported"}]}},
                  {"server":{"name":"org.example/weather","packages":[
                    {"runtime_hint":"npx","registry_name":"npm","name":"@example/weather",
                    "environment_variables":[{"name":"UNITS","value":"metric"}]}]}}]}
                """);
        var cards = hub.listMcps(null, null, 20).block().cards();
        assertEquals(1, cards.size());
        assertEquals("org.example/weather", cards.get(0).displayName());
        assertEquals(
                new MCPCard.LocalPackage(
                        "npx", "npm", "@example/weather", null, Map.of("UNITS", "metric")),
                cards.get(0).transport());
    }

    @Test
    void onlyMissingOrUnsupportedDetailIsEmpty() {
        server.enqueue(new MockResponse().setResponseCode(404));
        respond("{\"server\":{\"name\":\"org.example/team.calendar\"}}");
        server.enqueue(new MockResponse().setResponseCode(404));
        StepVerifier.create(hub.getMcp(ID)).verifyComplete();
        StepVerifier.create(hub.getMcp(ID)).verifyComplete();
        StepVerifier.create(hub.listMcps(null, null, 1))
                .expectError(GitHubMCPHub.RegistryException.class)
                .verify();
    }

    @Test
    void rejectsRedirectsWithoutContactingTheTarget() throws Exception {
        try (MockWebServer target = new MockWebServer()) {
            target.start();
            target.enqueue(new MockResponse().setBody(REMOTE));
            server.enqueue(
                    new MockResponse().setResponseCode(307).setHeader("Location", target.url("/")));
            var authenticated = new GitHubMCPHub(server.url("/"), "fixture-token");
            StepVerifier.create(authenticated.getMcp(ID))
                    .expectErrorSatisfies(
                            e ->
                                    assertEquals(
                                            307,
                                            assertInstanceOf(
                                                            GitHubMCPHub.RegistryException.class, e)
                                                    .getStatusCode()))
                    .verify();
            assertEquals(0, target.getRequestCount());
        }
    }

    @Test
    void exposesRateLimitWithoutRetryingOrEchoingBody() throws Exception {
        server.enqueue(
                new MockResponse()
                        .setResponseCode(429)
                        .setHeader("Retry-After", "60")
                        .setBody("private message"));
        StepVerifier.create(
                        new GitHubMCPHub(server.url("/"), "fixture-token").listMcps(null, null, 1))
                .expectErrorSatisfies(
                        e -> {
                            var error = assertInstanceOf(GitHubMCPHub.RegistryException.class, e);
                            assertEquals(429, error.getStatusCode());
                            assertEquals("60", error.getRetryAfter());
                            assertFalse(error.getMessage().contains("private message"));
                        })
                .verify();
        assertEquals("Bearer fixture-token", request().getHeader("Authorization"));
        assertEquals(1, server.getRequestCount());
    }

    @Test
    void rejectsMalformedEnvelopesAndUnexpectedIdentities() {
        respond("not JSON");
        respond("{\"servers\":{}}");
        respond(REMOTE);
        StepVerifier.create(hub.listMcps(null, null, 1)).expectError(IOException.class).verify();
        StepVerifier.create(hub.listMcps(null, null, 1))
                .expectError(IllegalArgumentException.class)
                .verify();
        StepVerifier.create(hub.getMcp("org.example/different"))
                .expectError(IllegalArgumentException.class)
                .verify();
    }

    @Test
    void boundsChunkedResponses() {
        server.enqueue(
                new MockResponse().setChunkedBody(" ".repeat(8 * 1024 * 1024) + "{}", 65536));
        StepVerifier.create(hub.listMcps(null, null, 1))
                .expectErrorMessage("Registry response exceeds 8 MiB")
                .verify();
    }

    @Test
    void invalidInputsDoNotMakeRequests() {
        assertThrows(IllegalArgumentException.class, () -> new GitHubMCPHub("invalid\nvalue"));
        StepVerifier.create(hub.listMcps(null, null, 0))
                .expectError(IllegalArgumentException.class)
                .verify();
        StepVerifier.create(hub.listMcps(null, null, 101))
                .expectError(IllegalArgumentException.class)
                .verify();
        for (String id :
                new String[] {null, "..", "org.example/", "a/b/c", "a/" + "x".repeat(199)}) {
            StepVerifier.create(hub.getMcp(id))
                    .expectError(IllegalArgumentException.class)
                    .verify();
        }
        assertEquals(0, server.getRequestCount());
    }
}
