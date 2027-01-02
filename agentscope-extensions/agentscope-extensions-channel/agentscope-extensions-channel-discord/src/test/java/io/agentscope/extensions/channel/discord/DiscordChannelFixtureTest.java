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
package io.agentscope.extensions.channel.discord;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.journal.InMemoryThreadJournalStore;
import io.agentscope.core.message.AudioBlock;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.DataBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.VideoBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.extensions.channel.common.IdempotencyStore;
import io.agentscope.extensions.channel.common.InMemoryAccessTokenStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.gateway.Gateway;
import io.agentscope.harness.agent.gateway.GatewayBootstrap;
import io.agentscope.harness.agent.gateway.MsgContext;
import io.agentscope.harness.agent.gateway.channel.ChannelBinding;
import io.agentscope.harness.agent.gateway.channel.ChannelConfig;
import io.agentscope.harness.agent.gateway.channel.DmScope;
import io.agentscope.harness.agent.gateway.channel.InboundMessage;
import io.agentscope.harness.agent.gateway.channel.OutboundAddress;
import io.agentscope.harness.agent.gateway.channel.Peer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/** Real loopback HTTP and WebSocket protocol fixtures; no live Discord or model services. */
@Timeout(30)
class DiscordChannelFixtureTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final byte[] FILE_BYTES = {0, 1, 2, -1, 42};
    private DisposableServer server;
    private DiscordChannel channel;
    private String base;
    private final BlockingQueue<Session> sockets = new LinkedBlockingQueue<>();
    private final BlockingQueue<Post> posts = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> downloads = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> dmRecipients = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> discoveryTokens = new LinkedBlockingQueue<>();
    private final AtomicInteger connections = new AtomicInteger();
    private final AtomicInteger rateLimitOnce = new AtomicInteger();
    private volatile boolean omitFirstHeartbeatAck;
    private volatile long discoveryDelayMs;

    @BeforeEach
    void startFixture() {
        server =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .route(
                                routes ->
                                        routes.get(
                                                        "/api/v10/gateway/bot",
                                                        (req, res) -> {
                                                            discoveryTokens.add(
                                                                    req.requestHeaders()
                                                                            .get("Authorization"));
                                                            return res.header(
                                                                            "Content-Type",
                                                                            "application/json")
                                                                    .sendString(
                                                                            Mono.delay(
                                                                                            Duration
                                                                                                    .ofMillis(
                                                                                                            discoveryDelayMs))
                                                                                    .map(
                                                                                            ignored ->
                                                                                                    "{\"url\":\""
                                                                                                            + gatewayUrl()
                                                                                                            + "\",\"shards\":1}"));
                                                        })
                                                .ws(
                                                        "/gateway",
                                                        (in, out) -> {
                                                            Session session =
                                                                    new Session(
                                                                            !omitFirstHeartbeatAck
                                                                                    || connections
                                                                                                    .get()
                                                                                            > 0);
                                                            connections.incrementAndGet();
                                                            sockets.add(session);
                                                            session.emit(
                                                                    JSON.createObjectNode()
                                                                            .put("op", 10)
                                                                            .set(
                                                                                    "d",
                                                                                    JSON.createObjectNode()
                                                                                            .put(
                                                                                                    "heartbeat_interval",
                                                                                                    100)));
                                                            return Mono.when(
                                                                    out.sendString(
                                                                                    session.events
                                                                                            .asFlux())
                                                                            .then(),
                                                                    in.receive()
                                                                            .asString()
                                                                            .doOnNext(
                                                                                    raw ->
                                                                                            onFrame(
                                                                                                    session,
                                                                                                    read(
                                                                                                            raw)))
                                                                            .doFinally(
                                                                                    signal ->
                                                                                            session
                                                                                                    .events
                                                                                                    .tryEmitComplete())
                                                                            .then());
                                                        })
                                                .get(
                                                        "/attachment/{name}",
                                                        (req, res) -> {
                                                            downloads.add(req.param("name"));
                                                            if ("broken"
                                                                    .equals(req.param("name"))) {
                                                                return res.status(404).send();
                                                            }
                                                            return res.sendByteArray(
                                                                    Mono.just(FILE_BYTES));
                                                        })
                                                .post(
                                                        "/api/v10/users/@me/channels",
                                                        (req, res) ->
                                                                req.receive()
                                                                        .aggregate()
                                                                        .asString()
                                                                        .flatMap(
                                                                                body -> {
                                                                                    dmRecipients
                                                                                            .add(
                                                                                                    read(body)
                                                                                                            .path(
                                                                                                                    "recipient_id")
                                                                                                            .asText());
                                                                                    return res.header(
                                                                                                    "Content-Type",
                                                                                                    "application/json")
                                                                                            .sendString(
                                                                                                    Mono
                                                                                                            .just(
                                                                                                                    "{\"id\":\"501\"}"))
                                                                                            .then();
                                                                                }))
                                                .post(
                                                        "/api/v10/channels/{room}/messages",
                                                        (req, res) ->
                                                                req.receive()
                                                                        .aggregate()
                                                                        .asByteArray()
                                                                        .flatMap(
                                                                                body -> {
                                                                                    posts.add(
                                                                                            new Post(
                                                                                                    req
                                                                                                            .param(
                                                                                                                    "room"),
                                                                                                    req.requestHeaders()
                                                                                                            .get(
                                                                                                                    "Content-Type"),
                                                                                                    req.requestHeaders()
                                                                                                            .get(
                                                                                                                    "Authorization"),
                                                                                                    body));
                                                                                    if (rateLimitOnce
                                                                                                    .getAndUpdate(
                                                                                                            v ->
                                                                                                                    Math
                                                                                                                            .max(
                                                                                                                                    0,
                                                                                                                                    v
                                                                                                                                            - 1))
                                                                                            > 0) {
                                                                                        return res.status(
                                                                                                        429)
                                                                                                .header(
                                                                                                        "Content-Type",
                                                                                                        "application/json")
                                                                                                .sendString(
                                                                                                        Mono
                                                                                                                .just(
                                                                                                                        "{\"retry_after\":0.01}"))
                                                                                                .then();
                                                                                    }
                                                                                    return res.header(
                                                                                                    "Content-Type",
                                                                                                    "application/json")
                                                                                            .sendString(
                                                                                                    Mono
                                                                                                            .just(
                                                                                                                    "{\"id\":\"999\"}"))
                                                                                            .then();
                                                                                })))
                        .bindNow(Duration.ofSeconds(5));
        base = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void stopFixture() {
        if (channel != null) {
            channel.stop();
        }
        if (server != null) {
            server.disposeNow(Duration.ofSeconds(5));
        }
    }

    @Test
    void gatewayRoutesDmAndMentionedGuildAndUploadsReplyAttachments() throws Exception {
        CapturingGateway gateway = new CapturingGateway();
        InMemoryAccessTokenStore tokens = new InMemoryAccessTokenStore();
        IdempotencyStore dedup = new IdempotencyStore();
        channel =
                DiscordChannel.fromProperties(
                        "discord", routing(), properties(true), dedup, tokens);
        channel.init(gateway);
        channel.start();
        Session session = await(sockets);
        JsonNode identify = nextOp(session, 2);
        assertEquals("fixture-token", identify.path("d").path("token").asText());
        assertEquals((1 << 9) | (1 << 12) | (1 << 15), identify.path("d").path("intents").asInt());
        assertEquals("Bot fixture-token", await(discoveryTokens));
        assertEquals("fixture-token", tokens.get().value());

        // Neither the bot's own message nor an unmentioned guild message should be dispatched.
        session.emit(event(2, message("100", "900", "700", "800", "self", true)));
        session.emit(event(3, message("101", "12", "700", "800", "plain guild", false)));
        ObjectNode dm = message("102", "11", "501", null, "<@!900> hello", false);
        dm.withArray("attachments")
                .add(attachment("201", "photo.png", "image/png", "image"))
                .add(attachment("202", "sound.wav", "audio/wav", "audio"))
                .add(attachment("203", "clip.mp4", "video/mp4", "video"))
                .add(attachment("204", "report.pdf", null, "file"))
                .add(attachment("205", "bad.txt", "text/plain", "broken"));
        session.emit(event(4, dm));
        session.emit(event(5, dm)); // replay/duplicate id
        session.emit(event(6, message("103", "12", "700", "800", "<@900> guild hello", true)));

        Turn first = await(gateway.turns);
        assertEquals(Peer.direct("11"), first.inbound().peer());
        assertTrue(first.inbound().roles().isEmpty());
        assertEquals("11", first.context().userId());
        assertEquals("11", first.context().room());
        assertEquals("discord:DIRECT:11", first.address().to());
        List<ContentBlock> content = first.inbound().messages().get(0).getContent();
        assertEquals(5, content.size());
        assertInstanceOf(ImageBlock.class, content.get(0));
        assertArrayEquals(
                FILE_BYTES,
                Base64.getDecoder()
                        .decode(
                                ((Base64Source) ((ImageBlock) content.get(0)).getSource())
                                        .getData()));
        assertInstanceOf(AudioBlock.class, content.get(1));
        assertInstanceOf(VideoBlock.class, content.get(2));
        DataBlock file = assertInstanceOf(DataBlock.class, content.get(3));
        assertEquals("report.pdf", file.getName());
        assertEquals("application/octet-stream", ((Base64Source) file.getSource()).getMediaType());
        assertEquals("hello", ((TextBlock) content.get(4)).getText());

        Post text1 = await(posts);
        Post text2 = await(posts);
        Post filePost = await(posts);
        assertEquals("501", text1.room());
        assertEquals("501", text2.room());
        assertEquals("501", filePost.room());
        assertEquals(2000, read(text1.text()).path("content").asText().length());
        assertEquals(
                "a".repeat(2001),
                read(text1.text()).path("content").asText()
                        + read(text2.text()).path("content").asText());
        assertTrue(filePost.contentType().startsWith("multipart/form-data; boundary="));
        assertTrue(filePost.text().contains("name=\"files[0]\"; filename=\"answer.bin\""));
        assertTrue(filePost.text().contains("payload_json"));
        assertTrue(containsBytes(filePost.body(), FILE_BYTES));
        assertEquals("Bot fixture-token", filePost.authorization());

        Turn second = await(gateway.turns);
        assertEquals(Peer.channel("700"), second.inbound().peer());
        assertEquals("800", second.inbound().guild());
        assertTrue(second.inbound().roles().isEmpty());
        assertEquals("800", second.context().group());
        assertEquals("700", second.context().room());
        assertEquals("12", second.context().userId());
        assertEquals("guild hello", second.inbound().messages().get(0).getTextContent());
        assertEquals("discord:CHANNEL:700", second.address().to());
        assertEquals("700", await(posts).room());
        assertEquals(
                List.of("image", "audio", "video", "file", "broken"),
                List.of(
                        await(downloads),
                        await(downloads),
                        await(downloads),
                        await(downloads),
                        await(downloads)));
        assertNull(gateway.turns.poll(200, TimeUnit.MILLISECONDS));
        assertNull(dmRecipients.poll(200, TimeUnit.MILLISECONDS));

        // The persisted direct address uses the user id; proactive delivery resolves the actual DM.
        channel.deliver(first.address(), List.of(text("proactive")));
        assertEquals("11", await(dmRecipients));
        Post proactive = await(posts);
        assertEquals("501", proactive.room());
        assertEquals("proactive", read(proactive.text()).path("content").asText());
    }

    @Test
    void normalGuildMemberRolesAreAvailableForRouting() throws Exception {
        CapturingGateway gateway = new CapturingGateway();
        ChannelConfig config =
                ChannelConfig.builder("discord")
                        .defaultAgentId("main")
                        .dmScope(DmScope.PER_PEER)
                        .bindings(
                                List.of(
                                        ChannelBinding.forGuildRoles(
                                                "800", Set.of("321"), "support"),
                                        ChannelBinding.forGuild("800", "general")))
                        .build();
        channel = DiscordChannel.fromProperties("discord", config, properties(true));
        channel.init(gateway);
        channel.start();
        Session session = await(sockets);
        nextOp(session, 2);

        ObjectNode guild = message("130", "12", "700", "800", "<@900> support hello", true);
        guild.putObject("member").putArray("roles").add("321").add("322");
        session.emit(event(2, guild));
        Turn turn = await(gateway.turns);
        assertEquals("800", turn.inbound().guild());
        assertEquals(Set.of("321", "322"), turn.inbound().roles());
        assertEquals("support", turn.context().extra().get("agentId"));
        assertEquals("700", await(posts).room());

        session.emit(event(3, message("131", "12", "700", "800", "<@900> general hello", true)));
        Turn noMember = await(gateway.turns);
        assertTrue(noMember.inbound().roles().isEmpty());
        assertEquals("general", noMember.context().extra().get("agentId"));
        assertEquals("700", await(posts).room());

        session.emit(event(4, message("132", "12", "501", null, "direct hello", false)));
        Turn direct = await(gateway.turns);
        assertTrue(direct.inbound().roles().isEmpty());
        assertEquals("main", direct.context().extra().get("agentId"));
        assertEquals("501", await(posts).room());
    }

    @Test
    void heartbeatReconnectResumeAndStopAreLifecycleSafe() throws Exception {
        CapturingGateway gateway = new CapturingGateway();
        channel = DiscordChannel.fromProperties("discord", routing(), properties(false));
        channel.init(gateway);
        channel.start();
        channel.start();
        Session first = await(sockets);
        nextOp(first, 2);
        nextOp(first, 1);
        first.emit(event(2, message("104", "12", "700", "800", "no mention needed", false)));
        assertEquals(
                "no mention needed",
                await(gateway.turns).inbound().messages().get(0).getTextContent());
        await(posts);
        first.emit(JSON.createObjectNode().put("op", 7));

        Session resumed = await(sockets);
        JsonNode resume = nextOp(resumed, 6);
        assertEquals("fixture-session", resume.path("d").path("session_id").asText());
        assertEquals(2, resume.path("d").path("seq").asInt());
        resumed.emit(event(4, message("104", "12", "700", "800", "no mention needed", false)));
        resumed.emit(event(5, message("105", "12", "700", "800", "new", false)));
        assertEquals("new", await(gateway.turns).inbound().messages().get(0).getTextContent());
        await(posts);
        assertNull(gateway.turns.poll(200, TimeUnit.MILLISECONDS));
        channel.stop();
        channel.stop();
        assertNull(sockets.poll(1200, TimeUnit.MILLISECONDS));
        assertEquals(2, connections.get());

        // Restarting the same channel opens a fresh connection, not the old stopped session.
        channel.start();
        Session restarted = await(sockets);
        nextOp(restarted, 2);
        assertEquals(3, connections.get());
    }

    @Test
    void missingHeartbeatAckReconnectsAndResumes() throws Exception {
        omitFirstHeartbeatAck = true;
        channel = DiscordChannel.fromProperties("discord", routing(), properties(true));
        channel.init(new CapturingGateway());
        channel.start();
        Session first = await(sockets);
        nextOp(first, 2);
        nextOp(first, 1);
        Session replacement = await(sockets);
        assertEquals(
                "fixture-session", nextOp(replacement, 6).path("d").path("session_id").asText());
        nextOp(replacement, 1);
        assertEquals(2, connections.get());
    }

    @Test
    void stopWhileDiscoveryIsPendingDoesNotOpenAStaleConnection() throws Exception {
        discoveryDelayMs = 500;
        channel = DiscordChannel.fromProperties("discord", routing(), properties(true));
        channel.init(new CapturingGateway());
        channel.start();
        await(discoveryTokens);
        channel.stop();
        assertNull(sockets.poll(800, TimeUnit.MILLISECONDS));
        discoveryDelayMs = 0;
        channel.start();
        Session actual = await(sockets);
        nextOp(actual, 2);
        assertEquals(1, connections.get());
    }

    @Test
    void dispatchRetriesAPlatformRateLimitWithoutDuplicatingAgentTurn() throws Exception {
        CapturingGateway gateway = new CapturingGateway();
        channel = DiscordChannel.fromProperties("discord", routing(), properties(true));
        channel.init(gateway);
        rateLimitOnce.set(1);
        Msg reply =
                channel.dispatch(
                                InboundMessage.channel(
                                        "discord",
                                        "700",
                                        "12",
                                        "800",
                                        List.of(
                                                Msg.builder()
                                                        .role(MsgRole.USER)
                                                        .textContent("test")
                                                        .build())))
                        .block(Duration.ofSeconds(5));
        assertNotNull(reply);
        assertEquals("700", await(posts).room());
        assertEquals("700", await(posts).room());
        await(gateway.turns);
        assertNull(gateway.turns.poll(150, TimeUnit.MILLISECONDS));
    }

    @Test
    void realGatewayBootstrapAndHarnessAgentEntryPoint(@TempDir Path workspace) throws Exception {
        BlockingQueue<List<Msg>> modelInputs = new LinkedBlockingQueue<>();
        Model model =
                new Model() {
                    @Override
                    public String getModelName() {
                        return "discord-fixture";
                    }

                    @Override
                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        modelInputs.add(List.copyOf(messages));
                        return Flux.just(
                                ChatResponse.builder()
                                        .content(
                                                List.of(
                                                        TextBlock.builder()
                                                                .text("real gateway reply")
                                                                .build()))
                                        .finishReason("stop")
                                        .build());
                    }
                };
        channel = DiscordChannel.fromProperties("discord", routing(), properties(true));
        try (HarnessAgent agent =
                HarnessAgent.builder()
                        .name("main")
                        .model(model)
                        .workspace(workspace)
                        .threadJournalStore(new InMemoryThreadJournalStore())
                        .disableSubagents()
                        .build()) {
            GatewayBootstrap bootstrap =
                    GatewayBootstrap.builder().agent("main", agent).channel(channel).build();
            try {
                bootstrap.start();
                Session session = await(sockets);
                nextOp(session, 2);
                session.emit(event(2, message("120", "11", "501", null, "actual entry", false)));
                assertTrue(
                        await(modelInputs).stream()
                                .anyMatch(m -> m.getTextContent().contains("actual entry")));
                Post post = await(posts);
                assertEquals("501", post.room());
                assertEquals("real gateway reply", read(post.text()).path("content").asText());
            } finally {
                bootstrap.stop();
            }
        }
    }

    private Map<String, Object> properties(boolean onlyAtReply) {
        return Map.of(
                "botToken",
                "fixture-token",
                "applicationId",
                "901",
                "only_at_reply",
                onlyAtReply,
                "apiBase",
                base + "/api/v10");
    }

    private static ChannelConfig routing() {
        return ChannelConfig.builder("discord")
                .defaultAgentId("main")
                .dmScope(DmScope.PER_PEER)
                .build();
    }

    private String gatewayUrl() {
        return "ws://127.0.0.1:" + server.port() + "/gateway";
    }

    private void onFrame(Session session, JsonNode frame) {
        int opcode = frame.path("op").asInt();
        if (opcode == 2) {
            ObjectNode ready =
                    JSON.createObjectNode()
                            .put("session_id", "fixture-session")
                            .put("resume_gateway_url", gatewayUrl());
            ready.putObject("user").put("id", "900");
            session.emit(dispatch(1, "READY", ready));
        } else if (opcode == 6) {
            session.emit(dispatch(3, "RESUMED", JSON.createObjectNode()));
        } else if (opcode == 1 && session.ackHeartbeats) {
            session.emit(JSON.createObjectNode().put("op", 11));
        }
        // Notify the test only after the fixture's protocol response is queued.
        session.frames.add(frame);
    }

    private ObjectNode attachment(String id, String name, String mime, String path) {
        ObjectNode node =
                JSON.createObjectNode()
                        .put("id", id)
                        .put("filename", name)
                        .put("url", base + "/attachment/" + path)
                        .put("size", FILE_BYTES.length);
        if (mime != null) {
            node.put("content_type", mime);
        }
        return node;
    }

    private static ObjectNode message(
            String id, String user, String room, String guild, String text, boolean mentioned) {
        ObjectNode node =
                JSON.createObjectNode().put("id", id).put("channel_id", room).put("content", text);
        node.putObject("author").put("id", user);
        if (guild != null) {
            node.put("guild_id", guild);
        }
        if (mentioned) {
            node.putArray("mentions").addObject().put("id", "900");
        } else {
            node.putArray("mentions");
        }
        node.putArray("attachments");
        return node;
    }

    private static ObjectNode event(int seq, ObjectNode data) {
        return dispatch(seq, "MESSAGE_CREATE", data);
    }

    private static ObjectNode dispatch(int seq, String type, ObjectNode data) {
        ObjectNode result = JSON.createObjectNode().put("op", 0).put("s", seq).put("t", type);
        result.set("d", data);
        return result;
    }

    private static JsonNode read(String raw) {
        try {
            return JSON.readTree(raw);
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }

    private static <T> T await(BlockingQueue<T> queue) throws InterruptedException {
        T value = queue.poll(8, TimeUnit.SECONDS);
        assertNotNull(value, "Timed out waiting for local fixture");
        return value;
    }

    private static JsonNode nextOp(Session session, int opcode) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            JsonNode next = session.frames.poll(200, TimeUnit.MILLISECONDS);
            if (next != null && next.path("op").asInt() == opcode) {
                return next;
            }
        }
        throw new AssertionError("Did not receive gateway opcode " + opcode);
    }

    private static boolean containsBytes(byte[] all, byte[] part) {
        for (int start = 0; start <= all.length - part.length; start++) {
            boolean match = true;
            for (int offset = 0; offset < part.length; offset++) {
                match &= all[start + offset] == part[offset];
            }
            if (match) {
                return true;
            }
        }
        return false;
    }

    private static Msg text(String value) {
        return Msg.builder().role(MsgRole.ASSISTANT).textContent(value).build();
    }

    private record Post(String room, String contentType, String authorization, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private static final class Session {
        final Sinks.Many<String> events = Sinks.many().unicast().onBackpressureBuffer();
        final BlockingQueue<JsonNode> frames = new LinkedBlockingQueue<>();
        final boolean ackHeartbeats;

        Session(boolean ackHeartbeats) {
            this.ackHeartbeats = ackHeartbeats;
        }

        synchronized void emit(JsonNode event) {
            events.tryEmitNext(event.toString());
        }
    }

    private record Turn(MsgContext context, OutboundAddress address, InboundMessage inbound) {}

    private static final class CapturingGateway implements Gateway {
        final BlockingQueue<Turn> turns = new LinkedBlockingQueue<>();

        @Override
        public void bindMainAgent(HarnessAgent agent) {}

        @Override
        public Mono<Msg> run(MsgContext context, List<Msg> messages) {
            throw new AssertionError("full routing metadata is expected");
        }

        @Override
        public Mono<Msg> run(
                MsgContext context,
                List<Msg> messages,
                OutboundAddress address,
                RuntimeContext runtimeContext,
                InboundMessage inbound) {
            return Mono.fromSupplier(
                    () -> {
                        turns.add(new Turn(context, address, inbound));
                        if (messages.get(0).getTextContent().equals("hello")) {
                            return Msg.builder()
                                    .role(MsgRole.ASSISTANT)
                                    .content(
                                            TextBlock.builder().text("a".repeat(2001)).build(),
                                            DataBlock.builder()
                                                    .name("answer.bin")
                                                    .source(
                                                            new Base64Source(
                                                                    "application/octet-stream",
                                                                    Base64.getEncoder()
                                                                            .encodeToString(
                                                                                    FILE_BYTES)))
                                                    .build())
                                    .build();
                        }
                        return text("ok");
                    });
        }
    }
}
