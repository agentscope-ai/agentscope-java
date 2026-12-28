# 通过 SSE 在会话沙箱中运行测试

[English](README.en.md)

Brain 将静态的 `run_tests` 契约注册到离线 ReAct Agent。Hands 通过 SSE 连接 Brain，校验已配置的命名空间、工具绑定和命令，为当前 Session 选择沙箱，执行 `python3 -m doctest -v calculations.py`。Brain 打印 Hands 返回的实际测试输出。

Hands 给每个本地工作区放入一个带两条 doctest 的 Python 模块。示例使用宿主机权限，Hands 环境需要 POSIX shell 和 Python 3。Spring Boot 在回环地址托管 Brain 的 WebFlux 路由，两个进程各自使用独立的 SQLite 存储。 Brain 从 `agentscope-durable-webflux-spring-boot-starter` 获取私有路由，Hands 通过 `agentscope-durable-worker` 中的客户端主动连接。

准备 Java 17+ 和 Maven，在仓库根目录构建两个可执行 JAR。

```sh
bash agentscope-examples/durable/brain-hands/sse-sandbox-tests/run.sh --compile-only
```

在终端一启动 Brain。它会提交一个 Turn，最多等待 Hands 两分钟。

```sh
java -jar agentscope-examples/durable/brain-hands/sse-sandbox-tests/target/agentscope-durable-example-sse-sandbox-tests-brain.jar
```

看到 `Brain listening at http://127.0.0.1:8088/hands/` 后，在终端二从同一仓库根目录启动 Hands。

```sh
java -jar agentscope-examples/durable/brain-hands/sse-sandbox-tests/target/agentscope-durable-example-sse-sandbox-tests-hands.jar
```

Brain 打印以 `Test passed.` 结尾的测试报告后退出。在终端二按 Ctrl+C 停止 Hands。
每次启动 Brain 都会在同一个 Session 中提交新请求。

示例使用回环 HTTP 在同一台机器上运行。更换端口时，给两个 JAR 都传入 `--durable.sse-sandbox-tests.endpoint=http://127.0.0.1:8090/hands/`。SQLite 数据目录默认为 `durable-sse-sandbox-tests-data/brain` 和 `durable-sse-sandbox-tests-data/hands`，可以通过 `--durable.sse-sandbox-tests.data-directory=<目录>` 为两个进程分别指定。
