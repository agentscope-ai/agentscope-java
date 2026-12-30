# AgentScope 调度器扩展 [Incubating]

## 概述

AgentScope 调度器扩展为 Agent 提供定时调度执行功能，允许它们在指定的时间或时间间隔运行。调度器模块采用可扩展的架构设计，支持多种调度实现。

*注：当前版本包含基于 **XXL-Job**（分布式）和 **Quartz**（单机/集群）的实现。*

## 核心特性

- ⏰ **定时自动执行**：支持 Agent 周期性自动执行
- 🏗️ **可扩展架构**：通过 `AgentScheduler` 接口支持多种调度实现
- 🌐 **分布式调度**：跨多个执行器实例的分布式执行
- 🎯 **集中管理**：通过管理控制台统一管理 Agent 定时调度
- 🔒 **状态隔离**：每次执行动态创建全新的 Agent 实例
- 📊 **运行日志**：支持 Agent 执行日志采集功能

## 架构说明

```
┌──────────────────────────────────────────────────────────┐
│                     配置层                                │
│  AgentConfig (含 ModelConfig)  +  ScheduleConfig         │
│  (定义 Agent 如何创建)              (定义调度策略)           │
└──────────────────────┬───────────────────────────────────┘
                       │ 作为参数传入
                       ▼
┌──────────────────────────────────────────────────────────┐
│                     核心接口层                             │
│                                                          │
│  ┌─────────────────────────┐                             │
│  │   AgentScheduler        │  schedule()    ┌────────┐   │
│  │  ┌───────────────────┐  │  ─────────────>│ Task 1 │   │
│  │  │ - schedule()      │  │                ├────────┤   │
│  │  │ - cancel()        │  │                │ Task 2 │   │
│  │  │ - getScheduledAgent()│                ├────────┤   │
│  │  │ - shutdown()      │  │  <─────────────│ Task N │   │
│  │  └───────────────────┘  │                └────────┘   │
│  └─────────────────────────┘           ScheduleAgentTask │
│         (接口)                           (任务控制与执行)   │
└──────────────────┬───────────────────────────────────────┘
                   │ 多种实现
       ┌───────────┼───────────┐
       ▼           ▼           ▼
┌──────────┐ ┌──────────────┐ ┌──────────┐
│ XXL-Job  │ │    Quartz    │ │  Other   │
│    ✅    │ │      ✅      │ │    🔜    │
└──────────┘ └──────────────┘ └──────────┘

✅ 已实现  🔜 规划中
```

**核心设计**：
- **配置层**：定义 Agent 元数据信息和调度策略
- **接口层**：`AgentScheduler` 创建并管理多个 `ScheduleAgentTask`
- **实现层**：基于不同框架实现 `AgentScheduler` 接口

## 快速开始

### 1. 添加依赖

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-scheduler-xxl-job</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

### 2. 基本使用（XXL-Job 实现）

**步骤 1.** 需要先部署 XXL-Job 调度服务端。

#### 部署方式参考：👉 [部署开源服务](https://www.xuxueli.com/xxl-job/)

> **注意**：服务端部署后，获取对应的服务段接入地址（如 `http://localhost:8080/xxl-job-admin`），在后续配置中需要使用。

**步骤 2.** 业务应用接入 XXL-Job 服务端：

初始化 XXL-Job Executor 并创建调度器实例，使其连接到 XXL-Job 管理服务端：

```java
// 初始化 XXL-Job Executor
XxlJobExecutor executor = new XxlJobExecutor();
executor.setAdminAddresses("http://localhost:8080/xxl-job-admin");  // 步骤 1 中获取的服务端地址
executor.setAppname("agentscope-demo");                          // 应用名称，需与服务端配置一致
executor.setAccessToken("xxxxxxxx");                                 // 访问令牌（可选，建议生产环境配置）
executor.setPort(9999);                                              // Executor 端口
executor.start();

// 创建 AgentScope 调度器实例
AgentScheduler scheduler = new XxlJobAgentScheduler(executor);
```

> **注意**：Executor 启动后会自动连接到 XXL-Job 管理服务端，确保配置的地址和端口正确可访问。存量已接入过的应用只需创建对应`AgentScheduler`即可

**步骤 3.** 定义需要定时运行的 Agent：

创建 Agent 配置并注册到调度器中：

```java
// 创建模型配置
ModelConfig modelConfig = DashScopeModelConfig.builder()
    .apiKey(apiKey)
    .modelName("qwen-plus")
    .build();

// 创建 Agent 配置（以下两种方式二选一）

// 【方式一】使用 AgentConfig
// 适用于不需要绑定工具集的场景
AgentConfig agentConfig = AgentConfig.builder()
    .name("MyScheduledAgent")  // Agent 名称（将作为 JobHandler 名称）
    .modelConfig(modelConfig)
    .sysPrompt("You are a helpful assistant")  // 可选。不需要系统提示词时可省略或传入空字符串。
    .build();

// 【方式二】使用 RuntimeAgentConfig（阶段性方案）
// 当需要绑定工具集、Hook 或 Skill 等运行时对象时使用
// 后续版本会调整这些运行时对象的注入方式
RuntimeAgentConfig agentConfig = RuntimeAgentConfig.builder()
    .name("MyScheduledAgent")  // Agent 名称（将作为 JobHandler 名称）
    .modelConfig(modelConfig)
    .sysPrompt("You are a helpful assistant")
    .toolkit(toolkit)  // 绑定工具集，如：发送通知、报告文件生成、数据清理等
    .skillRepository(skillRepository)  // 挂载 Skill，可重复调用
    .build();

// 注册 Agent 到调度器，让其能够被定时调度执行
ScheduleConfig scheduleConfig = ScheduleConfig.builder().build();
ScheduleAgentTask task = scheduler.schedule(agentConfig, scheduleConfig);
```

每次执行创建的新 Agent 都会通过动态 Skill 路径读取配置的 Repository。Repository 由调用方持有并负责关闭，共享 Repository 应支持并发读取；Scheduler 和 Agent 不会自动关闭它。Repository 不会写入 Quartz 或 XXL-Job 的调度元数据。只有持有任务 `RuntimeAgentConfig` 的 JVM 才能访问其中的 Repository 实例。

使用持久化的 Quartz JobStore 时，重启后调用 `schedule(...)` 不会将已有任务重新绑定到新的 `RuntimeAgentConfig`。使用相同的任务名可能导致 Quartz 抛出 `ObjectAlreadyExistsException`。触发已持久化的任务也不会恢复模型或 Repository。

定时 Agent 通过 `load_skill_through_path` 直接从内存或 Skill 原始目录读取资源，不会为代码执行创建临时副本。

Agent 会在自己的 Toolkit 上安装或复用 Core 运行时加载器，调用方的 Toolkit 保持不变。请让 `load_skill_through_path` 在本地执行且不加入工具组，以便模型在 `reset_equipped_tools` 切换工具组后仍能调用它。请勿预设 `skillId` 或 `path`，否则会覆盖模型选择的技能或资源路径。其他预设参数可以保留。

如果加载器被路由到外部、属于任何工具组（包括已启用的组），或预设了上述任一参数，任务会在读取 Repository 或调用模型前失败。混用静态 `SkillHook`、静态 `SkillBox` 加载器或同名自定义工具（包括 Hook 提供的工具）也会导致相同的错误。请移除冲突的注册项或重命名自定义工具。

Repository 读取失败只记录警告并跳过，任务仍可能在没有 Skill 提示的情况下执行完成。定时调用不包含调用方的用户或会话上下文。context 仓库（`RuntimeContextSkillRepository`）每次执行按请求读取其目录；plain 仓库只服务显式的 `SkillFilter.only(...)` 选择，而调度器不设置过滤器，因此请使用 context 仓库提供定时技能。`SkillFilter`、`dynamicSkillsEnabled` 和 `skillCodeExecutionEnabled` 沿用 `ReActAgent` 默认值。

> **注意**：注册后，需要在 XXL-Job 管理控制台中配置该 Agent 的调度策略（CRON 表达式、执行频率等），Agent 名称 `MyScheduledAgent` 将作为 JobHandler 名称在控制台中显示。

**步骤 4.** 在调度控制台对Agent配置定时运行，可查看其运行过程信息日志：  

｜ 创建对应Agent任务，配置对应定时执行周期  
![Agent任务配置](images/agent-task-config_zh.png)
  
｜ 查看Agent执行日志，其中会包含Agent每一次运行时与模型交互产生的事件日志反馈  
![Agent运行日志](images/agent-task-log_zh.png) 

### 3. 基本使用（Quartz 实现）

**步骤 1.** 初始化 Quartz 调度器：

```java
// 创建 Quartz 调度器实例（内置默认配置）
AgentScheduler scheduler = QuartzAgentScheduler.builder()
        .autoStart(true)
        .build();
```

**步骤 2.** 定义 Agent 并配置调度策略：

```java
// 1. 创建模型配置
ModelConfig modelConfig = DashScopeModelConfig.builder()
    .apiKey(apiKey)
    .modelName("qwen-plus")
    .build();

// 2. 创建 Agent 配置
AgentConfig agentConfig = AgentConfig.builder()
    .name("MyLocalAgent")
    .modelConfig(modelConfig)
    .sysPrompt("You are a helpful assistant")
    .build();

// 3. 配置调度策略（例如：每5秒执行一次）
ScheduleConfig scheduleConfig = ScheduleConfig.builder()
    .scheduleMode(ScheduleMode.FIXED_RATE)
    .fixedRate(5000L) // 5000ms
    .build();

// 4. 注册任务
ScheduleAgentTask task = scheduler.schedule(agentConfig, scheduleConfig);
```

**步骤 3.** 管理任务：

```java
// 暂停、恢复、取消
scheduler.pause("MyLocalAgent");
scheduler.resume("MyLocalAgent");
scheduler.cancel("MyLocalAgent");

// 关闭调度器
scheduler.shutdown();
``` 

### 特定调度器实现要求

**对于 XXL-Job 实现：**
- XXL-Job 2.4.0+ 
- 接入云上MSE XXL-Job服务，业务应用Agent需部署与同VPC

**对于未来实现：**
- 增加其他开源定时运行方案实现
- 待定

