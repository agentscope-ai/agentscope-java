---
title: "可运行的集成示例"
description: "运行 HTTP、MCP、Sandbox 和分离部署示例。"
en_link: /v2.1.0-beta2/en/docs/durable/examples/catalog
---

## 运行示例

示例位于 `agentscope-examples/durable`，归属 Examples Maven 聚合模块。
Durable 的 `durable-standalone` profile 也显式纳入这些示例，用于独立构建和检查。
每个场景的启动器位于 `agentscope-examples/durable/{integrated|brain-hands}/{scenario}/run.sh`。
integrated 包含 quickstart、http-server 和 tool-in-sandbox；brain-hands 包含 `sse-sandbox-tests`（通过 SSE 执行沙箱测试）、`tool-in-sandbox`（通过 RocketMQ 或 SSE 恢复沙箱执行）和 `mcp-tool`（通过 RocketMQ Hands 查询 MCP 服务）。
从仓库根目录运行：

```sh
bash agentscope-examples/durable/integrated/quickstart/run.sh
bash agentscope-examples/durable/integrated/http-server/run.sh
bash agentscope-examples/durable/integrated/tool-in-sandbox/run.sh
bash agentscope-examples/durable/brain-hands/mcp-tool/run.sh --compile-only
bash agentscope-examples/durable/brain-hands/tool-in-sandbox/run.sh --compile-only
```

运行 SSE 沙箱测试示例时，在终端一启动 Brain。看到监听地址后，在终端二启动 Hands。模型离线运行，Hands 使用 Python 3 和 POSIX shell 运行工作区 doctest。

```sh
bash agentscope-examples/durable/brain-hands/sse-sandbox-tests/run.sh brain http://127.0.0.1:8088/hands/
bash agentscope-examples/durable/brain-hands/sse-sandbox-tests/run.sh hands http://127.0.0.1:8088/hands/
```

一体式 `tool-in-sandbox` 启动器先后启动应用两次，每次都在同一进程中运行 Brain 和 Hands。第二次启动会恢复第一次受理的工作。

分离部署时，向启动器传入 `<brain|hands> <endpoint> [data-directory]`，它会运行对应的 `${artifact}-brain.jar` 或 `${artifact}-hands.jar`。RocketMQ 场景先启动 Hands，再在另一个终端启动 Brain。

RocketMQ 示例需要可用的 Broker、Topic 和消费组。
