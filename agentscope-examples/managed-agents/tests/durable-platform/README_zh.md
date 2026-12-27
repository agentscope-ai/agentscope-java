# Durable 平台独立进程测试

以下命令均在仓库根目录执行。先打包测试服务并构建 DSH 客户端。

```sh
mvn -B -T1C -Pmanaged-agents -pl :managed-agents-agent-service,:managed-agents-tool-worker,:managed-agents-gateway -am package
npm --prefix agentscope-examples/managed-agents/control-plane/sdk/dsh ci
npm --prefix agentscope-examples/managed-agents/control-plane/sdk/dsh run build
```

在运行夹具的 Python 环境中安装 `psycopg[binary]` 和 `agentscope-examples/managed-agents/control-plane/sdk/python` 中的 SDK。
使用独立测试 PostgreSQL 和支持 LiteTopic 的 RocketMQ 5 gRPC Proxy。
用 `MANAGED_DURABLE_MQ_NAMESPACE=managed-local` 运行 `agentscope-examples/managed-agents/deploy/managed-mq-init.sh` 初始化命名空间。
测试进程的 `DURABLE_TEST_MQ_NAMESPACE` 应与初始化的命名空间一致。并行运行夹具时为每个夹具分配独立的 MQ 命名空间。
在仓库根目录运行以下命令。

```sh
export DURABLE_TEST_PG_DSN='host=localhost port=5432 dbname=postgres user=postgres password=test'
export DURABLE_TEST_MQ_ENDPOINT='localhost:8081'
python3 agentscope-examples/managed-agents/tests/durable-platform/run.py
```

默认场景创建独立 schema，启动 Agent Service、Tool Worker 和本地模型/资源服务。在派发后终止 Brain，
工具执行后重启 Hands，再重启 Brain；断言工具副作用仅一次、主模型调用两次、Run 成功结束，
并验证事件游标回放。测试直接读取已完成构建的 JAR，运行期间不要重新构建。日志与 schema 保留供检查，finally 会停止全部测试 JVM。
不使用真实模型或云 Sandbox 凭证。

同时验证文件、产物、预算、restore/fork、Go/Python/DSH 客户端、归档/激活与取消后的物理清理。
排队 Run 取消后立即终态，不需要启动 Brain；活动任务仍须结清后才能清理。
非法初始游标必须返回 HTTP 400/INVALID；各 SDK 另有流中游标过期后要求读取新快照的回归测试。

## 工作区文件跨副本回归

使用普通用户运行。沿用上方隔离的 PostgreSQL 和已初始化的 RocketMQ 命名空间。
此场景需要 Python 的 `psycopg` 以及已打包的 Agent Service 和 Tool Worker JAR。

```sh
python3 agentscope-examples/managed-agents/tests/durable-platform/run.py --workspace-files
```

本地模型端通过 `workspace_write_file` 让 A 写入 `notes/a.md`。另一个会话在 A 上等待写入审批。B 就绪后夹具终止 A。B 读回同一条待办并批准写入。B 在首个会话通过 `workspace_read_file` 读回随机内容和不透明版本。

每轮只核对本轮工具调用 ID 对应的返回。场景覆盖会话隔离、只读和只写 Agent、版本冲突和 PostgreSQL 文件历史。

原 Hands 工具在同名沙箱路径上写入和读回随机二进制数据。末行 JSON 含两个进程的 PID、数据库 schema、会话 ID 及 Run ID。

## Gateway 切换与活跃租约接管

使用没有挂载 `/workspace` 的 POSIX 普通用户。夹具会实际验证两个副本各自的工作目录拒绝写入。`--haproxy-drain` 和 `--active-lease` 需要 PATH 中有 `haproxy`。夹具等待 HTTP 和 TCP 健康检查成功后才向副本发起请求。每个场景都沿用原 Gateway 地址。

| 命令选项 | 故障与验收条件 |
| --- | --- |
| `--gateway-failover` | 已批准的工具产生第一次副作用后仍在等待。夹具终止 A 并让后续 TCP 连接转到已启动的 B。客户端用 A 的最后一个 SSE 游标收到下一条事件。同一 Run 成功结束，工具副作用只发生一次。 |
| `--gateway-failover --restart-hands` | 先确认旧 Hands 退出，再放行工具。新的 Hands 恢复工具结果。`--gateway-failover` 也接受 `DURABLE_TEST_RESTART_HANDS=1`。 |
| `--haproxy-drain` | A 停止后由 HAProxy 健康检查自动摘流。Gateway 重连到 B。夹具在 Worker 启动前记录 B 的 Hands 连接数，并在 Run 成功后校验净增。同一 Run 完成，工具结果只应用一次。 |
| `--active-lease` | A 的模型请求挂起时终止 A。退出后再次采样其有效租约。B 以更高的 epoch 接管同一 Run 并读回 A 在上一轮提交的回复。 |

`--active-lease` 使用 A 退出后的有效租约样本确定最终期限。这会计入两次采样之间的心跳续期。
按 PostgreSQL 时钟，A 的 `run.lost` 必须发生在到期时刻或之后。B 的 `model.request.started` 必须在该事件同时或之后。
`takeoverSeconds` 记录从发起终止到 B 的模型回调之间的耗时。

例如运行带 Hands 重启的场景。

```sh
python3 agentscope-examples/managed-agents/tests/durable-platform/run.py --gateway-failover --restart-hands
```

每次运行会输出 schema 和运行目录。末行 JSON 包含场景名和目标 Run ID。游标续读、自动摘流和活跃租约接管分别以对应场景的结果为准。
