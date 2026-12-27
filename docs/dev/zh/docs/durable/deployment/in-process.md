---
title: "Agent 与应用同进程部署"
description: "在业务应用内运行 Agent 和本地工具，通过共享 PostgreSQL 支持重启恢复和多副本接管。"
en_link: /dev/en/docs/durable/deployment/in-process
---

如果工具可以使用业务应用的网络、凭据和运行环境，就可以将会话 API、Agent 和本地工具放在同一个应用进程中。图中的 **Durable Agent** 包含 Harness 的推理循环和嵌入应用的 `DurableRuntime`。应用按需调用外部模型或业务 API，将恢复所需的执行记录保存在进程外的 PostgreSQL 中。

![会话 API、Durable Agent 和本地工具位于同一应用进程，PostgreSQL 在进程外保存执行进度。](/imgs/durable-deployment/in-process-zh.svg)

**同进程部署也支持多个应用副本。** 多个兼容副本共享数据库和工作区，就能跨机器接管任务。工具需要单独授权或独立扩容时，可以选择 [Brain 与 Hands 分离部署](/dev/zh/docs/durable/deployment/brain-and-hands)。

## 一次请求怎样执行

用户通过会话 API 提交消息。应用调用 `session.submit(requestId, input)`，Runtime 将请求保存为一个 Turn。API 此时就可以返回 `turnId`。执行实例取得就绪 Turn 的租约后，Harness 驱动模型推理，按权限策略调用本地工具，并将结果交给模型继续推理。

用户可以通过应用的 [SSE 入口](/dev/zh/docs/durable/features/session-events)查看进展，也可以关闭页面，稍后从原会话读取结果。客户端连接断开后，应用进程仍能继续执行。

## 应用重启后怎样继续

单实例部署时，任务在应用离线期间保留最后提交的进度，等应用重启后再继续。多副本部署时，其他副本可以在原实例释放租约或租约到期后自动认领就绪任务。两种情况下都沿用**同一个 Turn**，用户无需重新提交请求。

接手实例可以复用已保存的完整模型回复、工具结果和业务状态。如果只收到部分模型输出，这一轮推理可能重新发起。仍在等待审批或回调的 Turn 会继续等待原来的条件。主动暂停的 Turn 需要显式恢复。

### 本地工具执行到一半怎么办

进程退出时，本地函数随之停止，函数栈和内存中的中间值也会丢失。恢复方式取决于工具最后保存了什么。

| 中断时的进度 | 接手实例如何处理 |
| --- | --- |
| 已保存工具结果 | 将结果交给原工具调用，继续推理。 |
| 分阶段工具已提交检查点 | 从已保存的阶段继续。提交前的操作可能再次执行。 |
| 普通工具已派发，尚未保存结果 | 默认禁止自动重放。只有事先声明可安全重放的调用才可自动重试。可能已修改外部系统时，先核实原操作。 |

具体的重放策略和核实方法见[工具执行与结果返回](/dev/zh/docs/durable/features/interruption-recovery#工具执行与结果返回)。如果工具已有独立的作业服务，也可以[通过 Executor 跟踪原作业](/dev/zh/docs/durable/features/tool-execution#接入自己的作业服务)，无需另设 Hands Worker。

## 将应用部署为多个副本

沿用[快速开始](/dev/zh/docs/durable/quickstart)的 Harness 适配器，引入 `agentscope-extensions-jdbc`、`agentscope-durable-runtime` 和 PostgreSQL 驱动 `org.postgresql:postgresql`。应用提供连接池和 `DataSource`。下面的 `dataSource` 指向各副本共用的数据库和 schema。切换后端不会自动迁移原 SQLite 数据。

**部署时初始化表结构。** 首次部署时使用有建表权限的账号执行一次。

```java
import io.agentscope.extensions.jdbc.durable.JdbcDurableBackend;

JdbcDurableBackend.initializeSchema(dataSource);
```

**启动每个执行副本。** 下面的 `adapter` 是快速开始中由 `AgentScopeAdapter.forHarness` 创建的适配器。常规启动只检查表结构。每个副本创建自己的 Runtime，调用 `start()` 后开始发现并认领就绪任务。默认使用数据库扫描，无需消息队列。

```java
import io.agentscope.durable.DurableRuntime;
import io.agentscope.extensions.jdbc.durable.JdbcDurableBackend;

var backend = JdbcDurableBackend.from(dataSource);
var runtime = DurableRuntime.builder()
        .backend(backend)
        .harness("quickstart-demo", "v1", adapter)
        .build();
runtime.start();
```

**保留原任务需要的资源。** 接手实例要能加载原 Thread 绑定的 Agent 名称、定义版本和状态版本，并注册匹配的工具。快速开始中的本地目录只对本机可见。跨机器读取工作区文件时，使用共享挂载或通过 [`RemoteFilesystem` 接入 Durable 工作区](/dev/zh/docs/durable/features/context-compaction#配置-harnessagent)。外部文件、沙箱卷和对象存储也要对接手实例可用。

## 验证跨实例接管

在测试环境启动两个副本，用一个[需要审批的工具](/dev/zh/docs/durable/features/tool-execution#工具审批与执行-hooks)验证接管。

1. 提交请求，记录 Session、Thread 和 Turn 的标识。等待 Turn 进入 `WAITING`，确认审批请求可见。
2. 停止发起审批的副本。在另一个副本上调用 `runtime.getSession(key).getThread(threadId).getTurn(turnId)`，通过 `turn.answerableInteractions()` 确认原审批仍在等待答复。
3. 由授权用户通过另一个副本[答复原审批](/dev/zh/docs/durable/features/interruption-recovery#在已授权的处理器中回答审批)。确认原 Turn 继续执行并返回结果，同一 Thread 没有多出一条用户请求。

查询原 Turn 只会读取进度。接管由已启动的 Runtime 自动完成。滚动发布和故障排查见[部署配置参考](/dev/zh/docs/durable/deployment/sse-and-mq#滚动发布与故障排查)。

## 注册数据库提供商

JDBC 扩展通过 `ServiceLoader` 发现 `AbstractJdbcDialect` 实现。该基类已实现 `DurableRecordDialect`。只有数据库兼容内置方言的 SQL、加锁行为和时钟语义时，才应继承对应方言。下面的例子假设数据库完全兼容 PostgreSQL，包括数组绑定、批量 CTE 和 `SKIP LOCKED`。

```java
package example;

import io.agentscope.extensions.jdbc.dialect.vendor.PostgresDialect;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;

public final class ExampleDialect extends PostgresDialect {
    @Override
    public boolean supports(DatabaseMetaData metadata) throws SQLException {
        return "ExampleDB".equalsIgnoreCase(metadata.getDatabaseProductName());
    }

    @Override
    public String durableName() {
        return "example";
    }
}
```

在提供商 JAR 内创建 `META-INF/services/io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect`，文件中只写一行 `example.ExampleDialect`。将 JAR 和驱动放入应用类路径。使用 `JdbcDurableBackend.from(dataSource)` 自动发现，或通过 `JdbcDurableBackend.builder().dataSource(dataSource).dialect(new ExampleDialect()).build()` 显式指定。

如果数据库的 SQL 不同，请继承 `AbstractJdbcDialect`，实现厂商方法并覆盖 Durable 的建表、插入、更新或插入、锁、时钟和有序范围查询方法。每张表的第一条 DDL 建表，后续语句建索引。写入时先锁定作用域再检查版本，等待锁后再读取数据库时间。键和范围边界均按 UTF-8 字节序比较。驱动未支持相应协议时，保持 `durableBatch()` 返回 null、`durablePush()` 返回 false。部署前在目标数据库上运行会话和用户 API 契约测试。

`initializeSchema` 仅创建 `durable_records`、`durable_parts`、`durable_work` 及其索引。普通 JDBC 构建器默认不启用 Durable。先关闭运行时和后端，再关闭连接池。旧模块 `agentscope-extensions-durable-jdbc` 的入口已弃用。用 `JdbcDurableBackend.local(path)` 替换 `LocalBackend.open(path)`，用 `JdbcDurableBackend.builder()` 替换 `PostgresBackend.builder()`，原有表和对象文件可继续使用。
