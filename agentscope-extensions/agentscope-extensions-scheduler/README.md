# AgentScope Scheduler Extension [Incubating]

## Overview

The AgentScope Scheduler Extension provides scheduled execution capabilities for Agents, allowing them to run at specified times or intervals. The scheduler module adopts an extensible architecture design that supports multiple scheduling implementations.

*Note: The current version includes implementations based on **XXL-Job** (distributed) and **Quartz** (standalone/clustered).*

## Key Features

- ⏰ **Scheduled Automatic Execution**: Support for periodic automatic execution of Agents
- 🏗️ **Extensible Architecture**: Support for multiple scheduling implementations through the `AgentScheduler` interface
- 🌐 **Distributed Scheduling**: Distributed execution across multiple executor instances
- 🎯 **Centralized Management**: Unified Agent scheduling management through admin console
- 🔒 **State Isolation**: Dynamically creates fresh Agent instances for each execution
- 📊 **Execution Logs**: Support for Agent execution log collection

## Architecture Overview

```
┌──────────────────────────────────────────────────────────┐
│                   Configuration Layer                     │
│  AgentConfig (with ModelConfig)  +  ScheduleConfig       │
│  (defines how Agent is created)     (defines scheduling)  │
└──────────────────────┬───────────────────────────────────┘
                       │ passed as parameters
                       ▼
┌──────────────────────────────────────────────────────────┐
│                   Core Interface Layer                    │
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
│         (interface)                    (task control & exec)│
└──────────────────┬───────────────────────────────────────┘
                   │ multiple implementations
       ┌───────────┼───────────┐
       ▼           ▼           ▼
┌──────────┐ ┌──────────────┐ ┌──────────┐
│ XXL-Job  │ │ Spring Task  │ │  Other   │
│    ✅    │ │      🔜       │ │    🔜    │
└──────────┘ └──────────────┘ └──────────┘

✅ Implemented  🔜 Planned
```

**Core Design**:
- **Configuration Layer**: Defines Agent metadata and scheduling strategy
- **Interface Layer**: `AgentScheduler` creates and manages multiple `ScheduleAgentTask` instances
- **Implementation Layer**: Implements `AgentScheduler` interface based on different frameworks

## Quick Start

### 1. Add Dependency

```xml
<dependency>
<groupId>io.agentscope</groupId>
<artifactId>agentscope-extensions-scheduler-xxl-job</artifactId>
<version>${agentscope.version}</version>
</dependency>
```

### 2. Basic Usage (XXL-Job Implementation)

**Step 1.** Deploy the XXL-Job scheduling server. 

#### Deployment Reference: 👉 [Deploy Open Source Service](https://www.xuxueli.com/xxl-job/)

> **Note**: After deploying the server, obtain the corresponding server access address (e.g., `http://localhost:8080/xxl-job-admin`), which will be needed in subsequent configuration.


**Step 2.** Connect your business application to the XXL-Job server:

Initialize the XXL-Job Executor and create a scheduler instance to connect it to the XXL-Job admin server:

```java
// Initialize XXL-Job Executor
XxlJobExecutor executor = new XxlJobExecutor();
executor.setAdminAddresses("http://localhost:8080/xxl-job-admin");  // Server address obtained in Step 1
executor.setAppname("agentscope-demo");                          // Application name, must match server configuration
executor.setAccessToken("xxxxxxxx");                                 // Access token (optional, recommended for production)
executor.setPort(9999);                                              // Executor port
executor.start();

// Create AgentScope scheduler instance
AgentScheduler scheduler = new XxlJobAgentScheduler(executor);
```

> **Note**: After the Executor starts, it will automatically connect to the XXL-Job admin server. Ensure that the configured address and port are correct and accessible. For existing applications already connected to XXL-Job, you only need to create the corresponding `AgentScheduler`.

**Step 3.** Define the Agent that needs to run on a schedule:

Create an Agent configuration and register it with the scheduler:

```java
// Create model configuration
ModelConfig modelConfig = DashScopeModelConfig.builder()
    .apiKey(apiKey)
    .modelName("qwen-plus")
    .build();

// Create Agent configuration (choose one of the following two methods)

// 【Method 1】Using AgentConfig
// Suitable for scenarios where no toolkit binding is needed
AgentConfig agentConfig = AgentConfig.builder()
    .name("MyScheduledAgent")  // Agent name (will be used as JobHandler name)
    .modelConfig(modelConfig)
    .sysPrompt("You are a helpful assistant")  // Optional. Omit or pass "" to run without a system prompt.
    .build();

// 【Method 2】Using RuntimeAgentConfig (transitional approach)
// Use when binding runtime objects such as a toolkit, hooks, or skills
// The injection method for these runtime objects will be adjusted in future versions
RuntimeAgentConfig agentConfig = RuntimeAgentConfig.builder()
    .name("MyScheduledAgent")  // Agent name (will be used as JobHandler name)
    .modelConfig(modelConfig)
    .sysPrompt("You are a helpful assistant")
    .toolkit(toolkit)  // Bind toolkit, such as: send notifications, generate reports, data cleanup, etc.
    .skillRepository(skillRepository)  // Bind skills; call repeatedly to add repositories
    .build();

// Register Agent to scheduler to enable scheduled execution
ScheduleConfig scheduleConfig = ScheduleConfig.builder().build();
ScheduleAgentTask task = scheduler.schedule(agentConfig, scheduleConfig);
```

Each fresh Agent created for an execution reads the configured repositories through the dynamic Skill path. Repositories are owned and closed by the caller, not by the Scheduler or Agent; shared repositories must support concurrent reads. Repositories are not written to Quartz or XXL-Job scheduling metadata. Repository instances are available only in the JVM that holds the task’s `RuntimeAgentConfig`.

With a persistent Quartz JobStore, calling `schedule(...)` after a restart does not rebind an existing job to a new `RuntimeAgentConfig`. Reusing the same job name can cause Quartz to throw `ObjectAlreadyExistsException`. Triggering the stored job does not restore the model or repositories.

Scheduled agents use `load_skill_through_path` to read resources directly from memory or the original Skill directory. They do not create temporary copies for code execution.

The agent installs the Core runtime loader on its own Toolkit or reuses an existing one. The caller’s Toolkit is unchanged. To keep `load_skill_through_path` available after `reset_equipped_tools` and let the model select the resource, keep the loader local and ungrouped. Leave `skillId` and `path` unset in its preset parameters. Other presets are allowed.

The task fails before reading any repository or calling the model if the loader is routed externally, belongs to any group (even an active one), or has a preset for either argument. A static `SkillHook`, a static `SkillBox` loader, or a custom tool with the same name (including one supplied by a Hook) also causes this failure. Remove conflicting registrations or rename the custom tool.

A repository read failure is logged as a warning and skipped, so a task may still complete without a Skill prompt. Scheduled calls carry no caller user or session context. A context-scoped repository serves its request-bound catalog on every execution; a plain repository is served only through an explicit `SkillFilter.only(...)` selection, which the scheduler does not set, so serve scheduled skills from a context-scoped repository. `SkillFilter`, `dynamicSkillsEnabled`, and `skillCodeExecutionEnabled` retain their `ReActAgent` defaults.

> **Note**: After registration, you need to configure the Agent's scheduling strategy (CRON expression, execution frequency, etc.) in the XXL-Job admin console. The Agent name `MyScheduledAgent` will be displayed as the JobHandler name in the console.

**Step 4.** Configure the Agent for scheduled execution in the scheduling console and view its runtime logs:  

｜ Create corresponding Agent task and configure scheduled execution cycle  
![Agent Task Configuration](images/agent-task-config.png)
  
｜ View Agent execution logs, which will include event log feedback from each interaction with the model during Agent runtime  
![Agent Runtime Logs](images/agent-task-log.png) 

### 3. Basic Usage (Quartz Implementation)

**Step 1.** Initialize Quartz Scheduler:

```java
// Create Quartz scheduler instance (with built-in default configuration)
AgentScheduler scheduler = QuartzAgentScheduler.builder()
        .autoStart(true)
        .build();
```

**Step 2.** Define Agent and Configure Scheduling Strategy:

```java
// 1. Create model configuration
ModelConfig modelConfig = DashScopeModelConfig.builder()
    .apiKey(apiKey)
    .modelName("qwen-plus")
    .build();

// 2. Create Agent configuration
AgentConfig agentConfig = AgentConfig.builder()
    .name("MyLocalAgent")
    .modelConfig(modelConfig)
    .sysPrompt("You are a helpful assistant")
    .build();

// 3. Configure scheduling strategy (e.g., execute every 5 seconds)
ScheduleConfig scheduleConfig = ScheduleConfig.builder()
    .scheduleMode(ScheduleMode.FIXED_RATE)
    .fixedRate(5000L) // 5000ms
    .build();

// 4. Register task
ScheduleAgentTask task = scheduler.schedule(agentConfig, scheduleConfig);
```

**Step 3.** Manage Task:

```java
// Pause, resume, cancel
scheduler.pause("MyLocalAgent");
scheduler.resume("MyLocalAgent");
scheduler.cancel("MyLocalAgent");

// Shutdown scheduler
scheduler.shutdown();
``` 

### Scheduler-Specific Requirements

**For XXL-Job Implementation:**
- XXL-Job 2.4.0+ 
- When connecting to cloud-based MSE XXL-Job service, business application Agents need to be deployed in the same VPC

**For Future Implementations:**
- Add other open-source scheduled execution implementations
- To be determined
