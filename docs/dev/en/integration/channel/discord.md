---
title: Discord Channel
zh_link: /dev/zh/integration/channel/discord
---

`agentscope-extensions-channel-discord` connects a Harness Agent to Discord bot DMs and guild channels using a Gateway WebSocket and the Discord REST API. It does not require a public webhook endpoint.

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-channel-discord</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## Quickstart

Create a bot application using the Discord Developer Portal and configure it for Gateway message events (including Message Content when available for your app). Install the bot in the guilds where it should respond and grant the ordinary message and attachment access needed there. Keep the bot token outside source code.

```java
DiscordChannel channel = DiscordChannel.fromProperties(
    "discord",
    ChannelConfig.builder("discord")
        .defaultAgentId("main")
        .dmScope(DmScope.PER_PEER)
        .build(),
    Map.of(
        "botToken", System.getenv("DISCORD_BOT_TOKEN"),
        "applicationId", System.getenv("DISCORD_APPLICATION_ID"),
        "onlyAtReply", true
    ));

GatewayBootstrap gateway = GatewayBootstrap.builder()
    .agent("main", agent)
    .channel(channel)
    .build();

gateway.start();
// ...
gateway.stop();
```

## Configuration

| Property | Required | Default | Description |
| --- | --- | --- | --- |
| `botToken` | Yes | — | Bot token configured in the Discord developer application (also accepts `bot_token`). |
| `applicationId` | Yes | — | Discord application ID, carried as the channel account context (also accepts `application_id`). |
| `onlyAtReply` | No | `true` | In guild channels, respond only when the bot appears in the incoming mention list. DMs are unaffected. Also accepts `only_at_reply`. |
| `apiBase` | No | `https://discord.com/api/v10` | Discord REST API base. |

The channel recognizes its own bot user after the Gateway Ready event and drops self-authored messages. It strips only its own mention markers from the incoming text. DMs route by the Discord user ID and reply to the originating DM channel; guild messages carry the guild ID, channel ID, sender ID, and any member role IDs for the existing channel routing rules. The channel reuses the process-local `IdempotencyStore`, `BotLoopGuard`, and fixed-token `AccessTokenStore`; Discord bot tokens do not use a refresh-token exchange.

## Attachments and replies

Incoming attachments are downloaded into Base64-backed image, audio, video, or generic data blocks. The adapter preserves attachment order, skips failed downloads, and forwards remaining content. Files are limited to 25 MiB per attachment.

Replies are sent sequentially in content-block order. Text is split into messages of at most 2000 characters (without splitting a Unicode surrogate pair). Base64-backed file and media blocks are uploaded as multipart attachments. URL-backed outbound media is not downloaded automatically. Bulk mentions are not sent automatically by replies.

## Lifecycle and scope

The channel opens one Discord Gateway connection per bot process, sends heartbeats, and resumes the session when possible after a recoverable disconnect. Stop the channel when shutting down the application. A bounded inbound queue keeps agent turns separate from Gateway heartbeat processing; overload is reported in logs.

This version supports ordinary messaging and attachments only. Multi-shard/multi-node coordination and interactive tool approval buttons are separate follow-up work.
