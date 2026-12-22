# 本地 Durable 快速开始

[English](README.en.md) · [返回示例总览](../../README.md)

该示例将 `HarnessAgent` 通过 `AgentScopeAdapter.forHarness` 接入 `DurableRuntime`，使用 SQLite 保存 Session 和 Turn。Spring Boot 提供命令行入口。离线模型固定回复 `Durable hello`，无需 API Key。

## 运行

准备 JDK 17 或以上版本和 Maven，在仓库根目录执行：

```sh
bash agentscope-examples/durable/integrated/quickstart/run.sh
```

[QuickstartExample.java](src/main/java/io/agentscope/durable/examples/quickstart/QuickstartExample.java) 包含 Agent 工厂、请求受理、Session 事件订阅和恢复逻辑。脚本创建临时数据目录，依次启动三个 JVM。

| 启动 | 操作 | 预期输出 |
| --- | --- | --- |
| 1 | `createSession` 后用 `submit` 受理请求，保存打印的 `turn`，关闭 Runtime | `status=QUEUED`，`modelInvocations=0` |
| 2 | 从原目录用 `getSession`、`getTurn` 找回任务，订阅快照及后续事件，调用 `runtime.start()` 和 `turn.await(...)` | 同一 `turn`，`status=SUCCEEDED`，`modelInvocations=1` |
| 3 | 按同一 Turn ID 查看已保存的答复和运行记录 | `answer=Durable hello`，`modelInvocations=0` |

## 手动运行与配置

Maven 构建模块 `agentscope-durable-example-quickstart` 后，可单独运行 JAR 来保留数据。以下命令从仓库根目录执行，第一次请使用新目录。第二次把 `TURN_ID` 设为第一次输出的实际值。

```sh
jar=agentscope-examples/durable/integrated/quickstart/target/agentscope-durable-example-quickstart.jar
java -jar "$jar" --durable.quickstart.data-directory=./durable-demo --durable.quickstart.start-runtime=false
TURN_ID='第一次输出的 turn 值'
java -jar "$jar" --durable.quickstart.data-directory=./durable-demo --durable.quickstart.turn-id="$TURN_ID"
```

直接运行 JAR 时默认提交并执行。可用配置前缀为 `durable.quickstart`，包括 `data-directory`、`namespace`、`session-id`、`request-id`、`timeout`、`start-runtime`（默认 true）和 `turn-id`（可选）。设置 `turn-id` 后，示例打开主 Thread 上已存在的 Turn。省略该参数时，相同请求 ID 和输入会找回原有提交。

如果业务需要把一个 Turn 的工作派给后台 Worker，先在 Router 上声明 Worker 列表，再把根定义交给同一个 `DurableRuntime`。本地与远程 Worker 的完整接入示例见 [Durable 指南](../../../../docs/dev/zh/docs/durable/applications/super-agent.md#独立运行的-job)。
