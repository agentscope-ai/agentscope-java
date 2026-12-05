# Durable Spring Boot 示例

[English](README.en.md)

`io.agentscope:durable` 示例聚合模块按 Brain 与 Hands 的部署方式组织示例。`integrated` 和
`brain-hands` 是 Maven 分类聚合模块；每个叶子场景有独立的依赖、配置和测试。

这些模块归属 `agentscope-examples` Maven 聚合模块。Durable 的 `durable-standalone`
profile 也显式纳入本目录，使启动脚本及 `make -C agentscope-durable check` 继续连同库依赖
一起构建示例；库模块不依赖示例模块。

```text
agentscope-examples/durable/
├── integrated/                 # 不通过队列拆分 Brain 与 Hands
│   ├── quickstart/             # 最小进程内集成
│   ├── http-server/            # HTTP API 与 SSE 宿主
│   └── tool-in-sandbox/        # 同 JVM Brain + Sandbox 工具，跨重启恢复
└── brain-hands/                # Brain 与 Hands 独立进程
    ├── sse-sandbox-tests/      # SSE + Sandbox doctest
    ├── mcp-tool/               # RocketMQ + MCP 服务状态查询
    └── tool-in-sandbox/        # RocketMQ 或 SSE + Sandbox 工具
```

目录按 Brain 与 Hands 是否部署在不同进程中划分。
`integrated/tool-in-sandbox` 的 `start` 和 `resume` 是先后运行的两个 JVM，每个 JVM 内仍是一体装配。
`http-server` 是 API-only 宿主，不启动 Brain，也没有队列 Worker。

[Super Agent 示例](../super-agent/README.md) 展示了如何用 Durable 在进程重启后继续跟进客服工单 CS-0317。

## 一体式：integrated

| 场景 | 演示内容 | artifactId | 配置前缀 |
| --- | --- | --- | --- |
| [`quickstart`](integrated/quickstart/README.md) | 进程内 Brain；同一请求跨重启只调用模型一次 | `agentscope-durable-example-quickstart` | `durable.quickstart` |
| [`http-server`](integrated/http-server/README.md) | Spring Boot HTTP API、取消、历史查询与 SSE | `agentscope-durable-example-http-server` | `durable.http-server` |
| [`tool-in-sandbox`](integrated/tool-in-sandbox/README.md) | 同 JVM Brain → Sandbox 工具 → Brain，恢复原执行并安全清理 | `agentscope-durable-example-tool-in-sandbox` | `durable.tool-in-sandbox` |

```sh
bash agentscope-examples/durable/integrated/quickstart/run.sh
bash agentscope-examples/durable/integrated/http-server/run.sh
bash agentscope-examples/durable/integrated/tool-in-sandbox/run.sh
```

## 双进程部署：brain-hands

| 场景 | 演示内容 | artifactId | 配置前缀 |
| --- | --- | --- | --- |
| [`sse-sandbox-tests`](brain-hands/sse-sandbox-tests/README.md) | Brain 提交测试命令，Hands 在会话沙箱中执行并回传报告 | `agentscope-durable-example-sse-sandbox-tests` | `durable.sse-sandbox-tests` |
| [`mcp-tool`](brain-hands/mcp-tool/README.md) | Hands 通过 Streamable HTTP 查询独立 MCP 服务，经 RocketMQ 将结果回传 Brain | `agentscope-durable-example-mcp-tool` | `durable.mcp-tool` |
| [`tool-in-sandbox`](brain-hands/tool-in-sandbox/README.md) | 通过 RocketMQ 5 消息队列（默认）或 SSE/HTTP 调用 Hands 沙箱工具 | `agentscope-durable-example-brain-hands-tool-in-sandbox` | `durable.brain-hands-tool-in-sandbox` |

每个场景保留一个 Maven 模块，但 Brain 与 Hands 有各自的 Java 启动类和示例文件，分别打包为
`<artifactId>-brain.jar` 和 `<artifactId>-hands.jar`。不再通过 `role` 参数切换职责，也不在一个
`run()` 中混合两边的资源装配。Brain 配置 Agent、Runtime 和远程执行器。Hands 配置 Worker，以及 MCP 连接或沙箱 Provider。两边使用不同数据目录，通过 SSE/HTTP 或 RocketMQ 交换执行请求和结果。

首次体验双进程部署可以运行 SSE 沙箱示例。在终端一启动 Brain，看到监听地址后在终端二启动 Hands。Hands 需要 Python 3 和 POSIX shell。

```sh
bash agentscope-examples/durable/brain-hands/sse-sandbox-tests/run.sh brain http://127.0.0.1:8088/hands/
bash agentscope-examples/durable/brain-hands/sse-sandbox-tests/run.sh hands http://127.0.0.1:8088/hands/
```

脚本参数为 `<brain|hands> <endpoint> [data-directory]`，可选第三个参数指定该进程的数据目录。
`run.sh` 选择对应 JAR，不向 Java 传递角色配置。也可以直接用 `java -jar` 启动各自的 JAR；
具体入口、Broker 准备、MCP 连接和沙箱操作见场景说明。只构建示例时可运行以下命令：

```sh
bash agentscope-examples/durable/brain-hands/sse-sandbox-tests/run.sh --compile-only
bash agentscope-examples/durable/brain-hands/mcp-tool/run.sh --compile-only
bash agentscope-examples/durable/brain-hands/tool-in-sandbox/run.sh --compile-only
```

## 构建与运行

从仓库根目录执行，以 `quickstart` 为例：

```sh
mvn -B -ntp -T1C \
  -pl :agentscope-durable-example-quickstart -am package

java -jar agentscope-examples/durable/integrated/quickstart/target/agentscope-durable-example-quickstart.jar \
  --durable.quickstart.data-directory=./durable-quickstart-data
```

每个分类目录的 `pom.xml` 聚合其子模块。在 `-pl` 中用逗号分隔所需场景的 artifactId，并保留
`-am` 构建依赖。Spring Boot 命令行参数、环境变量和外部 `application.yml` 均可覆盖默认配置。

## 离线验证

以下命令仅选择示例包下的测试，不要求上游模块的完整集成验收环境：

```sh
mvn -B -ntp -T1 \
  -pl :agentscope-durable-example-quickstart,:agentscope-durable-example-http-server,:agentscope-durable-example-tool-in-sandbox,:agentscope-durable-example-mcp-tool,:agentscope-durable-example-sse-sandbox-tests,:agentscope-durable-example-brain-hands-tool-in-sandbox \
  -am -Djacoco.skip=true \
  '-Dtest=%regex[io/agentscope/durable/examples/.*Test.class]' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

HTTP 测试在随机端口启动真实 Reactor Netty，检查跨客户端提交、查询、取消及 SSE。队列测试使用本地工具和
内存传输验证结果回灌、恢复和幂等性，并检查两种 Spring 入口的装配隔离；不替代真实 RocketMQ SDK、
Broker 或多机故障验收。所有示例均无需模型 API Key。

这些模块只展示宿主集成，不加入框架 BOM，也不应成为业务应用的运行时依赖。
