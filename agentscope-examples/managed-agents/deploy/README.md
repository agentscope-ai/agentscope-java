# Durable Java deployment

平台部署包括 Gateway、Control Plane（含 Console）、Agent Service 和 Tool Worker 四个组件，以及两个一次性 schema Job。需要 PostgreSQL 17、支持 LiteTopic 的 RocketMQ 5 Cluster Proxy 和三条 NORMAL Topic（Turn 派发、平台变更、会话摘要）及五条 Lite 父 Topic；不需要 Redis。

**从独立 Harness 部署升级时**，把 `MANAGED_DURABLE_MODEL_BINDINGS` 引用的模型凭据和推理并发配置移到 Agent Service。保留原有 Durable 数据库、对象存储、MQ 命名空间和 Vault 密钥。切换前先停旧 Harness 消费者，待合并后的服务健康再移除旧部署和专用令牌。会话 API 和推理随 Agent Service 一起扩缩容，连接池容量需覆盖两种负载。Tool Worker 仍单独配置凭据和副本数。

## 平台变更推送与故障验证

先运行数据库迁移和 RocketMQ 初始化脚本，已有部署也需要新增 `<namespace>-platform-changes`（NORMAL）及 `<namespace>-platform-projection` 消费组。Control Plane 和 Agent Service 使用相同的 `MANAGED_DURABLE_MQ_NAMESPACE`、`MANAGED_DURABLE_MQ_ENDPOINT` 和内部签名密钥 `MANAGED_AGENTS_INTERNAL_TOKEN`。平台变更由控制面生产，Agent Service 消费。反向链路需要创建 `<namespace>-session-changes`（NORMAL）和 `<namespace>-session-index` 消费组，为 Agent Service 配置生产权限，为控制面配置消费权限。新服务启动前完成至 `0013_release_lookup` 的数据库迁移，保留用于解密执行配置的原 Vault 密钥。监控 `cp` 和 `rt` 下 `policy_change_outbox` 中尚未投递的记录，以及 `cp.policy_targets` 的过期续发任务。

只在独占的本地测试栈运行 `tools/managed-native.sh test-outage`。该命令会停止整个 Control Plane 超过 60 秒，检查已发布 Agent 首次开会话、并发创建、幂等重试、推理、审批和事件续读，然后恢复控制面，确认记忆写入和管理索引自动补齐。指定 `SAA_TEST_RESTART=1` 还会在控制面停止期间重启 Agent Service。详见[授权和故障边界](../docs/durable-reconstruction.md)。

## 平台入口

浏览器、CLI、ACP 和 SDK 共用 `http://127.0.0.1:18080`。Compose 只发布 Gateway 端口，新部署用 `GATEWAY_PORT` 设置宿主机端口。升级时沿用旧配置的优先级，若同时设置 `CONTROL_PLANE_PUBLIC_PORT` 和 `GATEWAY_PORT`，前者生效。Helm 的 `-public` Service 保持原名称和端口，后端选择 Gateway。

Gateway 将页面、`/api/**`、`/hooks/**` 发往 `control-plane:8080`，将 `/v1/sessions` 及其子路径（含 SSE）直接发往 `agent-service:8084`。控制面的 `8081` 和 Agent Service 的 `9084` 保留给内部调用。外部请求不能访问 `/internal/**`、`/api/internal/**` 或 Worker 接口。升级时保留原项目名、环境文件和数据卷，一并更新 Control Plane 和 Gateway，让出原宿主机端口。

## 本地部署

在 `agentscope-examples/managed-agents` 目录运行下列命令。准备 JDK 21、Maven、Go 1.26、Node.js 22.13+、pnpm 11、Python 3、Docker Compose v2 和解压后的 RocketMQ 5.5.1 二进制包。平台和 Durable 从同一仓库构建。按本机目录替换路径。

```bash
make install
ROCKETMQ_DIST=/absolute/path/rocketmq-all-5.5.1-bin-release tools/managed-native.sh init
tools/managed-native.sh build
tools/managed-native.sh up -d --wait --wait-timeout 300
tools/managed-native.sh ps
tools/managed-native.sh sdk-info
```

打开 [控制台](http://127.0.0.1:18080)，用户名和密码均为 `admin`。这组默认凭据仅供绑定 `127.0.0.1` 的本地 Compose 环境使用。再次运行 `init` 或重启服务会保留已有凭据。在 `agentscope-managed` 环境中，Agent Service 内嵌 AgentScope Durable，使用 PostgreSQL 保存执行状态，通过 RocketMQ 与 Tool Worker 交换工具请求和结果。运行 `tools/managed-native.sh down` 停止平台并保留数据卷。

本地配置使用固定响应的模型（`default` 和 `fixture`）、测试 MCP 服务和 Hands 容器内的工作区，仅适合本机开发。可在此运行双端恢复验收。

```bash
(cd control-plane/console && npx playwright install chromium)
tools/managed-native.sh test
```

**测试会创建资源并强制替换本地 Agent 容器，请在独占环境运行。** 两个浏览器上下文分别提交和审批任务。测试在 Hands 执行期间终止 Agent，验证新实例接续同一任务、工具只写入一次，再检查 Skill、MCP 和产物回读。

在控制台的 [Work → Chat](http://127.0.0.1:18080/work/chat) 中创建 Agent、继续共享会话或查看任务。通过 **Namespace** 切换工作空间。旧的 `/personal` 和 `/personal.html` 链接会在 Chat 中打开原会话。运行 `tools/managed-native.sh cli --help` 查看 CLI 用法，使用 `tools/managed-native.sh acp` 从编辑器接入。运行 `tools/managed-native.sh test-clients` 验证个人空间的多端协作。该测试会生成本地测试资源和会话。

`sdk` 记录源码提交与本次打包的各个 AgentScope 依赖的 SHA-256。存在清单时，`build` 会在制作镜像前检查服务包。`sdk-info` 校验运行中的 Agent Service 和 Tool Worker。更新 SDK 时请一起重建这两个服务。

在独立开发环境使用 `tools/managed-native.sh test-sharing` 验证角色隔离、撤权和本地模拟渠道。钉钉和飞书私聊的配对与操作见[共享会话](../docs/api-reference.md#共享会话)。

在 `agentscope-examples/managed-agents` 目录运行 `tools/managed-native.sh test-tasks` 可以验证并行子任务、审批、后台汇报和触发器。仅在独占的本地环境使用 `SAA_TEST_RESTART=1`，它会在审批等待期间重建 Agent Service 容器。

## 通用部署配置

本地 Compose 使用同一数据库账号，仅用于开发。生产环境使用独立 migration、control、service、hands 凭据。部署环境变量中的模型凭据只传给 Agent Service。`init-env.sh` 不覆盖已有 `.env`，启动/停止脚本不清空数据库和卷。

Agent Service 和 Hands 各副本为 Durable PostgreSQL 使用独立连接池。用 `MANAGED_DURABLE_JDBC_POOL_MAX_SIZE` 配置单副本最大连接数，Agent Service 和 Hands 的默认值分别为 32 和 64。用 `MANAGED_DURABLE_JDBC_POOL_ACQUIRE_TIMEOUT_MS` 配置借用连接的等待上限，默认 15000 毫秒，最小 250 毫秒。计算数据库连接预算时，将各组件最大连接数乘以各自的副本数，并计入 Control Plane 和管理连接。

Agent Service 接收 Hands 结果时，可用 `MANAGED_DURABLE_BRAIN_RESULT_CACHE_MESSAGES`、`MANAGED_DURABLE_BRAIN_RESULT_CACHE_BYTES` 和 `MANAGED_DURABLE_BRAIN_RESULT_CONSUMPTION_THREADS` 分别设置每副本的缓存条数、缓存字节数和回调线程数。Durable 默认分别为 128 条、32 MiB 和 32 个线程。

`MANAGED_DURABLE_JDBC_SOCKET_TIMEOUT_SECONDS` 限制已借出的连接等待 PostgreSQL 响应的时间。`MANAGED_DURABLE_JDBC_IDLE_TRANSACTION_TIMEOUT_SECONDS` 限制 PostgreSQL 持有空闲事务的时间。这两项默认 10 秒，设 `0` 关闭对应超时。

Agent Service 的推理、Hands 的执行、恢复和并行批次，Agent Service 的内部 HTTP 工作，以及 Control Plane 的执行推进和渠道调度默认均用 `0` 表示不限槽位。可通过 `MANAGED_DURABLE_BRAIN_PARALLELISM`、`MANAGED_DURABLE_HANDS_PARALLELISM`、`MANAGED_DURABLE_HANDS_RECOVERY_PARALLELISM`、`MANAGED_DURABLE_HANDS_BATCH_PARALLELISM`、`MANAGED_DURABLE_SERVICE_PARALLELISM` 及 Control Plane 的 `--execution-slots` 和 `MANAGED_AGENTS_CHANNEL_SLOTS` 分别配置正整数上限。同一会话内的顺序、串行批次、应用权限和资源预算继续按配置生效。Java 21 及以上使用虚拟线程承载不限槽位的工作。

```sh
# From deploy/; credentials are generated once and preserved on subsequent calls.
./init-env.sh 2.1.0 registry.example.com/managed
# Fill .env: MQ gRPC endpoint, model bindings/credentials, environment provider.
docker compose --env-file .env up -d --wait
```

```sh
# From agentscope-examples/managed-agents, build images without pushing (choose one local platform).
python3 release/release.py images --version 2.1.0 \
  --repository registry.example.com/managed --platforms linux/arm64 --output /tmp/managed-images
```

也可以用本地 Maven 构建可执行 JAR，再从 `agentscope-examples/managed-agents` 目录打包镜像。

```sh
tools/managed-native.sh java
docker buildx build --platform linux/amd64 --load \
  -f docker/Dockerfile.plane \
  --build-arg JAR_FILE=agent-service/target/managed-agents-agent-service-2.1.0-SNAPSHOT-exec.jar \
  -t registry.example.com/managed/managed-agents-agent-service:2.1.0 .
```

用各组件的可执行 JAR 路径替换 `JAR_FILE`。Control Plane 可使用 `Dockerfile.control` 从源码构建，或使用 `Dockerfile.go-plane` 打包 Linux 二进制和编译后的控制台。

### 模型配置

1. 在 **Resources → Models → Add provider** 选择百炼、OpenAI、Anthropic 或 DeepSeek，填写 API Key。平台按预设填入协议和地址，保存后自动列出常用模型。预设清单不代表当前密钥拥有全部模型的调用权限。
2. 使用 **Custom endpoint** 时，填写供应商名称、协议、Base URL 和 API Key。除部署已信任的地址外，仅允许 HTTPS。更换协议或地址需重新输入密钥。自定义服务没有返回模型列表时，可以用 **Add model** 手动补充。
3. 点击 **Test connection** 验证模型访问权限，会发起一次可能收费的短推理。通过 **Edit model** 设置上下文窗口、输出上限、推理参数或可用范围。新增模型默认全平台可用，填写逗号分隔的 `tenant/namespace` 可以限制范围。
4. 在 **Agents → Definition → Behavior** 选择模型，或在 Chat 新建会话时单独选择。新增供应商不改变平台默认模型。全平台可用的模型可通过 **Set default** 设为默认。
5. **Providers → Sync models** 补充缺少的模型，也会重新加入已删除的预设或服务返回的模型。同步保留已有别名、参数和可用范围。
6. 在模型或供应商行点击 **Delete**。删除供应商会同时移除其模型。若删除了平台默认模型，平台会恢复部署默认值。显式引用已删除别名的 Agent 需要重新选模才能按新配置创建会话。标记为 **Deployment** 的模型由部署配置维护。

Control Plane 与 Agent Service 必须使用相同的 `MANAGED_AGENTS_VAULT_MASTER_KEY`。控制面加密保存密钥，在同一事务中提交目录和版本通知。RocketMQ 只传递版本通知，Agent Service 通过内部接口同步受保护的目录并持久化到本地。同一供应商和地址轮换密钥后，已有会话的后续调用也会使用新凭据。移除模型或收窄范围仅影响新会话。要立即撤销密钥，请在供应商处吊销。升级时先运行控制面数据库迁移任务。

模型别名目录示例

```json
{"default":{"provider":"openai","id":"MODEL_ID","api":"openai-completions","credentialEnv":"MANAGED_MODEL_API_KEY"}}
```

| Role | Ports | Credentials |
| --- | --- | --- |
| Gateway | 18080 public | none |
| Control Plane + Console | 8080 management, 8081 internal | cp/rt DB, signing key, internal token, Vault key, RocketMQ producer |
| Agent Service | 8084 session API, 9084 worker callbacks | durable DB/ObjectStore, MQ, signing/internal/Hands tokens, Vault key, model credentials |
| Hands | 8085 health | durable DB/ObjectStore, MQ, Hands token, Vault key, Sandbox credentials |

所有内部接口只暴露在受信服务网络，生产中为传输配置 TLS/服务网络隔离。文件对象的 adapter 是 database/file/s3/oss；Agent Service 与 Hands 必须配置同一个对象存储。Helm `durable.objects=file` 为两个角色挂载共同 RWX 对象卷。控制面工作区和产物使用 RWX；开发本地 Sandbox 仅在显式启用后使用共享 sandbox 卷。云环境无需本地 Sandbox 卷。单副本使用预建 RWO 磁盘时，在对应角色设置 `strategy.type=Recreate`。Hands 镜像为本地 Sandbox 提供 Python 3。

Kubernetes 使用各角色 `.env.example` 创建私有 Secret，不能给所有角色注入同一全量 Secret。先运行 `schema.only=true` 的迁移 Job，再以 schema owner 执行 `postgres-roles.sh`，最后启动业务副本；示例需要 psql 17，密码通过环境读取，不打印。各服务默认不建表。首次创建 schema 见 postgres-init.sql。已删除旧 portal/dp/ma schema 和旧执行 Topic 的自动兼容；此分支用于新的运行数据库。

`durable.mqNamespace` 指定 Helm 的 MQ 拓扑前缀。自建 RocketMQ 使用 `managed-mq-init.sh` 创建六条父 Topic 和对应消费组。阿里云托管环境须核实实例支持 LiteTopic 及 Durable 所需的通配消费语义，再上线。数据库、对象、Sandbox 身份记录及原 Vault 密钥应一起保留。Agent Service 重启期间，Hands 继续跟踪工具。新实例通过持久化记录接续原任务。删除 Session 会等取消收敛后清理 Sandbox，账本与对象记录仍保留。

[MQ](../docs/cloud-rocketmq.md) · [Architecture](../docs/durable-reconstruction.md)

## 团队验证和离线部署

在 `agentscope-examples/managed-agents` 目录使用本地测试栈执行 `tools/managed-native.sh test-team`。仅在独占的本地环境执行 `SAA_TEST_TEAM_FAULTS=1 tools/managed-native.sh test-team`，会替换 Agent Service 和 Hands 容器，模拟回执丢失与请求未送达。无需外部账号。

安装依赖并准备 SDK 与 RocketMQ 后，运行 `tools/managed-native.sh release 新目录` 完成构建、检查和打包，或用 `tools/managed-native.sh bundle 新目录` 打包已有镜像。在相同架构的机器上进入发行目录，运行 `./run.py verify` 和 `./run.py up`。需要 Docker Compose、Python 3、Bash 与 OpenSSL。CLI 和 ACP 使用 Node.js 22。离线平台默认地址为 127.0.0.1:18081。请保护首次生成的 `local/.env`。开发机可用 `tools/managed-native.sh test-bundle /绝对路径` 验证运行中的离线环境。`./run.py down` 停止服务，保留数据卷。切换版本前须验证存储兼容性。
