---
title: Discord Channel
en_link: /dev/en/integration/channel/discord
---

`agentscope-extensions-channel-discord` 通过 Discord Gateway WebSocket 和 REST API 将 Harness Agent 接入 bot 私聊及服务器频道，无需公开 webhook 地址。

## 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-channel-discord</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

## 快速开始

在 Discord Developer Portal 创建 bot 应用，配置 Gateway 消息事件（在应用获准使用时启用 Message Content）。将 bot 安装到需要响应的服务器，并授予所需的普通消息和附件访问权限。不要将 bot token 写入源码。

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

## 配置

| 属性 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `botToken` | 是 | — | Discord 开发者应用配置的 bot token，也支持 `bot_token`。 |
| `applicationId` | 是 | — | Discord 应用 ID，作为 channel 的账号上下文，也支持 `application_id`。 |
| `onlyAtReply` | 否 | `true` | 服务器频道仅在入站消息的提及列表中包含 bot 时响应；私聊不受影响，也支持 `only_at_reply`。 |
| `apiBase` | 否 | `https://discord.com/api/v10` | Discord REST API 基础地址。 |

在 Gateway Ready 事件后，channel 识别当前 bot 用户并忽略自身发送的消息。入站文本仅移除对当前 bot 的提及标记。私聊按 Discord 用户 ID 路由，并回复到原私聊频道；服务器消息分别携带服务器 ID、频道 ID、发送者 ID 以及已有频道路由规则使用的成员角色 ID。适配器复用进程内的 `IdempotencyStore`、`BotLoopGuard` 和固定 token 的 `AccessTokenStore`；Discord bot token 不需要通过平台接口刷新。

## 附件和回复

入站附件下载为 Base64 图片、音频、视频或通用数据块。适配器保持附件顺序，下载失败时跳过该附件并传递其余内容。每个附件最多 25 MiB。

回复按内容块顺序依次发送。文本拆分为不超过 2000 个字符的消息（不会拆开 Unicode 代理对）。Base64 文件和媒体块通过 multipart 上传；不会自动下载 URL 类型的出站媒体。回复不会自动触发批量提及。

## 生命周期与范围

每个 bot 进程建立一个 Discord Gateway 连接，发送心跳，并在可恢复断开后尽可能恢复会话。应用关闭时请停止 channel。有界入站队列将 Agent 执行与 Gateway 心跳处理分离，过载情况会记录日志。

当前版本仅支持普通消息及附件。多节点、多分片协调和交互式工具审批按钮为后续独立工作。
