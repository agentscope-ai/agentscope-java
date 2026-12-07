# 通过 RocketMQ Hands 查询 MCP 服务

[English](README.en.md) · [返回总览](../../README.md)

Brain 给离线 ReAct Agent 注册 `service_status` 契约。Agent 查询 billing 服务状态时，Brain 通过 RocketMQ 把请求发给 Hands。Hands 校验绑定，借用 Streamable HTTP 连接，调用独立 MCP Server 的 `get_service_status(service="billing")`。Brain 打印服务端实际返回的文本。

工具实现和服务数据位于 [status_server.py](status_server.py)。两个 JVM 使用同一份版本化的 [tools/list 工具描述](src/main/resources/get_service_status.json)。只有 Hands 需要配置 MCP 地址并能访问该服务。

## 基础设施

按 [RocketMQ 官方快速开始](https://rocketmq.apache.org/docs/quick-start/) 准备 Java 17+、Maven、
支持 LiteTopic 的 Broker 与独立 Cluster Proxy。配置可访问的 **gRPC Proxy endpoint**，
并创建以下 Topic。

- `durable-turn-ready`（NORMAL）
- `durable-turn-signal`
- `durable-turn-owner`
- `durable-hands-commands`
- `durable-hands-controls`
- `durable-hands-updates`

Topic 和消费组由默认 MQ namespace `durable` 与 executor route `hands` 派生。
按 [Durable LiteTopic 配置](../../../../docs/dev/zh/docs/harness/durable.md) 为各 Topic 配置消费组和收发权限。LITE 的 owner 组使用显式订阅，其他 LITE 组使用 wildcard。脚本不创建基础设施、不配置凭证；生产宿主应在
`ClientConfiguration` 中增加鉴权与 TLS。不要让独立 Brain 数据库混用同一消费组。

## 构建和运行

准备 Java 17+ 和 Maven，在仓库根目录构建两个 JAR。

```sh
bash agentscope-examples/durable/brain-hands/mcp-tool/run.sh --compile-only
```

在终端一使用 Python 3.10+ 启动示例 MCP Server。

```sh
python3 -m venv /tmp/durable-mcp-venv
/tmp/durable-mcp-venv/bin/python -m pip install 'mcp==1.26.0'
/tmp/durable-mcp-venv/bin/python agentscope-examples/durable/brain-hands/mcp-tool/status_server.py
```

Broker 就绪后，在终端二启动 Hands，在终端三启动 Brain。

```sh
# Hands
java -jar agentscope-examples/durable/brain-hands/mcp-tool/target/agentscope-durable-example-mcp-tool-hands.jar
```

```sh
# Brain
java -jar agentscope-examples/durable/brain-hands/mcp-tool/target/agentscope-durable-example-mcp-tool-brain.jar --durable.mcp-tool.timeout=60s
```

RocketMQ gRPC 地址默认为 `localhost:8081`，可以在两端通过 `--durable.mcp-tool.endpoint=<host:port>` 指定。Brain 默认使用 8 秒的调度长轮询，可通过 `--durable.mcp-tool.receive-wait` 与 Proxy 配置对齐。MCP 地址默认为 `http://127.0.0.1:8765/mcp`，同一工具部署在其他位置时，在 Hands 设置 `MCP_SERVER_URL`。如果工具描述发生变化，需要更新并部署两端使用的冻结契约。

Hands 输出 `mcp-tool hands ready`。Brain 输出 `status=SUCCEEDED` 和 `billing: operational` 后退出。两端分别在 `durable-mcp-tool-data/` 下保存自己的 SQLite 数据。使用原目录和相同的 request ID 重启会读取原 Turn。在 Brain 上指定 `--durable.mcp-tool.request-id=request-2` 可以发起新的查询。按 Ctrl+C 停止 Hands 和 MCP Server。

## 运行测试

```sh
mvn -B -ntp -T1C -pl :agentscope-durable-example-mcp-tool -am test \
  -Dtest=McpRoundTripTest,McpToolExampleTest -Dsurefire.failIfNoSpecifiedTests=false
```

测试使用内存命令传输和受控 MCP 客户端，经过示例中的 Brain 和 Hands 装配，验证参数转发、MCP 结果回灌、重复投递以及重启后交付已入账结果。普通 MCP 调用在 Hands 记录结果前丢失应答时，执行状态可能为 `UNKNOWN`。
