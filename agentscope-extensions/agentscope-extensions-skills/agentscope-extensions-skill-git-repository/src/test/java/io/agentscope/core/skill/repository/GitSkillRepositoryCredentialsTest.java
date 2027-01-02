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
package io.agentscope.core.skill.repository;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.PacketLineOut;
import org.eclipse.jgit.transport.RefAdvertiser.PacketLineOutRefAdvertiser;
import org.eclipse.jgit.transport.UploadPack;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("unit")
class GitSkillRepositoryCredentialsTest {
    @TempDir Path temp;
    private HttpServer server;
    private String baseUrl;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void scopesCredentialsToEachCloneRefCheckAndPull() throws Exception {
        CredentialsProvider defaults = CredentialsProvider.getDefault();
        AtomicInteger firstChecks = serve("/first.git", "first-token");
        serve("/second.git", "second-token");
        GitSkillRepository first = repository("/first.git", "first-token", "one");
        GitSkillRepository second = repository("/second.git", "second-token", "two");

        first.sync();
        second.sync();
        assertSame(defaults, CredentialsProvider.getDefault());
        assertEquals(baseUrl + "/first.git", first.getRepositoryInfo().getLocation());
        assertFalse(Files.readString(temp.resolve("one/.git/config")).contains("first-token"));
        int initialChecks = firstChecks.get();
        first.sync();
        // With an authenticated ls-remote an unchanged HEAD needs no fallback pull.
        assertEquals(initialChecks + 1, firstChecks.get());
        publish(temp.resolve("first.git"), "updated");
        first.sync();
        assertTrue(first.skillExists("updated"));
        assertFalse(second.skillExists("updated"));
    }

    @Test
    void rejectsEmbeddedCredentialsWhenUsingAProvider() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new GitSkillRepository(
                                "https://in-url@example.com/test.git",
                                null,
                                null,
                                null,
                                true,
                                null,
                                new UsernamePasswordCredentialsProvider("reader", "token")));
    }

    @Test
    void rejectsIncorrectCredentialsWithoutExposingTheToken() throws Exception {
        serve("/private.git", "expected");
        GitSkillRepository repo = repository("/private.git", "wrong-token", "local");
        RuntimeException failure = assertThrows(RuntimeException.class, repo::sync);
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            assertFalse(cause.toString().contains("wrong-token"));
        }
    }

    @Test
    void doesNotSendCredentialsToAnotherRemoteInAnExistingCheckout() throws Exception {
        serve("/first.git", "first-token");
        AtomicInteger otherChecks = serve("/other.git", "first-token");
        GitSkillRepository repo = repository("/first.git", "first-token", "local");
        repo.sync();
        try (Git git = Git.open(temp.resolve("local").toFile())) {
            var config = git.getRepository().getConfig();
            config.setString("remote", "origin", "url", baseUrl + "/other.git");
            config.save();
        }
        publish(temp.resolve("first.git"), "updated");
        assertThrows(RuntimeException.class, repo::sync);
        assertEquals(0, otherChecks.get());
    }

    private GitSkillRepository repository(String remote, String token, String local) {
        return new GitSkillRepository(
                baseUrl + remote,
                "main",
                temp.resolve(local),
                null,
                false,
                null,
                new UsernamePasswordCredentialsProvider("reader", token));
    }

    // Serve Git smart HTTP over loopback without a native Git installation.
    private AtomicInteger serve(String path, String token) throws Exception {
        Path workTree = temp.resolve(path.substring(1));
        publish(workTree, "initial");
        String auth =
                "Basic " + Base64.getEncoder().encodeToString(("reader:" + token).getBytes(UTF_8));
        AtomicInteger checks = new AtomicInteger();
        server.createContext(
                path + "/",
                exchange -> {
                    try (exchange) {
                        if (!auth.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                            exchange.getResponseHeaders()
                                    .set("WWW-Authenticate", "Basic realm=\"skills\"");
                            exchange.sendResponseHeaders(401, -1);
                            return;
                        }
                        try (Git git = Git.open(workTree.toFile())) {
                            UploadPack pack = new UploadPack(git.getRepository());
                            pack.setBiDirectionalPipe(false);
                            if (exchange.getRequestMethod().equals("GET")) {
                                checks.incrementAndGet();
                                exchange.getResponseHeaders()
                                        .set(
                                                "Content-Type",
                                                "application/x-git-upload-pack-advertisement");
                                exchange.sendResponseHeaders(200, 0);
                                pack.sendAdvertisedRefs(
                                        new PacketLineOutRefAdvertiser(
                                                new PacketLineOut(exchange.getResponseBody())),
                                        "git-upload-pack");
                            } else {
                                exchange.getResponseHeaders()
                                        .set(
                                                "Content-Type",
                                                "application/x-git-upload-pack-result");
                                exchange.sendResponseHeaders(200, 0);
                                var input = exchange.getRequestBody();
                                if ("gzip"
                                        .equals(
                                                exchange.getRequestHeaders()
                                                        .getFirst("Content-Encoding"))) {
                                    input = new GZIPInputStream(input);
                                }
                                pack.upload(
                                        new ByteArrayInputStream(input.readAllBytes()),
                                        exchange.getResponseBody(),
                                        null);
                            }
                        }
                    }
                });
        return checks;
    }

    private void publish(Path workTree, String skill) throws Exception {
        try (Git git = Git.init().setInitialBranch("main").setDirectory(workTree.toFile()).call()) {
            Path dir = Files.createDirectories(workTree.resolve(skill));
            Files.writeString(
                    dir.resolve("SKILL.md"),
                    "---\nname: " + skill + "\ndescription: Test skill\n---\n# Test\n");
            git.add().addFilepattern(".").call();
            git.commit().setMessage(skill).call();
        }
    }
}
