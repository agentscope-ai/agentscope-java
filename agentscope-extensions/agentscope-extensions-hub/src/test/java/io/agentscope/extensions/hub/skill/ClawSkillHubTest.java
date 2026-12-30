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
package io.agentscope.extensions.hub.skill;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.core.skill.repository.FileSystemSkillRepository;
import io.agentscope.harness.agent.skill.runtime.MarketplaceStager;
import io.agentscope.harness.agent.skill.runtime.MarketplaceStager.RepoBound;
import io.agentscope.harness.agent.skill.runtime.MarketplaceStager.StageResult;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import okhttp3.Headers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.test.StepVerifier;

class ClawSkillHubTest {

    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void listSkillsUsesCursorPaginationAndHumanizesTimestampVersions() {
        List<String> seenQueries = new ArrayList<>();
        server.createContext(
                "/api/v1/skills",
                exchange -> {
                    String query = exchange.getRequestURI().getRawQuery();
                    seenQueries.add(query);
                    if (query != null && query.contains("cursor=page-2")) {
                        respondJson(
                                exchange,
                                200,
                                """
                                {
                                  "items": [
                                    {
                                      "slug": "semver-tool",
                                      "displayName": "Semver Tool",
                                      "summary": "Regular semver skill",
                                      "latestVersion": { "version": "1.4.2" },
                                      "topics": ["cli", "release"],
                                      "updatedAt": 1765000000000,
                                      "stats": { "installs": 12, "downloads": 45 }
                                    }
                                  ],
                                  "nextCursor": null
                                }
                                """);
                    } else {
                        respondJson(
                                exchange,
                                200,
                                """
                                {
                                  "items": [
                                    {
                                      "slug": "gif-grep",
                                      "displayName": "GifGrep",
                                      "summary": "Search GIFs",
                                      "latestVersion": { "version": "0.20260729.110214" },
                                      "topics": ["media"],
                                      "updatedAt": 1760000000000,
                                      "stats": { "installs": 8, "downloads": 30 }
                                    }
                                  ],
                                  "nextCursor": "page-2"
                                }
                                """);
                    }
                });

        ClawSkillHub hub = ClawSkillHub.builder().baseUrl(baseUrl).jitterMaxMillis(0).build();

        StepVerifier.create(hub.listSkills(null, null, 10))
                .assertNext(
                        page -> {
                            assertEquals("page-2", page.nextCursor());
                            assertEquals(1, page.cards().size());
                            SkillCard card = page.cards().get(0);
                            assertEquals("clawhub", card.hubId());
                            assertEquals("gif-grep", card.id());
                            assertEquals("gif-grep", card.name());
                            assertEquals("GifGrep", card.displayName());
                            assertEquals("Search GIFs", card.description());
                            assertEquals("2026-07-29", card.version());
                            assertEquals(List.of("media"), card.tags());
                            assertEquals(Instant.ofEpochMilli(1760000000000L), card.updatedAt());
                            assertEquals(8, card.installs());
                            assertEquals(30, card.downloads());
                            assertEquals(baseUrl + "/skills/gif-grep", card.url());
                            assertNull(card.markdown());
                        })
                .verifyComplete();

        StepVerifier.create(hub.listSkills(null, "page-2", 10))
                .assertNext(
                        page -> {
                            assertNull(page.nextCursor());
                            assertEquals(1, page.cards().size());
                            assertEquals("1.4.2", page.cards().get(0).version());
                        })
                .verifyComplete();

        assertEquals(2, seenQueries.size());
        assertEquals("limit=10", seenQueries.get(0));
        assertEquals("limit=10&cursor=page-2", seenQueries.get(1));
        assertEquals("0.20260230.110214", ClawSkillHub.humanizeVersion("0.20260230.110214"));
    }

    @Test
    void listSkillsWithQueryRoutesToSearchEndpointAndQualifiesOwnerId() {
        AtomicReference<URI> requestedUri = new AtomicReference<>();
        server.createContext(
                "/api/v1/search",
                exchange -> {
                    requestedUri.set(exchange.getRequestURI());
                    respondJson(
                            exchange,
                            200,
                            """
                            {
                              "results": [
                                {
                                  "id": "opaque-internal-id",
                                  "slug": "git-helper",
                                  "ownerHandle": "alice",
                                  "displayName": "Git Helper",
                                  "summary": "Automate git workflows",
                                  "version": "0.2.1",
                                  "downloads": 99,
                                  "canonicalUrl": "/alice/git-helper",
                                  "native": {
                                    "owner": {
                                      "handle": "alice",
                                      "displayName": "Alice Dev",
                                      "image": "https://example.com/alice.png"
                                    }
                                  }
                                }
                              ]
                            }
                            """);
                });

        ClawSkillHub hub = ClawSkillHub.builder().baseUrl(baseUrl).build();

        StepVerifier.create(hub.listSkills("git", "ignored-cursor", 5))
                .assertNext(
                        page -> {
                            assertNull(page.nextCursor());
                            assertEquals(1, page.cards().size());
                            SkillCard card = page.cards().get(0);
                            assertEquals("alice/git-helper", card.id());
                            assertEquals("git-helper", card.name());
                            assertEquals("Alice Dev", card.author());
                            assertEquals("https://example.com/alice.png", card.iconUrl());
                            assertEquals(99, card.downloads());
                            assertEquals(baseUrl + "/alice/git-helper", card.url());
                        })
                .verifyComplete();

        assertEquals("/api/v1/search?q=git&limit=5", requestedUri.get().toString());
    }

    @Test
    void getSkillFetchesDetailAndStripsBomAndFrontmatter() {
        AtomicReference<String> authHeader = new AtomicReference<>();
        server.createContext(
                "/api/v1/skills/code-review",
                exchange -> {
                    authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    String query = exchange.getRequestURI().getRawQuery();
                    assertEquals("ownerHandle=octo", query);
                    respondJson(
                            exchange,
                            200,
                            """
                            {
                              "skill": {
                                "slug": "code-review",
                                "displayName": "Code Review",
                                "summary": ""
                              },
                              "latestVersion": { "version": "2.0.0" },
                              "owner": { "handle": "octo", "displayName": "Octo Team" }
                            }
                            """);
                });
        server.createContext(
                "/api/v1/skills/code-review/file",
                exchange -> {
                    String query = exchange.getRequestURI().getRawQuery();
                    assertTrue(query.contains("path=SKILL.md"));
                    assertTrue(query.contains("ownerHandle=octo"));
                    String md =
                            "\uFEFF---\n"
                                    + "name: code-review\n"
                                    + "description: Fallback frontmatter summary\n"
                                    + "---\n"
                                    + "# Code Review Instructions\n"
                                    + "Check diff safety.\n";
                    respondBytes(
                            exchange,
                            200,
                            "text/markdown; charset=utf-8",
                            md.getBytes(StandardCharsets.UTF_8),
                            Map.of());
                });

        ClawSkillHub hub =
                ClawSkillHub.builder()
                        .baseUrl(baseUrl)
                        .apiToken("clh_live_token_123")
                        .jitterMaxMillis(0)
                        .build();

        StepVerifier.create(hub.getSkill("octo/code-review"))
                .assertNext(
                        card -> {
                            assertEquals("octo/code-review", card.id());
                            assertEquals("code-review", card.name());
                            assertEquals("Octo Team", card.author());
                            assertEquals("2.0.0", card.version());
                            assertEquals("Fallback frontmatter summary", card.description());
                            assertEquals(
                                    "# Code Review Instructions\nCheck diff safety.\n",
                                    card.markdown());
                        })
                .verifyComplete();

        assertEquals("Bearer clh_live_token_123", authHeader.get());
    }

    @Test
    void getSkillReturnsEmptyOn404AndFormatsAmbiguousSlug409() {
        server.createContext(
                "/api/v1/skills/missing", exchange -> respondJson(exchange, 404, "{}"));
        server.createContext(
                "/api/v1/skills/missing/file", exchange -> respondJson(exchange, 404, "{}"));
        server.createContext(
                "/api/v1/skills/shared",
                exchange ->
                        respondJson(
                                exchange,
                                409,
                                """
                                {
                                  "code": "AMBIGUOUS_SKILL_SLUG",
                                  "slug": "shared",
                                  "matches": [
                                    { "ref": "alice/shared" },
                                    { "ref": "bob/shared" }
                                  ]
                                }
                                """));
        server.createContext(
                "/api/v1/skills/shared/file",
                exchange ->
                        respondBytes(
                                exchange, 200, "text/markdown", "# Shared".getBytes(), Map.of()));

        ClawSkillHub hub = ClawSkillHub.builder().baseUrl(baseUrl).build();

        StepVerifier.create(hub.getSkill("missing")).verifyComplete();

        StepVerifier.create(hub.getSkill("shared"))
                .expectErrorSatisfies(
                        err -> {
                            SkillHubException ex = assertInstanceOf(SkillHubException.class, err);
                            assertEquals(409, ex.getStatusCode());
                            assertTrue(ex.getMessage().contains("alice/shared, bob/shared"));
                        })
                .verify();
    }

    @Test
    void rateLimitedRequestsHonorRetryAfterAndNeverFollowCrossOriginRedirects() {
        AtomicInteger attempts = new AtomicInteger();
        server.createContext(
                "/api/v1/skills",
                exchange -> {
                    int n = attempts.incrementAndGet();
                    if (n <= 2) {
                        respondBytes(
                                exchange,
                                429,
                                "text/plain",
                                "rate limited".getBytes(StandardCharsets.UTF_8),
                                Map.of("Retry-After", "0.01"));
                    } else {
                        respondJson(exchange, 200, "{\"items\":[],\"nextCursor\":null}");
                    }
                });
        server.createContext(
                "/api/v1/download",
                exchange -> {
                    exchange.getResponseHeaders()
                            .set("Location", "http://127.0.0.1:1/untrusted-mirror.zip");
                    exchange.sendResponseHeaders(307, -1);
                    exchange.close();
                });

        ClawSkillHub hub =
                ClawSkillHub.builder()
                        .baseUrl(baseUrl)
                        .apiToken("clh_secret_token")
                        .maxRetries(2)
                        .jitterMaxMillis(0)
                        .build();

        StepVerifier.create(hub.listSkills(null, null, 10))
                .assertNext(page -> assertTrue(page.cards().isEmpty()))
                .verifyComplete();
        assertEquals(3, attempts.get());

        // Redirects must not be followed so the Bearer token never leaves the ClawHub origin.
        StepVerifier.create(hub.download("some-skill"))
                .expectErrorSatisfies(
                        err -> {
                            SkillHubException ex = assertInstanceOf(SkillHubException.class, err);
                            assertEquals(307, ex.getStatusCode());
                        })
                .verify();

        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-25T10:00:00Z"), ZoneOffset.UTC);
        assertEquals(
                2.5,
                ClawSkillHub.resolveRetrySeconds(Headers.of("Retry-After", "2.5"), fixedClock),
                0.001);
        assertEquals(
                5.0,
                ClawSkillHub.resolveRetrySeconds(
                        Headers.of("Retry-After", "Fri, 25 Dec 2026 10:00:05 GMT"), fixedClock),
                0.001);
        assertEquals(
                3.0,
                ClawSkillHub.resolveRetrySeconds(Headers.of("RateLimit-Reset", "3"), fixedClock),
                0.001);
        assertEquals(
                10.0,
                ClawSkillHub.resolveRetrySeconds(
                        Headers.of(
                                "X-RateLimit-Reset",
                                Long.toString(fixedClock.instant().getEpochSecond() + 10)),
                        fixedClock),
                0.001);
    }

    @Test
    void downloadStreams64KiBChunksAndIntegratesWithRepositoryAndMarketplaceStager(
            @TempDir Path tempDir) throws IOException {
        // Build a >150 KiB root-level skill ZIP to verify 64 KiB streaming and installer support.
        String largeReference = "R".repeat(150 * 1024);
        byte[] zipPayload =
                buildZip(
                        Map.of(
                                "SKILL.md",
                                """
                                ---
                                name: log-analyzer
                                description: Analyze production logs from ClawHub
                                ---
                                # Log Analyzer
                                Run `scripts/analyze.sh` on log files.
                                """,
                                "scripts/analyze.sh",
                                "#!/bin/sh\necho ok\n",
                                "references/guide.txt",
                                largeReference));

        AtomicInteger downloadAttempts = new AtomicInteger();
        server.createContext(
                "/api/v1/download",
                exchange -> {
                    assertEquals(
                            "slug=log-analyzer&ownerHandle=ops&version=1.0.0",
                            exchange.getRequestURI().getRawQuery());
                    if (downloadAttempts.incrementAndGet() == 1) {
                        respondBytes(
                                exchange,
                                429,
                                "text/plain",
                                "slow down".getBytes(StandardCharsets.UTF_8),
                                Map.of("Retry-After", "0.01"));
                        return;
                    }
                    respondBytes(exchange, 200, "application/zip", zipPayload, Map.of());
                });

        ClawSkillHub hub =
                ClawSkillHub.builder().baseUrl(baseUrl).maxRetries(1).jitterMaxMillis(0).build();

        // 1. Verify default 64 KiB streaming chunk boundaries and byte-for-byte integrity.
        List<Integer> chunkSizes = new ArrayList<>();
        ByteArrayOutputStream reassembled = new ByteArrayOutputStream();
        StepVerifier.create(
                        hub.download("ops/log-analyzer", "1.0.0")
                                .flatMapMany(
                                        archive -> {
                                            assertEquals(SkillArchive.Format.ZIP, archive.format());
                                            return archive.stream();
                                        }))
                .thenConsumeWhile(
                        chunk -> {
                            chunkSizes.add(chunk.length);
                            reassembled.writeBytes(chunk);
                            return true;
                        })
                .verifyComplete();

        assertArrayEquals(zipPayload, reassembled.toByteArray());
        assertTrue(chunkSizes.size() >= 3, "Expected >=3 chunks for >128 KiB archive");
        assertEquals(ClawSkillHub.DEFAULT_CHUNK_SIZE, chunkSizes.get(0));
        assertEquals(ClawSkillHub.DEFAULT_CHUNK_SIZE, chunkSizes.get(1));

        // 2. Verify installation to directory -> FileSystemSkillRepository -> MarketplaceStager.
        Path skillsDir = tempDir.resolve("hub-skills");
        Path workspaceRoot = tempDir.resolve("workspace");
        Files.createDirectories(workspaceRoot);
        SkillArchiveInstaller installer = new SkillArchiveInstaller();

        Path installedSkillDir =
                hub.download("ops/log-analyzer", "1.0.0")
                        .flatMap(archive -> installer.installToDirectory(archive, skillsDir, false))
                        .block(Duration.ofSeconds(10));

        assertNotNull(installedSkillDir);
        assertEquals(skillsDir.resolve("log-analyzer"), installedSkillDir);
        assertTrue(Files.isRegularFile(installedSkillDir.resolve("SKILL.md")));
        assertEquals(
                largeReference,
                Files.readString(installedSkillDir.resolve("references/guide.txt")));

        FileSystemSkillRepository fsRepo =
                new FileSystemSkillRepository(skillsDir, false, "clawhub");
        AgentSkill loadedSkill = fsRepo.getSkill("log-analyzer");
        assertNotNull(loadedSkill);
        assertEquals("Analyze production logs from ClawHub", loadedSkill.getDescription());

        MarketplaceStager stager = new MarketplaceStager(workspaceRoot);
        Map<AgentSkillRepository, String> sourceNs = new LinkedHashMap<>();
        sourceNs.put(fsRepo, fsRepo.getSource());
        Map<String, StageResult> staged =
                stager.stage(List.of(new RepoBound(loadedSkill, fsRepo)), sourceNs, "alice");

        StageResult.Cached cachedEntry =
                assertInstanceOf(StageResult.Cached.class, staged.get("log-analyzer"));
        Path stagedDir = workspaceRoot.resolve(MarketplaceStager.projectionRoot(cachedEntry));
        assertTrue(Files.isRegularFile(stagedDir.resolve("scripts/analyze.sh")));
        assertTrue(Files.isRegularFile(stagedDir.resolve("references/guide.txt")));

        // 3. Also verify single-root-directory ZIP -> installToRepository.
        Path repoTargetDir = tempDir.resolve("writable-repo");
        Files.createDirectories(repoTargetDir);
        FileSystemSkillRepository writableRepo =
                new FileSystemSkillRepository(repoTargetDir, true, "clawhub");
        byte[] nestedZip =
                buildZip(
                        Map.of(
                                "nested-root/SKILL.md",
                                """
                                ---
                                name: quick-note
                                description: Quick note helper
                                ---
                                Take concise notes.
                                """,
                                "nested-root/templates/note.md",
                                "## Summary\n"));
        SkillArchive memoryArchive =
                new SkillArchive(
                        SkillArchive.Format.ZIP,
                        reactor.core.publisher.Flux.just(
                                Arrays.copyOfRange(nestedZip, 0, 20),
                                Arrays.copyOfRange(nestedZip, 20, nestedZip.length)));
        AgentSkill saved =
                installer
                        .installToRepository(memoryArchive, writableRepo, true)
                        .block(Duration.ofSeconds(5));
        assertNotNull(saved);
        assertEquals("quick-note", saved.getName());
        assertTrue(writableRepo.skillExists("quick-note"));
    }

    @Test
    void rejectsInvalidInputsAndMaliciousZipEntries(@TempDir Path tempDir) throws IOException {
        assertThrows(
                IllegalArgumentException.class,
                () -> ClawSkillHub.builder().apiToken("bad token with spaces").build());

        ClawSkillHub hub = ClawSkillHub.builder().baseUrl(baseUrl).build();
        StepVerifier.create(hub.listSkills(null, null, 0))
                .expectError(IllegalArgumentException.class)
                .verify();
        StepVerifier.create(hub.getSkill("../escape"))
                .expectError(IllegalArgumentException.class)
                .verify();
        StepVerifier.create(hub.download("a/b/c"))
                .expectError(IllegalArgumentException.class)
                .verify();

        SkillArchiveInstaller installer = new SkillArchiveInstaller(10, 4096);
        byte[] zipSlip =
                buildZip(
                        Map.of(
                                "SKILL.md",
                                "---\nname: bad-skill\ndescription: d\n---\nbody",
                                "../evil.txt",
                                "pwn"));
        StepVerifier.create(
                        installer.installToDirectory(
                                new SkillArchive(
                                        SkillArchive.Format.ZIP,
                                        reactor.core.publisher.Flux.just(zipSlip)),
                                tempDir,
                                true))
                .expectError(IllegalArgumentException.class)
                .verify();

        byte[] zipBomb =
                buildZip(
                        Map.of(
                                "SKILL.md",
                                "---\nname: big-skill\ndescription: d\n---\nbody",
                                "big.bin",
                                "X".repeat(8192)));
        StepVerifier.create(
                        installer.toAgentSkill(
                                new SkillArchive(
                                        SkillArchive.Format.ZIP,
                                        reactor.core.publisher.Flux.just(zipBomb)),
                                "clawhub"))
                .expectError(IllegalArgumentException.class)
                .verify();
    }

    private static byte[] buildZip(Map<String, String> entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            zos.setLevel(java.util.zip.Deflater.NO_COMPRESSION);
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(entry.getKey()));
                zos.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static void respondJson(HttpExchange exchange, int status, String json)
            throws IOException {
        respondBytes(
                exchange,
                status,
                "application/json; charset=utf-8",
                json.getBytes(StandardCharsets.UTF_8),
                Map.of());
    }

    private static void respondBytes(
            HttpExchange exchange,
            int status,
            String contentType,
            byte[] bytes,
            Map<String, String> extraHeaders)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        for (Map.Entry<String, String> h : extraHeaders.entrySet()) {
            exchange.getResponseHeaders().set(h.getKey(), h.getValue());
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
