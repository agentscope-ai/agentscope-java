# Brain 与 Hands 通过 SSE 和 HTTP 执行 Echo 工具

[English](README.en.md)

Brain 运行离线 ReAct Agent。Hands 主动连接 Brain 的 `GET /hands/commands/stream` 接收工具命令，写入自己的 SQLite 执行账本后通过 `POST /hands/receipts` 确认接收，再通过 `POST /hands/events` 回传执行结果。Agent 将工具返回的文本作为最终回答。

准备 Java 17+ 和 Maven，在仓库根目录构建两个可执行 JAR。

```sh
bash agentscope-examples/durable/brain-hands/sse-echo-tool/run.sh --compile-only
```

在终端一启动 Brain。它会提交一个 Turn，最多等待 Hands 两分钟。

```sh
java -jar agentscope-examples/durable/brain-hands/sse-echo-tool/target/agentscope-durable-example-sse-echo-tool-brain.jar
```

看到 `Brain listening at http://127.0.0.1:8088/hands/` 后，在终端二从同一仓库根目录启动 Hands。

```sh
java -jar agentscope-examples/durable/brain-hands/sse-echo-tool/target/agentscope-durable-example-sse-echo-tool-hands.jar
```

Hands 会打印 `Hands executing echo <executionId>`。Brain 打印 `Brain received: echo: hello from Brain` 后退出。在终端二按 Ctrl+C 停止 Hands。每次启动 Brain 都会在同一个 Session 中提交新请求。

示例使用回环 HTTP 在同一台机器上运行。更换端口时，给两个 JAR 都传入 `--durable.sse-echo-tool.endpoint=http://127.0.0.1:8090/hands/`。SQLite 数据目录默认为 `durable-sse-echo-tool-data/brain` 和 `durable-sse-echo-tool-data/hands`，可以通过 `--durable.sse-echo-tool.data-directory=<目录>` 为两个进程分别指定。
