---
title: "面向企业级的 AgentScope Super-agent 架构与实践"
description: "跟进一张订单导出工单，观察 Router 如何自主派工、接收插话、跨进程跟进子任务，以及工单服务如何查看和修订指定 Job。"
author: "刘军、巳酉"
---

“后台有 1,001 笔订单，导出的表里却只有 1,000 笔。少的那笔还在吗？我现在能重新导出对账吗？”

月末，客服把商户的这两个问题记在同一张工单上。查一遍订单记录，就知道那笔订单还在。可要回答第二个问题，还得有人修好导出程序，核对财务用的表格，再确认修复已经上线。

**客服回复了“订单还在”之后，谁来跟进余下的工作？**

我们希望客服只需在原来的对话里提问和补充要求。一个主 Agent 负责跟进整张工单，把调查、修复和评审交给不同的子 Agent。每当有结果回来，主 Agent 就能据此决定下一步。这就是本文所说的 **Super-agent**。

## 从多个对话窗口到一个能跟进任务的 Super-agent

同时用几个 Agent 写代码时，你可能也遇到过类似的事。一个窗口改代码，一个窗口跑测试，另一个窗口做评审。看到“评审通过”，你还得回头确认评审用的是哪一版代码。几个 Agent 可以并行工作，核对版本、转交结果、提醒下一位开工的事却都落在了你身上。

在 Super-agent 里，主 Agent（**Router**）接过了这些协调工作。它直接和用户对话，记住用户要解决的问题，决定把哪件事交给谁。每个子 Agent（**Worker**）有自己的上下文和工具，可以独立调查，把结论和依据交还给主 Agent。

分工之后，还有一个时间上的难题。客服希望马上得到答复，修复却可能要等到第二天。借助 **AgentScope Durable**，主 Agent 可以先回复客服，子 Agent 在后台继续调查。Durable 记下谁接了任务、工作进行到哪一步、结果应该送回哪段对话。即使期间服务重启，这些记录也还在。

![企业级 Super-agent 组件架构。业务入口经接入层连接 Router，任务运行时调度 Worker、保存进度并回传结果。](/imgs/v2/blogs/agentscope-durable-super-agent/01.png)

*图 1　主 Agent 分配工作，Durable 记录进度并送回结果。虚线框里的子 Agent 可以由另一个团队独立部署。*

还有一件事，光靠记住进度解决不了。两份报告都写着“测试通过”，主 Agent 该拿哪一份去安排评审？

## 一张工单如何走完调查、修复和评审

客服在工单 **CS-0317** 里附上商户提供的订单号和导出文件，请主 Agent 跟进。商户急着结账，客服希望每查清一件事就能及时回复。

### 少的是一笔订单，还是导出表里的一行？

主 Agent 同时安排了两项调查。一个子 Agent 用相同的条件重新导出，另一个去找财务上个月用来对账的样表。前者很快发现，导出程序每页读取 1,000 笔，取完第一页就停了。第 1,001 笔还在订单系统里。

**“订单还在，漏的是导出文件里的一行。这份文件先别用来结账。”** 客服可以先把这个结论告诉商户。

![工单 CS-0317 的两项并行调查。复现 Worker 查出订单仍在，Router 把结论交给客服。兼容性 Worker 找到财务旧样表，经 Router 交给修复 Worker。](/imgs/v2/blogs/agentscope-durable-super-agent/02a.png)

*图 2a　两项调查同时进行。查清漏行原因就能先答复商户，旧样表留给修复和评审时比对。*

### 能导出全部订单了，为什么还要改第二版？

主 Agent 请负责修复的子 Agent 改掉只读第一页的逻辑。第一版交给自动化测试系统（CI）时，回归测试只检查能否导出全部 1,001 笔订单。这时财务在项目群里补充说，月结脚本按列号读取金额，列名和顺序都不能变。

这就用上了之前找来的样表。旧表的第二列是金额。哪怕导出了全部订单，只要在金额前面插入一列，财务的脚本就会读错。主 Agent 把样表和新要求交给原来负责修复的子 Agent。它在原有的行数检查之外补了表头检查，提交了第二版。

主 Agent 告诉客服“正在等第二版的测试结果”。工单系统记下这版的提交编号和要通过的检查项，主 Agent 就可以结束这一轮，交由工单系统接收 CI 通知。超过约定时间还没收到通知，就按这两个条件主动查询。

![工单接入服务核对两次测试通知。第一版只查订单数，工单继续等。第二版也查列名和顺序，符合等待条件，服务唤醒 Router 安排评审。](/imgs/v2/blogs/agentscope-durable-super-agent/02b.png)

*图 2b　两版修复都可能通过测试。工单系统根据提交编号和检查项，判断哪份报告能触发评审。*

### 服务重启后，迟到的测试报告怎么办？

测试还在排队，运行主 Agent 的服务重启了。重启后，先到的是第一版的“通过”通知。工单系统发现报告上的提交编号与工单里等的那一版不符，就把报告留作历史记录，继续等第二版。

第二版的报告到了，提交编号和检查项都对得上。工单系统这才在原对话里发起评审请求。主 Agent 请评审子 Agent 用指定版本重新导出，逐行核对订单和金额，再和旧样表比对表头。

![原 Router 实例在共享工单记录中写下等待第二版导出回归的条件。服务重启后，接班实例读回这条记录，收到匹配的结果后委派评审。](/imgs/v2/blogs/agentscope-durable-super-agent/02c.png)

*图 2c　新实例沿用工单里记录的验收条件。商户不用重报问题，客服也不用重新解释哪一版有效。*

**“我们用修复后的程序导出了全部 1,001 笔订单，金额和表头也核对过了。等修复正式上线，我会通知您重新导出。”** 评审通过后，客服有了新的进展可以告诉商户。

这时如果让商户马上重试，拿到的仍然是少一行的旧结果。客服还要等发布系统确认修复上线，通知商户重新导出，最后等商户确认对账成功才能关单。

## 用 AgentScope 搭建持续在线的 Super-agent

刚才的故事里，有两种信息都得保留下来。**工单系统记住业务要求**，比如“等第二版的表头检查通过”。**AgentScope Durable 记住执行进度**，比如“修复交给了哪个子 Agent，结果要送回哪段对话”。主 Agent 拿到这些信息，才知道下一步该安排评审，还是继续等。

在 Java 应用里，`DurableRuntime` 和 `HarnessAgent` 可以运行在同一进程中。前者通过持久存储保存进度并调度任务，后者调用模型、选择工具、执行权限检查。下面先看它们如何配合，再看应用要写哪些代码。

### 客服已经收到答复，调查为什么还能继续？

同一段对话里的请求默认排队处理。如果主 Agent 要等两项调查都结束才能回复，那么即便已经找到了那笔订单，客服追问“订单还在吗”时，也得等另一项调查做完。

派工时可以先问一个问题，**缺了这项调查的结果，主 Agent 还能给用户有用的答复吗？**

| 这轮需要什么 | 主 Agent 怎样安排 | 结果回来时 |
| --- | --- | --- |
| 必须拿到核查结果才能回答 | 同步委派。主 Agent 等子 Agent 交回结果。 | 继续原来这一轮，用核查结果回答用户。 |
| 先告诉客服已经受理，后面继续跟进 | 异步委派。主 Agent 拿到任务编号就能答复，子 Agent 独立工作。 | 通知主 Agent。它可以结合后来的消息决定下一步。 |

CS-0317 适合异步委派。**Router 决定派什么任务，Durable 负责把任务建起来。** Router 调用 `start_job` 时只需选定一个子 Agent，说明要做什么。Durable 为这次委派创建后台任务（**Job**），安排子 Agent 独立执行，再把任务编号和执行位置交还给 Router。

如果选择第一种，可以用 `DelegationExecutor` 让 Durable 跟踪同步委派。取消发起委派的这一轮时，Durable 也会请求取消对应的子任务。异步 Job 则可以在这轮结束后继续运行，需要单独取消。

![同步委派时新用户 Turn 排队。异步 Job 受理后，Router 可在修复期间开始新 Turn 并指导同一个 Worker。](/imgs/v2/blogs/agentscope-durable-super-agent/03.png)

*图 3　同步委派等结果，异步委派先拿回执。后一种方式让主 Agent 在调查期间也能处理客服的新消息。*

主 Agent 先回复了“正在调查”，发起调查的那一轮就结束了。等调查有了结果，该把它送到哪里？

### 子 Agent 做完了，结果怎样回到原对话？

**结果送回发起委派的那段对话。** 在这个应用里，CS-0317 对应一个会话（**Session**）。会话里可以有多段各自保留上下文的对话，每段称为一条 **Thread**。Router 在主 Thread 上处理用户消息，每处理一个新请求，就开启一轮工作（**Turn**）。

Router 第一次派出复现任务时，Durable 创建一条子 Thread，在里面启动第一轮工作。查找财务样表是另一份 Job，有自己的子 Thread。两项调查可以并行。**Job 标识交办的这件事，Thread 保存处理它的上下文，Turn 标识其中某一轮工作。** 同一份修复任务做了两版，就可以沿用原来的 Job 和子 Thread，分别跟踪两轮结果。

复现完成时，Durable 把结果和一条待投递的通知一起保存，再把通知送回主对话。Router 先看到任务编号、状态和摘要。需要核对查询结果时，它可以调用 `get_job` 取回详细记录。

**收到通知，是否就要立刻调用模型？** 考虑两项调查几乎同时完成的情况。如果主 Agent 正准备回答客服，就可以把两份结果合在一起看。如果它已经答复过、眼下无人提问，也可以由 Durable 唤醒它，主动推进修复。

![子任务完成通知先持久写入父 Thread。执行中的父 Turn 在下次推理读取，空闲时可启动后台 Turn，等待审批时保留通知。](/imgs/v2/blogs/agentscope-durable-super-agent/04.png)

*图 4　通知先送回主对话。主 Agent 可以在本轮读到它，也可以稍后另起一轮处理。*

这里的“唤醒”，指的是在原来的主对话里自动开始新一轮工作。具体怎么处理，取决于通知到达时主 Agent 在做什么。

| 通知到达时 | 接下来会发生什么 |
| --- | --- |
| 上一轮已经结束 | 排队的用户请求优先。队列空闲且允许自动唤醒时，Durable 启动一个后台 Turn，用户不用再问一句“有结果了吗”。 |
| 正在回答用户 | 主 Agent 可以在下一次调用模型前读到通知。一轮里可以读到多份结果。 |
| 正在用 `await_job` 等这项工作 | 结果交回正在等待的那一轮。即使这次等待超时，后台任务也能继续。 |
| 正在等人批准另一项操作 | 先保留通知。调查完成与批准发布是两件事，只有对应的审批答复才能解除这项等待。 |

默认情况下，按本文方式声明的子 Agent 完成任务后可以唤醒主 Agent。如果希望等客服下次提问时再汇总，可以为这个角色设置 `wakeOnCompletion(false)`。通知仍会保存。

### 换一个服务实例，怎样知道上次做到了哪里？

前文的测试报告迟到时，工单系统靠保存的版本号认出了旧报告。假如重启发生得更早，正好赶上两个 Agent 交接工作，Durable 又靠什么避免重复派工或遗漏结果？

**派工后没拿到回执。** Durable 在创建子任务时一并保存它和原工具调用的关系。新实例接手后，用同一次工具调用的标识就能找回已受理的任务，无需让模型再派一次。

**结果已保存，主 Agent 还没读到。** 新实例可以把与结果一起保存的通知补发出去。如果通知已经送达，只是发送方没收到确认，主对话会用子 Turn 的编号识别重复通知。第二版修复属于新的一轮，有自己的编号，它的报告仍会送到。

![节点 A 提交修复结果后，Durable 从子 Thread 发件箱投递到父 Thread 收件箱，唤醒节点 B 上的 Router。A 或 B 中途退出，兼容副本可从检查点接管原 Turn。](/imgs/v2/blogs/agentscope-durable-super-agent/05.png)

*图 5　节点 A 保存结果和待发送通知。节点 B 读取共享记录，接着处理主对话中的工作。*

实际部署时，多个实例可以通过共享的 PostgreSQL 读写进度，也可以额外用 RocketMQ 加快任务唤醒。原实例失联、执行租约到期后，能加载原 Agent 定义版本并读懂已保存状态的实例就能接手。对外跟踪的 `turnId` 保持不变，新的执行尝试（**Run**）有自己的 `runId`。

**哪些结果可以直接复用？** 已保存的工具结果可以直接复用。模型只生成了一半的答复，可能需要重新生成。如果请求已经发给 CI，却没能保存回执，测试可能已经在跑。应用应先按调用编号向 CI 查询，确认可以安全重试后再发起请求。

同样，数据库里保存了候选文件的路径，新实例也得能读到那个文件。多实例部署时，要把评审用的文件放在共享工作区或双方都能访问的存储中。

**评审 Agent 和测试工具也可以部署在不同地方。** 如果另一个团队已经有评审 Agent，主 Agent 可以通过 `RemoteSubagentAdapter` 把评审委派过去，仍然按 Job 跟进。如果只是测试环境在内网，评审 Agent 可以留在本地，把运行测试的工具交给内网执行器（Hands）。

### Router 怎样自主派工和跟进任务？

在工单系统里，开发者预先准备好子 Agent 及其权限。一次请求要派出几份任务，哪些可以同时开始，什么时候提交评审，由 Router 根据用户要求和已经拿到的证据决定。

**先告诉 Router 有哪些角色可以用。** 下面以常驻服务为例，应用启动时完成注册。`orderSupport` 用于创建 Router，`reproduce` 展示了为复现角色准备工作区和工具的方式。其余角色也各自提供创建 Agent 的工厂。`backend` 是应用配置的持久存储后端。

```java
Supplier<HarnessAgent.Builder> reproduce = () -> HarnessAgent.builder()
        .name("reproduce").model(model)
        .workspace(reproduceWorkspace).toolkit(exportTools.get());

var router = HarnessAgent.definition("orders-router", "v1", orderSupport)
        .subagents(List.of(
                SubagentDeclaration.async("reproduce", "复现导出漏行", reproduce),
                SubagentDeclaration.async("compatibility", "找财务对账旧样表", compatibility),
                SubagentDeclaration.async("fix", "修复翻页并核对表头", fix),
                SubagentDeclaration.async("review", "按指定提交重跑导出", review)));

DurableRuntime runtime = DurableRuntime.builder().backend(backend)
        .harness(AgentScopeAdapter.forHarness(router)).build();
runtime.start();
```

`SubagentDeclaration.async` 声明的是可供选择的角色。`runtime.start()` 启动调度。**注册四个角色，不会自动创建四份 Job。** 同一个角色可以被多次委派，也可能一次都用不到。

例如，复现角色只需要读样本，修复角色可以写候选文件，评审角色可以读取指定版本并运行测试。应用按角色分配工具、工作区和凭据，Router 在这个范围内安排工作。

**客服建单时，应用只提交商户的问题。** 工单系统确认发送人有权访问这张工单，再用工单号创建会话。

```java
var key = new SessionKey("customer-service", "CS-0317");
var ticket = runtime.createSession(key, "orders-router");
var opened = ticket.submit("support:ticket-created:CS-0317",
        "后台有 1,001 笔订单，导出表只有 1,000 笔。订单还在吗？现在能重新导出吗？");
```

应用用 `opened` 跟踪主对话的第一轮工作。Router 读到问题，判断需要查清漏行的原因，还要知道财务平时用什么样的表格对账。两件事互不依赖，于是它调用两次 `start_job`，分别选择 `reproduce` 和 `compatibility`。

每次调用都会得到一份受理回执。回执中的 `jobId` 用于以后跟进这项工作，`child` 指向子 Thread 和本次子 Turn。Router 拿到两份回执，就可以先告诉客服“已安排调查”，结束第一轮。应用无需事先知道子任务编号，也不用手动创建子 Thread。

### 财务补充要求时，用 submit 还是 steer？

**需要单独答复时，用 `submit` 发起新一轮。** 默认示例中，财务消息到达时，Router 已经答复客服，第一轮已经结束。工单系统根据工单号找到同一个会话，再提交一条新请求。

```java
// 第一轮已结束。财务的消息进入主对话，开启第二轮。
var finance = runtime.getSession(key).submit("finance:msg-1755",
        "月结脚本按列号读取金额，请保留原来的列名和顺序。");
```

两次 `submit` 使用不同的请求号，得到两个不同的主 Turn。如果财务的消息早到一步，第二次提交仍会返回新 Turn 的句柄，但第二轮要在同一条主 Thread 上排队。**它等的是主对话的上一轮结束，无需等两个后台 Job 完成。** 如果应用只是因为网络超时而重发同一条消息，沿用原请求号和内容就能找回原 Turn。

**财务希望给当前任务补充要求。** 假设这条消息早到了一步，第一轮还在执行。此时可以用 `steer` 代替上面的第二次 `submit`。同一条消息只选一种方式。

```java
// 另一种时序。第一轮仍在执行，财务希望补充当前任务的要求。
opened.steer("finance:msg-1755",
        "月结脚本按列号读取金额，请保留原来的列名和顺序。");
```

`steer` 沿用 `opened` 的 `turnId`。Router 在下一次推理前读到这条要求。正在生成的内容和已发出的工具调用不会被强行打断。第一轮一旦结束，就不能再对它插话。若消息送达时恰好遇到这一轮结束，应用应先核对状态，确认插话未被受理后再决定是否提交新请求。

上述两种操作都把消息交给 **Router**。已经在另一条 Thread 上工作的子 Agent 仍按原来的任务说明执行。要改变那项工作，Router 还要把新要求交给对应的 Job。

### 收齐调查结果后，Router 怎样安排修复和评审？

**财务在修复开始前发来要求。** 这是默认运行方式。两项调查各自完成时，Durable 会把通知送回主对话。Router 从通知里拿到各自的 `jobId`，用 `get_job` 取回两份结果。

Router 现在既知道原查询只返回了 1,000 行，也拿到了原表头和财务要求。它把这三项信息写进任务说明，调用 `start_job` 派出 `fix`。修复完成后，Router 再把候选文件的摘要交给 `review`。评审确认文件没有被替换，订单、金额和表头也都正确，Router 才向客服汇报。

这几次派工都发生在 Router 的推理过程中。应用可以订阅事件来展示进度。为了让每次演示都有相同的调查步骤，仓库用离线模型 [TicketModel](https://github.com/agentscope-ai/agentscope-java/blob/909619c790fa941ef0899e38b1fd713e630a5dae/agentscope-examples/super-agent/src/main/java/io/agentscope/durable/examples/superagent/TicketModel.java) 模拟模型如何根据当前对话、通知和工具结果来选择下一步。换成在线模型后，可以让模型根据每次收到的证据选择工具。

**财务在第一版完成后发来要求。** 运行 `--late` 时，Router 已有一份修复 Job。它从第一轮的结果里取出 `jobId`，调用 `update_job` 在原来的子 Thread 中追加一轮。下面是一次这样的工具调用示意。`jobId` 取自派工回执，文中只显示了前几位。

```json
{
  "name": "update_job",
  "arguments": {
    "jobId": "exec_2e5807a1…",
    "mode": "ENQUEUE",
    "message": "保留原表头的列名和顺序，补上表头检查，再提交第二版修复。"
  }
}
```

`ENQUEUE` 在原来的子 Thread 中新增一轮，第一版结果仍可查询。如果第一版还在执行，Router 也可以调用 `update_job`，选择 `STEER` 并指定活动子 Turn 的编号，把要求补给那一轮。这两种模式都针对修复子 Agent，先前的 `opened.steer(...)` 则针对 Router 自己。Router 调用 `get_job` 时同时传入 `jobId` 和 `turnId`，分别取回两版结果。如果只按 `jobId` 判断是否已经读过结果，就会漏掉第二版。

### 用两个 Java 进程验证任务接管

第一个进程派出调查就退出，第二个进程能否在没人追问的情况下完成调查、修复和评审？可以用仓库里的离线示例试一试。

脚本依次启动两个 Java 进程，使用同一个 SQLite 数据目录。离线模型模拟 Router 和子 Agent 的决策。派工、通知、接管、查询和文件校验都实际执行。CI、上线审批和关单由接入应用负责。

准备 JDK 17 或更高版本和 Maven，在 AgentScope Java 仓库根目录运行以下命令，无需模型密钥。每次运行默认创建独立的临时目录。

```sh
bash agentscope-examples/super-agent/run.sh
```

**第一个进程派出两项调查。** 在 [SuperAgentExample](https://github.com/agentscope-ai/agentscope-java/blob/909619c790fa941ef0899e38b1fd713e630a5dae/agentscope-examples/super-agent/src/main/java/io/agentscope/durable/examples/superagent/SuperAgentExample.java) 的 `dispatch` 方法里，第一次 `submit` 后先调用 `finishRouterTurn(runtime, opened)`，确认第一轮结束，才提交财务消息。示例刻意只推进主 Thread。打印 `2 jobs recorded` 时，Router 已经答复了两条消息，两项调查仍在排队。随后这个进程退出。

**第二个进程打开原会话。** `resume` 阶段调用 `runtime.start()` 恢复正常调度。子 Agent 开始调查，完成通知唤醒 Router。此后，派出修复、安排评审、汇报结果都由 Router 推进。应用通过 `ticket.subscribeEvents(...)` 显示进展，整个阶段没有再次提交用户请求。

| 子 Agent | 可以从运行结果中核对什么 |
| --- | --- |
| `reproduce` 复现 | 对 1,001 笔订单执行旧查询，只导出 1,000 行。 |
| `compatibility` 核对旧表 | 从财务样本读出原表头 `order_id,total_cents`。 |
| `fix` 修复 | 生成候选文件 `candidate.sql`，返回它的 SHA-256 摘要。 |
| `review` 评审 | 先核对摘要，确认文件没有被替换。再重跑导出，逐行检查订单和金额，结果为 `1001/1001`，表头也与旧表一致。 |

第二个进程订阅事件时会先读取快照，终端可能再次显示已经完成的那一轮。对照子 Turn ID 就能认出同一份结果。

如果两份通知赶在同一轮结束前送到，Router 就可以一起处理。因此，收到四份结果未必需要自动发起四轮对话。要核对这个过程，可以比较主 Thread 上来源为 `background` 的 `turn.queued` 和每轮的 `signal.applied` 事件。

再试试改变财务消息到达的时间。对照终端里的 Job 和 Turn 编号，就能看见两种不同的调整。

```sh
bash agentscope-examples/super-agent/run.sh --steer
bash agentscope-examples/super-agent/run.sh --late
```

| 运行方式 | 财务要求交给谁 | 从输出中可以核对什么 |
| --- | --- | --- |
| 默认 | Router 的下一轮 | `Ticket Turn` 和 `finance via submit` 后面是不同的 Turn ID。 |
| `--steer` | 正在处理建单请求的 Router | `finance via steer` 沿用原 Turn ID。 |
| `--late` | Router 根据新消息给原修复 Job 追加一轮 | 两次 `fix` 的 Job ID 和子 Thread 相同，子 Turn ID 和文件摘要不同。`review` 核对第二版。 |

在 `--late` 中，第一个进程先生成 `draft.sql`，查到 1,001 行后停下来。第二个进程提交财务消息，修复子 Agent 在原来的上下文里找回调查证据，生成明确指定列名和顺序的 `candidate.sql`。终端最后显示 `Awaiting maintainer approval`，表明修复已经验证，仍待批准。

### 外围应用如何查看和干预 Agent 自主创建的任务？

假设客服打开 CS-0317，想查看第一版修复，或者亲自要求再做一版。工单页面可以展示 Router 已经创建的任务，并提供“查看结果”和“追加要求”等操作。**这些操作由页面请求触发，运行在工单服务的后端。** 没有人打开页面时，Router 和子 Agent 照常工作。仓库里的 [TicketJobs](https://github.com/agentscope-ai/agentscope-java/blob/909619c790fa941ef0899e38b1fd713e630a5dae/agentscope-examples/super-agent/src/main/java/io/agentscope/durable/examples/superagent/TicketJobs.java) 用命令行演示这两个操作。

**打开任务列表。** 后端检查用户是否有权查看这张工单，再从主 Thread 分页查询它派出的 Job。任务编号来自查询结果，页面保存选中行的 `jobId` 和子 `turnId`。

```java
// 工单页面请求任务列表。首页的 cursor 为 null。
var main = runtime.getSession(key).mainThread();
var page = main.listJobs(null, cursor, 20);
record JobRow(String jobId, String turnId, TurnStatus status) {}
var rows = page.items().stream()
        .map(job -> new JobRow(job.jobId(), job.child().turnId(), job.status()))
        .toList();
```

**查看具体结果。** 用户点开某一行时，后端用 `main.getJob(jobId, turnId)` 读取所选轮次的状态、结果或等待事项。`main.getJob(jobId, null)` 返回最近受理的一轮。查看第一版的修复结果时，要传入第一版的子 `turnId`。

**哪一行是修复任务？** 示例从已完成任务的报告里读取角色名。如果想在任务执行期间就显示角色和任务说明，可以订阅会话事件。在 `tool.requested` 中找到 `start_job` 的参数 `agent` 和 `task`，再用同一 `executionId` 关联 `tool.delegated` 中的子任务。这次 `start_job` 的 `executionId` 就是 `jobId`。即使 Router 两次选了 `fix`，页面也能区分这两份任务。

**点击“追加要求”。** 客服选择第一版修复后，后端校验权限，按页面传来的编号读取那一轮。在这个例子中，只有标记为草稿的修复结果允许追加财务要求。这里的 `FINANCE` 是示例里的财务要求。下面省略了草稿内容的校验。

```java
var selected = main.getJob(jobId, turnId);
if (selected.status() == TurnStatus.SUCCEEDED) {
    var receipt = main.commandJob(new JobCommand(
            "finance-revision:" + turnId, jobId, JobAction.ENQUEUE, null,
            Input.text(SuperAgentExample.FINANCE)));
    var revisionId = receipt.child().turnId();
}
```

`getJob` 里的 `turnId` 用于核对客服选中的草稿。`ENQUEUE` 把新工作排进这个 Job 的子 Thread，所以命令的目标 Turn 参数填 `null`。回执里的 `revisionId` 可用于跟踪第二版。示例对每份草稿只追加一次财务要求，用相同的请求号和内容重试会拿到原回执。

可以在一个新的数据目录里试试这个流程。以下脚本会停在第一版完成后，列出 Router 创建的 Job。

```sh
data=$(mktemp -d)
bash agentscope-examples/super-agent/run.sh --manual "$data"
```

在 `fix (draft)` 行找到 `jobId` 和 `turnId`，按[示例说明](https://github.com/agentscope-ai/agentscope-java/blob/909619c790fa941ef0899e38b1fd713e630a5dae/agentscope-examples/super-agent/README.md)把它们交给 `revise` 操作。工单服务直接追加修订，第二版完成后，仍由 Router 决定何时派出评审。

**同一条要求只交办一次。** 用户在主对话里补充要求时，由 Router 判断怎么跟进。用户在任务列表里明确选中某个 Job 操作时，工单后端直接执行 `commandJob`。Router 的 `update_job` 和应用的 `commandJob` 最终操作的是同一份 Job。如果两边都追加一次，就可能多排一轮修复。

### CI 结果来了，该发一条新消息，还是接着原来那一轮？

除了子 Agent 自动发回的结果，工单系统还会收到外部服务的消息。仍以第二版修复为例，CI 的报告该交给谁，取决于发起测试时有没有留下一个正在等待的工具调用。

**第一种，主 Agent 已经答复客服，原来那轮工作已经结束。** CI 通知由工单系统接收。工单系统验签，确认仓库和变更单属于这张工单，再比对等待记录中的版本和检查项。都匹配且测试通过，才用 `submit` 请主 Agent 开始新一轮评审。

```java
// expectedCommit 和 expectedCheck 来自工单里保存的验收条件
if (passed && expectedCommit.equals(commit) && expectedCheck.equals(checkName)) {
    runtime.getSession(key).submit("ci:review:" + gateId,
            "提交 " + commit + " 已通过订单导出回归，请评审这一版。");
}
```

比对提交编号和检查项，可以排除第一版的旧报告。还要防止第二版报告被处理两次。工单系统为这次验收分配一个固定编号 `gateId`，主动通知和定时复查都用它构造相同的请求号，提交相同的内容。这样两条路径只会发起一轮评审。

**第二种，主 Agent 调用了回调式工具，原来那一轮还在等结果。** 应用派发测试时，记下这次调用所属的会话、Thread、Turn 和交互编号 `interactionId`。核实报告确实对应这次调用后，用 `respondTool` 把结果交回原处。下面只展示测试通过的分支。

```java
var waiting = runtime.getSession(key)
        .getThread(threadId).getTurn(turnId);
var result = new DurableMessages.ToolResponse(false,
        List.of(new DurableMessages.Text("提交 " + commit + " 的导出回归已通过。")));
waiting.respondTool("ci:result:" + checkRunId, interactionId, result);
```

`false` 表示工具没有报错。`interactionId` 指明在等结果的是哪次调用。这样，主 Agent 就从那次工具调用之后继续，不需要用户再发消息。

这两个接口处理的是外部测试报告。子 Agent 完成后台 Job 时，Durable 会自动投递通知，应用无需把同一结果再提交一次。

## 总结

商户问“少的那笔订单还在吗”，查清漏行原因就能回答。商户问“现在能重新导出吗”，则要看修复有没有上线。两次答复之间，客服可以去处理别的工单，商户也可以离开对话。

Super-agent 把这段时间里的工作接了下来。主 Agent 决定下一步还缺什么，子 Agent 各自交回证据，Durable 在每次交接时保存进度。工单系统再用上线记录和商户的确认判断何时关单。**用户始终只需回到原来的对话，就能知道事情办到了哪一步。**

可以从[工单示例源码](https://github.com/agentscope-ai/agentscope-java/blob/909619c790fa941ef0899e38b1fd713e630a5dae/agentscope-examples/super-agent/src/main/java/io/agentscope/durable/examples/superagent/SuperAgentExample.java)中的 `dispatch` 和 `observeUntil` 读起，再看[接管与候选文件校验测试](https://github.com/agentscope-ai/agentscope-java/blob/909619c790fa941ef0899e38b1fd713e630a5dae/agentscope-examples/super-agent/src/test/java/io/agentscope/durable/examples/superagent/SuperAgentExampleTest.java)。测试还会再次打开会话，核对原来的答复和四个 Job 编号。

**延伸阅读**

- [运行工单示例及手动修订流程](https://github.com/agentscope-ai/agentscope-java/blob/909619c790fa941ef0899e38b1fd713e630a5dae/agentscope-examples/super-agent/README.md)
- [Super Agent 开发指南与远端委派](/dev/zh/docs/durable/applications/super-agent)
- [Agent 与 Hands 分离部署](/dev/zh/docs/durable/deployment/brain-and-hands)
- [AgentScope Durable 让企业 Agent 持续、可靠地运行](/v2/zh/blogs/agentscope-durable)
- [让 Agent 在云端长期稳定运行](/v2/zh/blogs/durable-agent-deep-dive)
- [从 Personal Agent 到企业智能体](/v2/zh/blogs/agent-as-a-service-architecture)
