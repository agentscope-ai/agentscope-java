---
title: "多端协作"
description: "从另一台设备加入会话，向执行中的 Agent 补充指令、管理排队任务、处理审批，并协调多个客户端的并发操作。"
en_link: /dev/en/docs/durable/features/multi-client
---

客服在网页上发起退款调查，主管在手机上查看证据并批准退款。即使客服关掉了网页，主管仍能处理审批。客服再次打开会话时，可以看到主管的决定和 Agent 后续的处理结果。

**多个客户端共享同一个 Session 中的任务和进度，各自决定何时加入、关注哪些事件。** 业务应用决定谁可以查看、修改或审批，Durable 负责保存操作、校验任务状态，并将变化传递给订阅者。

| 协作场景 | 应用如何实现 |
| --- | --- |
| 换设备继续查看，或邀请同事旁观 | [打开原会话](#加入正在执行的会话)，从快照加载页面，再订阅变化 |
| 调整调查方向，补交一份银行回执 | [向当前 Turn 发送输入](#向执行中的-agent-发送输入)，保留原任务 |
| 安排调查结束后的工作 | [提交和管理排队任务](#管理排队任务)，开始前可以编辑、取消或改为插话 |
| 主管在另一台设备审批，业务系统接收银行回调 | [找到原任务并答复](#跨端审批与外部交互)，由 Agent 继续处理 |
| 在电脑上暂停，稍后从手机继续 | [控制原 Turn](#跨端控制任务)，保留已经完成的工作 |
| 两人同时编辑或审批，或提交后网络中断 | [处理冲突和重试](#多端并发与一致性)，避免重复提交或覆盖他人的修改 |

## 多端协作模型

![业务应用在同一进程内校验操作权限并调用内嵌的 DurableRuntime。网页、手机和控制台各自通过 SSE 订阅同一 Session 的事件。](/imgs/durable-deployment/multi-client-zh.svg)

**用户和设备无需各自创建 Thread。** Session 标识业务会话，同一 Thread 中的任务共享上下文并按顺序执行，Turn 标识一次请求。两个人共同调查一笔退款时，使用同一 Thread。需要调整调查方向或答复审批时，还要指定原来的 Turn。需要独立上下文和执行队列时，可以另开 Thread。

网页可以订阅整个 Session，显示消息和工具输出预览。手机可以只跟踪需要审批的 Turn，控制台可以只展示任务状态。每个订阅分别保存游标。关闭一个页面只结束该页面的订阅，其他设备和 Agent 继续工作。

## 加入正在执行的会话

沿用[快速开始](/dev/zh/docs/durable/quickstart)中的 `runtime`。业务应用根据当前用户有权访问的工单找回 `sessionKey`，打开原会话。下面的 Java 代码订阅主 Thread，如果工单保存在其他分支，改用 `session.getThread(threadId)`。

```java
import io.agentscope.durable.DurableMessages.Input;
import io.agentscope.durable.EventStreamOptions;
import io.agentscope.durable.EventStreamOptions.EventDeltaType;
import io.agentscope.durable.SessionStreamEvent;

var session = runtime.getSession(sessionKey);
var thread = session.mainThread();
var options = EventStreamOptions.builder()
        .fromSnapshot()
        .deltas(EventDeltaType.MESSAGE, EventDeltaType.TOOL_OUTPUT)
        .build();

var subscription = thread.subscribeEvents(options, event -> {
    if (event instanceof SessionStreamEvent.SnapshotReset reset) {
        reset.snapshot().turns().forEach(turn ->
                System.out.println(turn.turnId() + " " + turn.status()));
    } else if (event instanceof SessionStreamEvent.Committed change) {
        System.out.println(change.event().turnId() + " " + change.event().type());
    } else if (event instanceof SessionStreamEvent.EventDelta preview) {
        System.out.println(preview.data());
    }
});
```

1. **首次加入。** 用 `snapshot.turns()` 显示任务和队列，用 `snapshot.projection()` 加载消息、工具和交互。把每个操作按钮绑定到相应的 `turnId`。最近提交的任务可能还在排队。
2. **持续观察。** 收到已提交事件时更新页面。实时预览只用于即时展示。没有预览需求的客户端可以省略 `deltas(...)`。
3. **离开或重连。** 离开时调用 `subscription.close()`。回来时用原视图和对应游标续读，或重新从快照加载。重新打开页面无需提交任务或调用 `resume`。

[会话管理](/dev/zh/docs/durable/features/session-events)介绍了如何将事件应用到页面、保存游标和恢复 SSE 连接。

## 向执行中的 Agent 发送输入

**先检查适配器的补充输入能力。** `adapter.capabilities().features().supplementalInputs()` 表示能否在执行中消费新输入。AgentScopeAdapter 支持 `steer`、`inject` 和 `convertQueuedToSteer`。Spring AI、Spring AI Alibaba 和 LangChain4j 示例未启用这项能力。对这些适配器的活动 Turn 发出上述命令会收到 `INVALID`，原审批和排队消息保持不变。

这些入口请用 `submit` 排队。审批和回调用适配器支持的 `respond` 或 `signal`。对于升级前已经接收、尚未应用的插话，可以在 Turn 结束前调用 `turn.withdraw(newRequestId, originalInputRequestId)`。详见[框架适配对照表](/dev/zh/docs/durable/index#框架适配)。

Agent 正在执行退款调查 A。客服又发来一条消息，应用需要区分用户想让 Agent **在当前任务中考虑它**，还是**完成调查后再处理它**。

```mermaid
flowchart TD
    B{"新输入何时处理？"} -->|当前调查| C["steer 补充要求<br/>inject 补充材料"]
    B -->|调查结束后| D["submit 创建报告任务 B"]
    C --> E["A 在下一轮推理时读取输入"]
    D --> F["B 在同一 Thread 排队"]
    E --> G["继续调查 A"]
    F -->|A 结束| H["开始执行报告任务 B"]
```

### 调整当前任务或提交后续任务

从页面选中的调查任务取得 `activeTurnId`。假设调查仍在运行，下面三个操作各自对应一次用户动作。示例用易读的请求 ID，实际应用应为每次新动作生成独立的 `requestId`。

```java
var investigation = thread.getTurn(activeTurnId);

investigation.steer("guide-1", "先核实是否已有退款，避免重复处理");
investigation.inject("receipt-1", Input.text("银行查询结果显示上一笔退款已退回"));

var report = thread.submit("report-1", "调查结束后生成一份处理报告");
```

- `steer` 表达新的要求，`inject` 提供参考材料。AgentScopeAdapter 将两者作为用户输入交给原 Turn，在下一次可接收输入的推理边界应用。正在生成的内容和已发出的工具调用不会被强行中断。
- `submit` 返回新 Turn 的句柄。同一 Thread 按服务端受理顺序处理任务。即使调查 A 正在等待审批或已经暂停，报告 B 也会继续排队。
- 要撤回尚未应用的指导，调用 `investigation.withdraw("withdraw-1", "guide-1")`。第一个参数标识本次撤回，第二个参数指向原指令。若指令已被消费，撤回会返回 `CONFLICT`。

### 管理排队任务

报告 B 尚未开始时，用户可以修改要求。将页面显示报告时的 `turnId` 和 `inputRevision` 一起传回服务端。下面的 `reportTurnId` 和 `displayedInputRevision` 来自同一条队列记录。

```java
var edit = thread.editQueuedInput(
        "edit-1", reportTurnId, displayedInputRevision,
        Input.text("只列出已核实的退款时间和金额"));
```

编辑保留消息 ID 和队列位置。页面显示修改后的内容和 `edit.inputRevision()` 后，如果用户决定把这项要求并入调查 A，可选择“改为插话”。

```java
var moved = thread.convertQueuedToSteer(
        "move-1", reportTurnId, investigation.turnId(), edit.inputRevision());
```

转换后，报告 B 进入 `CONVERTED`，原消息沿用相同的 `messageId`，成为调查 A 的指导指令。B 不再单独执行。页面可以用 `moved.sourceTurnId()` 移除队列项，用 `moved.turnId()` 继续跟踪调查。**转换不会替用户完成审批，也不会解除暂停。**

如果用户只想删除排队任务，调用 `thread.getTurn(reportTurnId).cancel("cancel-report-1")`。

## 跨端审批与外部交互

退款工具可以通过[执行前策略](/dev/zh/docs/durable/features/tool-execution#工具审批与执行-hooks)要求人工确认。主管可以在审批请求产生后才打开手机，通过快照获得同一条待办。下图展示主管同意且任务未暂停时的过程。

```mermaid
sequenceDiagram
    participant W as 客服网页
    participant D as 业务服务与 Durable
    participant M as 主管手机
    W->>D: 提交退款调查
    Note over D: Agent 请求确认，Turn 等待审批
    D-->>W: 显示等待审批
    M->>D: 打开原会话
    D-->>M: 快照包含待审批的工具调用
    M->>D: respond 提交决定
    D-->>M: accepted
    D-->>W: 已收到答复，更新待办
    Note over D: Agent 应用决定，继续原 Turn
    D-->>W: 工具结果和任务进度
    D-->>M: 工具结果和任务进度
```

### 筛选仍可答复的待办

**用 `turn.answerableInteractions()` 渲染待办。** 这个查询只返回当前仍可手动答复的审批和外部工具请求。服务端在同一份快照中排除自动执行、已有未撤回答复的请求，以及正在取消或已结束的 Turn。通过 HTTP 调用 `interactions` 时，在请求的 `payload` 中加入 `"answerableOnly": true`。

```java
var requests = session.getThread(threadId).getTurn(turnId).answerableInteractions();
```

`turn.pendingInteractions()` 适合展示全部尚未结清的交互。比如手机在 Turn 暂停期间提交审批后，网页端刷新待办时应移除审批按钮。此时原交互仍在 pending 列表中，等待 Agent 应用。用户撤回尚未应用的答复后，该请求会重新出现在可答复列表中。

对于 `kind` 为 `confirmation` 的交互，服务端核验审批人权限、原工具调用和用户确认的参数。使用待办的 `threadId`、`turnId` 和 `id` 定位目标，`responseRequestId` 单独标识这次答复。批准传 `true`，拒绝传 `false`。

```java
var turn = session.getThread(threadId).getTurn(turnId);
var receipt = turn.respond(responseRequestId, interactionId, approved);
```

收到 `accepted` 后，提交端可以禁用按钮，其他端根据已提交的答复更新待办。`confirmation.applied` 表示 Agent 已应用决定，`interaction.resolved` 表示该交互已结清。退款是否成功还需查看工具返回的业务结果。

### 选择正确的交付方式

| 等待的内容 | 谁来处理 | API |
| --- | --- | --- |
| 是否允许执行退款 | 有权限的审批人 | `turn.respond(requestId, interactionId, approved)` |
| 手机拍摄的凭证 | [客户端工具](/dev/zh/docs/durable/features/tool-execution#在客户端执行工具)通过应用交回结果 | `turn.respondTool(requestId, interactionId, result)` |
| 银行的异步回执 | 后台服务校验回调，找到[自定义工具](/dev/zh/docs/durable/features/tool-execution#自定义可恢复工具)登记的等待键 | `turn.signal(requestId, "x.receipt.R42", payload)` |
| 自动执行的工具结果 | 已配置的执行器或 Hands Worker | 自动交付，客户端只展示进度 |

## 跨端控制任务

网页端调用 `turn.pause(pauseRequestId)` 后，页面先显示“正在暂停”。等状态变为 `PAUSED`，手机端就可以使用这个 Turn 的 `revision` 提交恢复请求。把用户看到的暂停版本随按钮一起保存为 `pausedRevision`。

```java
var pausedTurn = session.getThread(threadId).getTurn(turnId);
pausedTurn.resume(resumeRequestId, pausedRevision);
```

暂停期间仍能保存审批答复。主管已经批准时，手机应显示“已答复，任务仍暂停”。如果恢复时仍缺少审批，任务会回到 `WAITING`。详见[中断与恢复](/dev/zh/docs/durable/features/interruption-recovery#主动暂停和恢复)。

暂停保留已提交的进度。若在 Spring AI 的 `forChatClient` 或 LangChain4j 示例中暂停一次尚未提交的调用，继续时可能重新发送整个请求。

用户决定终止任务时，调用 `turn.cancel(cancelRequestId)`。排队任务可立即取消。活动任务可能需要先核实已发出的工具调用，取消不会撤销已完成的退款。

### Turn 状态与可用操作

| 状态 | 界面可以提供的操作 |
| --- | --- |
| `QUEUED` | 编辑、取消，或将输入转给同一 Thread 中正在处理的任务 |
| `RUNNING` | 查看进度，补充要求或材料，请求暂停或取消 |
| `WAITING` | 用 `turn.progress().blockers()` 查看等待原因，答复相应待办或等待外部结果 |
| `PAUSING` / `PAUSED` | 等待暂停生效，进入 `PAUSED` 后允许恢复，也可以取消 |
| `CANCELLING` | 跟踪取消进度，核实尚未确认的外部结果 |
| `SUCCEEDED` / `FAILED` / `CANCELLED` / `CONVERTED` | 查看结果、失败原因或转换去向，新的独立请求使用 `submit` |

## 多端并发与一致性

### 区分重试与新操作

用户点击一次按钮时生成一个 `requestId`，在收到明确结果前保存目标和完整请求。同一 Thread 中，网络超时后用同一个 ID 和相同内容重试，`submit` 返回原 Turn，控制操作返回原回执。用同一 ID 改变目标、内容或操作会产生 `CONFLICT`。

新动作使用新 ID。两台设备分别点击“新任务”，即使文字相同，也可以创建两个 Turn。若多个入口实际代表同一笔业务请求，应用应让它们复用同一个请求 ID。

### 处理并发冲突

| 两端同时操作 | 服务端如何处理 | 客户端如何处理 |
| --- | --- | --- |
| 两端都看到报告的输入版本 0，网页先保存 | 版本升为 1，手机用版本 0 编辑或转换会收到 `CONFLICT` | 展示最新内容，保留本地草稿，让用户决定是否重新提交 |
| 两位主管分别答复同一个审批 | 首个有效决定被受理，另一请求收到 `CONFLICT` | 刷新待办和答复记录，避免重复审批 |
| 两端都尝试继续同一次暂停 | 仅对匹配的 `PAUSED` 状态和 `revision` 执行恢复 | 读取原 Turn，显示当前进度 |
| 发送指导时调查恰好结束 | 先完成的 Turn 拒绝新指导。如果指导先被受理，正常成功结束前必须已应用或撤回 | 刷新调查结果，再由用户决定是否另开任务 |

**版本号取自用户实际看到的页面。** 服务端若在保存前重新查询最新版本并替换用户提交的旧版本，就可能覆盖另一端刚完成的修改。编辑和转换用 `inputRevision`，恢复用 `revision`。

### 区分受理与生效

控制操作返回的 `CommandReceipt` 说明服务端已受理请求。客户端通过事件或重新查询确认后续结果。

| 操作 | 后续确认依据 |
| --- | --- |
| `steer` / `inject` | `signal.applied` 表示输入已被消费，`signal.withdrawn` 表示已撤回 |
| `respond` | 答复记录用于更新待办，`interaction.resolved` 表示交互结清 |
| `pause` / `cancel` | 分别等到 `PAUSED` / `CANCELLED`，如果任务先完成则展示实际终态 |

回执中的 `cursor` 指向该操作在所属 Thread 的提交位置。客户端应保存自己已经处理到的事件游标，直接跳到回执位置可能漏掉另一端刚提交的事件。

## 在业务系统中接入多端协作

可以沿用[会话管理中的 HTTP API 和 SSE](/dev/zh/docs/durable/features/session-events#业务系统如何提供-http-api)。业务服务将登录身份和工单映射到允许访问的 Session，校验每次查询、操作、订阅和重连。下面是一种工单系统的授权方案，具体角色和权限由应用定义。

| 角色 | 可查看的内容 | 允许提交的操作 |
| --- | --- | --- |
| 客服 | 本人工单的调查进度和工具结果 | 提交、补充、修改排队任务 |
| 主管 | 所负责工单的调查记录和审批参数 | 批准、拒绝、暂停、恢复、取消 |
| 观察人员 | 已授权的任务状态 | 只读 |
| 回调服务 | 与回执对应的业务记录 | 通过验证后交付指定结果 |

如果观察人员只能看任务状态，服务端应只返回允许展示的字段。关闭实时预览仍可能收到完整的已提交消息和工具结果。应用还需记录实际操作人，`requestId` 只用于识别一次操作。

<Accordion title="手机端如何通过 HTTP 提交审批？">

使用示例路由 `POST /api` 的 `control` 操作。将示例中的会话、分支、任务和交互 ID 换成当前待办的值。`target` 是交互的 `id`，`value` 是布尔决定。网络重试保留整个请求。

```json
{
  "version": "durable.v1",
  "operation": "control",
  "payload": {
    "session": { "namespace": "demo", "sessionId": "conversation" },
    "threadId": "main",
    "command": {
      "turnId": "turn-7",
      "requestId": "approval-42",
      "kind": "RESPOND",
      "target": "interaction-3",
      "value": true,
      "expectedRevision": 0
    }
  }
}
```

Spring MVC 和 WebFlux 的公共路由都可以用 `Authorizer.scoped`。原四参数回调仍可用，它只收到请求、操作名、命名空间和 Session。要区分同一 Session 的审批和取消，请使用结构化回调。下面的 `access` 是应用自己的授权服务，未明确授权时应拒绝访问。

```java
import io.agentscope.durable.http.DurableHttpApi.Authorizer;
import org.springframework.web.servlet.function.ServerRequest;

Authorizer<ServerRequest> authorizer = Authorizer.scoped((request, scope) -> {
    if (!access.canAccess(request.principal(), scope)) {
        throw new SecurityException();
    }
});
```

对上面的请求，检查 `scope.session()`、`scope.threadId()`、`scope.turnId()`，再校验 `scope.controlKind()` 为 `RESPOND` 且 `scope.target()` 是该用户可审批的交互 ID。取消同一 Turn 的动作是 `CANCEL`，需要独立授权。SSE 每次连接和重连也会授权。缺少 Thread 或 Turn 过滤条件时，须检查用户能否读取更大范围的事件。

</Accordion>

## 用两个窗口体验协作

按 [Session Chat 示例](https://github.com/agentscope-ai/agentscope-java/tree/main/agentscope-examples/agents/agentscope-chat)启动本地应用。默认使用离线模型。打开 `http://127.0.0.1:8087`，将带有 `?session=...` 的页面地址复制到第二个窗口。

1. **观察同一任务。** 窗口 A 发送 `/slow`，两个窗口都能查看执行进度。窗口 B 选择“新任务（忙时排队）”并提交“整理一份报告”。
2. **管理队列。** 在 A 点击“暂停任务”。两端都显示“已暂停”后，在 B 编辑报告要求，再点击“改为插话”。两个窗口中的排队项都会消失。
3. **跨端继续。** 在 B 点击“继续原任务”。查看 A 中的调查答复。“已转为插话”描述的是原排队项，调查结果属于原先运行的 Turn。
4. **跨端答复。** 调查结束后，A 发送 `/ask`。表单出现后在 A 暂停，在 B 提交答案。表单从两端消失，任务保持暂停。点击“继续原任务”后，Agent 使用已保存的答案继续。
5. **离开会话。** 关闭 A，仍可在 B 查看记录、提交新任务。

`/ask` 演示的是客户端回答问题。真实的退款审批还需要配置工具确认策略和审批人权限。
