---
title: Scheduler
en_link: /dev/en/integration/infrastructure/scheduler
---

`agentscope-extensions-scheduler` 让 Agent 可以按调度器配置周期性执行——比如"每天 8 点跑一次日报 Agent"、"每 5 秒做一次健康巡检"。模块抽出统一的 `AgentScheduler` 接口，提供两个实现：

| 子模块 | 实现 | 部署形态 |
| --- | --- | --- |
| `agentscope-extensions-scheduler-quartz` | [Quartz](https://www.quartz-scheduler.org/) | 单机或集群（共享 Quartz 数据库） |
| `agentscope-extensions-scheduler-xxl-job` | [XXL-Job](https://www.xuxueli.com/xxl-job/) | 分布式调度，依赖 admin server |

底层 SPI 在 `agentscope-extensions-scheduler-common`，可以自己实现接入其他调度框架。

## 共享概念

- `AgentConfig`（或 `RuntimeAgentConfig`）：定义 Agent 怎么"造"出来——名字、模型配置、system prompt、工具集、Skill 等。
- `ScheduleConfig`：定义调度策略——CRON、固定速率、最大并发等。
- `AgentScheduler`：核心接口，`schedule(...)` / `pause(...)` / `resume(...)` / `cancel(...)` / `shutdown()`。
- `ScheduleAgentTask`：一次注册返回的"被调度的 Agent 任务"句柄。

每次任务触发时，调度器会"现造"一个新的 Agent 实例并执行，避免状态串台。

使用 `AgentConfig` 或 `RuntimeAgentConfig` 时，如果不需要系统提示词，可以省略 `sysPrompt` 或传入空字符串。

## Quartz 模式（单机/集群）

### 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-scheduler-quartz</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

### 用法

```java
import io.agentscope.extensions.scheduler.AgentScheduler;
import io.agentscope.extensions.scheduler.config.AgentConfig;
import io.agentscope.extensions.scheduler.config.DashScopeModelConfig;
import io.agentscope.extensions.scheduler.config.ScheduleConfig;
import io.agentscope.extensions.scheduler.config.ScheduleMode;
import io.agentscope.extensions.scheduler.quartz.QuartzAgentScheduler;

AgentScheduler scheduler = QuartzAgentScheduler.builder()
    .autoStart(true)
    .build();

AgentConfig agent = AgentConfig.builder()
    .name("DailyReportAgent")
    .modelConfig(DashScopeModelConfig.builder()
        .apiKey(apiKey).modelName("qwen-plus").build())
    .sysPrompt("你是日报助手，请每天生成销售汇总")
    .build();

ScheduleConfig schedule = ScheduleConfig.builder()
    .scheduleMode(ScheduleMode.FIXED_RATE)
    .fixedRate(5_000L)   // 每 5 秒
    // 或 .scheduleMode(ScheduleMode.CRON).cron("0 0 8 * * ?")
    .build();

scheduler.schedule(agent, schedule);
```

使用 `fixedDelay(...)` 时，Quartz 会记录 Agent 执行过程中的失败，并在指定延迟后安排下一次执行。暂停只会挂起周期执行，直到任务恢复；显式调用 Quartz 的 `Scheduler.triggerJob` 会执行一次任务，不会启动第二个周期。若在 Agent 开始执行前就失败（例如配置无效），则不会安排下一次执行。

立即触发的任务可能在 `schedule(...)` 返回前执行。此时 Quartz 可以执行该任务，但只有注册成功后才能查询或管理它。共享同一 Quartz `Scheduler` 对象的封装只预留正在修改的任务名：冲突的 `schedule(...)` 会抛出 `IllegalStateException`，按名控制会返回 `false`，不会在监听器中等待。操作完成后可重试。Job 或 Trigger 键碰撞不会覆盖原记录，也不会留下新建的持久 Job。

同一 JVM 内的活跃封装必须各自使用不同的 `schedulerId`。默认 ID 仍为 `default-scheduler`；尝试占用已有 ID 会在启动 Quartz 前抛出 `IllegalStateException`。关闭后可复用该 ID。

`schedule(...)` 报错不代表 Quartz 拒绝了写入：监听器可能在 Job 和 Trigger 已存储后才失败。请在原封装上以相同名称和配置重试 `schedule(...)`。若存储的注册 ID 匹配，重试会返回原来的可执行任务，不会添加 Trigger。若暂时无法读取存储，注册保持待确认状态，直到重试能核实结果。对账不会按名称删除 Job。

通过句柄取消已存储的任务时会检查注册 ID，而 `cancel(name)` 针对当前任务。若 `task.cancel()` 失败，请用原句柄重试：在确认该注册已不存在之前，原任务仍可执行。恢复出的句柄不能删除未记录注册 ID 的旧版 Job；若确认要删除当前使用该名称的任务，请用 `cancel(name)`。Quartz 的 `deleteJob(JobKey)` 不支持原子地比较注册 ID 并删除。不同 `Scheduler` 对象、集群节点或直接调用 Quartz 的代码若共享同一存储，可能在检查 ID 与删除之间替换 Job。请在这些写入方之间串行协调同名取消与重建，或为每一代使用新名称。

支持运行时管控：

```java
scheduler.pause("DailyReportAgent");
scheduler.resume("DailyReportAgent");
scheduler.cancel("DailyReportAgent");
scheduler.shutdown();
```

Agent 定义（模型、system prompt、工具集、Skill Repository）只保存在调用 `schedule(...)` 的进程内存里，Quartz 只持久化 job 和 trigger。如果 trigger 在没有注册对应调度器或任务的 JVM 中触发（例如使用持久化 JobStore 时进程刚重启），这次执行会以 `JobExecutionException` 失败并打印 error 日志，而不会被记为成功；Quartz 不会立即重试，也不会移除该调度。

## XXL-Job 模式（分布式）

### 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-scheduler-xxl-job</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

### 用法

```java
import com.xxl.job.core.executor.impl.XxlJobSpringExecutor;
import io.agentscope.extensions.scheduler.xxljob.XxlJobAgentScheduler;

// 1) 启动 XXL-Job Executor
XxlJobSpringExecutor executor = new XxlJobSpringExecutor();
executor.setAdminAddresses("http://localhost:8080/xxl-job-admin");
executor.setAppname("agentscope-demo");
executor.setAccessToken("xxxxxxxx");
executor.setPort(9999);
executor.start();

// 2) 把它包成 AgentScheduler
AgentScheduler scheduler = new XxlJobAgentScheduler(executor);

// 3) 注册一个 Agent 作为 JobHandler
ScheduleAgentTask task = scheduler.schedule(agentConfig, ScheduleConfig.builder().build());
```

之后，**调度策略（CRON、并发、路由）在 XXL-Job 控制台配置**，Agent 名 `DailyReportAgent` 会作为 JobHandler 显示。

## 运行时对象绑定

绑定 Toolkit、Hook 或 Skill 时使用 `RuntimeAgentConfig`（过渡 API，未来可能调整）：

```java
RuntimeAgentConfig agent = RuntimeAgentConfig.builder()
    .name("OpsAgent")
    .modelConfig(modelConfig)
    .sysPrompt("巡检并发送告警")
    .toolkit(toolkit)
    .skillRepository(skillRepository)  // 可重复调用，挂载多个 Repository
    .build();
```

每次触发创建的新 Agent 都会通过动态 Skill 路径读取配置的 Repository。Repository 由调用方持有并负责关闭，Scheduler 和 Agent 不会自动关闭它；共享 Repository 应支持并发读取。Quartz 任务取消或 XXL-Job 调度器关闭后，且没有执行中的调用时，再由调用方关闭 Repository。

Repository 不会写入 Quartz 或 XXL-Job 的调度元数据，不支持随任务配置持久化或跨节点自动分发。只有持有任务 `RuntimeAgentConfig` 的 JVM 才能访问其中的 Repository 实例。

使用持久化的 Quartz JobStore 时，重启后调用 `schedule(...)` 不会将已有任务重新绑定到新的 `RuntimeAgentConfig`。使用相同的任务名可能导致 Quartz 抛出 `ObjectAlreadyExistsException`。触发已持久化的任务也不会恢复模型或 Repository。

定时 Agent 通过 `load_skill_through_path` 直接从内存或 Skill 原始目录读取资源，不会为代码执行创建临时副本。

Agent 会在自己的 Toolkit 上安装或复用 Core 运行时加载器，调用方的 Toolkit 保持不变。请让 `load_skill_through_path` 在本地执行且不加入工具组，以便模型在 `reset_equipped_tools` 切换工具组后仍能调用它。请勿预设 `skillId` 或 `path`，否则会覆盖模型选择的技能或资源路径。其他预设参数可以保留。

如果加载器被路由到外部、属于任何工具组（包括已启用的组），或预设了上述任一参数，任务会在读取 Repository 或调用模型前失败。混用静态 `SkillHook`、静态 `SkillBox` 加载器或同名自定义工具（包括 Hook 提供的工具）也会导致相同的错误。请移除冲突的注册项或重命名自定义工具。

Repository 读取失败时只记录警告并跳过，任务仍会继续执行；如果没有可用 Skill，本次执行不会注入 Skill 提示。

定时调用不接收调用方 `RuntimeContext`，不包含用户或会话身份。`RuntimeContextSkillRepository` 不能依赖用户上下文做隔离，Repository 返回的 Skill 默认全部可见；多租户场景应为每个任务配置固定作用域的 Repository。当前 Scheduler 只透传 Repository，`SkillFilter`、`dynamicSkillsEnabled` 和 `skillCodeExecutionEnabled` 分别保持 `all`、`true`、`false` 的默认值。

## 选型建议

- **本地或小集群、不想引入外部调度服务** → Quartz
- **需要可视化控制台、跨节点路由、任务日志** → XXL-Job
- **想接其他调度框架** → 自己实现 `AgentScheduler` 接口
