---
title: Scheduler
zh_link: /dev/zh/integration/infrastructure/scheduler
---

`agentscope-extensions-scheduler` runs Agents periodically — e.g. "every day at 8 AM run the daily-report Agent" or "every 5 seconds run a health-check Agent". The module abstracts a unified `AgentScheduler` interface and ships two implementations:

| Sub-module | Implementation | Deployment |
| --- | --- | --- |
| `agentscope-extensions-scheduler-quartz` | [Quartz](https://www.quartz-scheduler.org/) | Standalone or clustered (shared Quartz DB) |
| `agentscope-extensions-scheduler-xxl-job` | [XXL-Job](https://www.xuxueli.com/xxl-job/) | Distributed scheduling, requires admin server |

The SPI lives in `agentscope-extensions-scheduler-common` so you can plug in other schedulers.

## Shared concepts

- `AgentConfig` (or `RuntimeAgentConfig`): how to construct the Agent — name, model config, system prompt, toolkit, skills.
- `ScheduleConfig`: scheduling policy — CRON, fixed rate, max parallelism.
- `AgentScheduler`: the core interface — `schedule(...)` / `pause(...)` / `resume(...)` / `cancel(...)` / `shutdown()`.
- `ScheduleAgentTask`: handle returned from a registration; represents one scheduled task.

Each trigger creates a fresh Agent instance for execution to avoid leaked state.

For both `AgentConfig` and `RuntimeAgentConfig`, you can omit `sysPrompt` or pass an empty string to run without a system prompt.

## Quartz mode

### Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-scheduler-quartz</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

### Usage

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
    .sysPrompt("You are a report assistant; please generate a sales summary every day.")
    .build();

ScheduleConfig schedule = ScheduleConfig.builder()
    .scheduleMode(ScheduleMode.FIXED_RATE)
    .fixedRate(5_000L)   // every 5s
    // or .scheduleMode(ScheduleMode.CRON).cron("0 0 8 * * ?")
    .build();

scheduler.schedule(agent, schedule);
```

With `fixedDelay(...)`, a failure during Agent execution is recorded by Quartz and the next run is still scheduled after the configured delay. Pausing suspends the periodic runs until resume. Calling Quartz's `Scheduler.triggerJob` explicitly runs the task once without starting another period. Failures before the Agent starts, such as an invalid Agent configuration, do not schedule another run.

A start-now trigger can fire before `schedule(...)` returns. The task is available for that firing, but not for lookup or management until registration succeeds. Wrappers of the same Quartz `Scheduler` object reserve only the name being changed: a conflicting `schedule(...)` throws `IllegalStateException` instead of waiting inside a listener, and a conflicting named control returns `false`. Retry after the operation finishes. A job or trigger key collision does not replace the existing entry or leave a new durable job behind.

Each live wrapper in a JVM must have a distinct `schedulerId`. The default remains `default-scheduler`; attempting to claim an occupied ID throws `IllegalStateException` before starting Quartz. An ID can be reused after shutdown.

A failure from `schedule(...)` does not prove that Quartz rejected the write: a listener can fail after the job and trigger have been stored. Retry `schedule(...)` on the same wrapper with the same name and configuration. If the stored registration ID matches, the retry returns the original executable task without adding a trigger. If the store cannot yet be read, the registration stays pending until a retry can confirm the outcome. Reconciliation never deletes a job by name.

Cancelling a stored task by handle checks its registration ID, whereas `cancel(name)` targets the current task. If `task.cancel()` fails, retry with the same handle: it stays executable unless its registration is confirmed gone. A restored handle cannot delete a legacy job without a registration ID; use `cancel(name)` if you intend to delete whichever job currently has that name. Quartz offers `deleteJob(JobKey)`, not an atomic compare-and-delete. If separate `Scheduler` objects, cluster nodes, or direct Quartz callers share a store, one can replace the job between the ID check and deletion. Serialize cancellation and reuse of the same name across those writers, or use a new name for each generation.

Runtime control:

```java
scheduler.pause("DailyReportAgent");
scheduler.resume("DailyReportAgent");
scheduler.cancel("DailyReportAgent");
scheduler.shutdown();
```

Agent definitions (model, system prompt, toolkit, skill repositories) stay in the memory of the process that called `schedule(...)`; Quartz persists only the job and its triggers. If a trigger fires in a JVM where that scheduler or task is not registered, for example right after a restart with a persistent job store, the run fails with a `JobExecutionException` and an error log instead of being recorded as successful. Quartz neither refires it immediately nor removes its schedule.

## XXL-Job mode

### Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-scheduler-xxl-job</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

### Usage

```java
import com.xxl.job.core.executor.impl.XxlJobSpringExecutor;
import io.agentscope.extensions.scheduler.xxljob.XxlJobAgentScheduler;

// 1) Boot the XXL-Job executor
XxlJobSpringExecutor executor = new XxlJobSpringExecutor();
executor.setAdminAddresses("http://localhost:8080/xxl-job-admin");
executor.setAppname("agentscope-demo");
executor.setAccessToken("xxxxxxxx");
executor.setPort(9999);
executor.start();

// 2) Wrap it as AgentScheduler
AgentScheduler scheduler = new XxlJobAgentScheduler(executor);

// 3) Register an Agent as a JobHandler
ScheduleAgentTask task = scheduler.schedule(agentConfig, ScheduleConfig.builder().build());
```

After registration, **configure the schedule (CRON, parallelism, routing) in the XXL-Job admin console**. The Agent name `DailyReportAgent` shows up there as the JobHandler.

## Binding runtime objects

Use `RuntimeAgentConfig` (a transitional API that may evolve) when you need to bind a Toolkit, Hooks, or Skills:

```java
RuntimeAgentConfig agent = RuntimeAgentConfig.builder()
    .name("OpsAgent")
    .modelConfig(modelConfig)
    .sysPrompt("Run health checks and send alerts.")
    .toolkit(toolkit)
    .skillRepository(skillRepository)  // Call repeatedly to add repositories
    .build();
```

Each fresh Agent created for a trigger reads the configured repositories through the dynamic Skill path. Repositories are owned and closed by the caller, not by the Scheduler or Agent. Shared repositories must support concurrent reads. Close them after the Quartz task is cancelled or the XXL-Job scheduler is shut down, and no execution is still running.

Repositories are not written to Quartz or XXL-Job scheduling metadata, persisted with the task configuration, or automatically distributed across nodes. Repository instances are available only in the JVM that holds the task’s `RuntimeAgentConfig`.

With a persistent Quartz JobStore, calling `schedule(...)` after a restart does not rebind an existing job to a new `RuntimeAgentConfig`. Reusing the same job name can cause Quartz to throw `ObjectAlreadyExistsException`. Triggering the stored job does not restore the model or repositories.

Scheduled agents use `load_skill_through_path` to read resources directly from memory or the original Skill directory. They do not create temporary copies for code execution.

The agent installs the Core runtime loader on its own Toolkit or reuses an existing one. The caller’s Toolkit is unchanged. To keep `load_skill_through_path` available after `reset_equipped_tools` and let the model select the resource, keep the loader local and ungrouped. Leave `skillId` and `path` unset in its preset parameters. Other presets are allowed.

The task fails before reading any repository or calling the model if the loader is routed externally, belongs to any group (even an active one), or has a preset for either argument. A static `SkillHook`, a static `SkillBox` loader, or a custom tool with the same name (including one supplied by a Hook) also causes this failure. Remove conflicting registrations or rename the custom tool.

A repository read failure is logged as a warning and skipped, and the task still runs. If no Skill is available, that execution has no Skill prompt.

Scheduled calls do not accept a caller `RuntimeContext` and carry no user or session identity. A `RuntimeContextSkillRepository` cannot rely on user context for isolation, and all skills returned by a repository are visible by default. Use a fixed-scope repository for each task in multi-tenant scenarios. The Scheduler currently passes only repositories; `SkillFilter`, `dynamicSkillsEnabled`, and `skillCodeExecutionEnabled` retain their `ReActAgent` defaults of `all`, `true`, and `false`, respectively.

## Choosing one

- **Local or small cluster, no external scheduler service** → Quartz
- **Need a console, cross-node routing, task logs** → XXL-Job
- **Bring your own scheduler framework** → implement the `AgentScheduler` SPI
