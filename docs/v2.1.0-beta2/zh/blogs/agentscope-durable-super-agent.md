---
title: "AgentScope Durable 把 Super-agent 架构带到企业级分布式场景"
description: "以订单客服工单为例讲解 Super-agent 的 Router 与 Worker 分工，并用 AgentScope Durable 的异步子 Agent 让后台任务在服务重启后把结果送回原会话。"
author: "刘军、巳酉"
---

使用 Coding Agent 编码过程中，我们往往会同时开多个会话：一个用来改代码、一个用来查文档、第三个会话做 Review 评审。如果评审会话发现最初的假设有误，开发者就得停下手里的事，找到改代码的窗口，说明哪条建议适用、哪版结论已经过期。

人类的注意力是有限的，这种多会话之间来回切换的工作方式让使用者非常耗神：“我现在该看哪个窗口？”

用户在使用我们开放的企业Agent时，也会遇到同样的问题。比如订单客服 Agent 场景，处理一张工单，客服可能同时打开同一个 Agent 的两个会话，在一个会话里梳理商户反馈，在另一个会话里核对导出记录。商户补发的订单号刚记进第一个会话，第二个会话却还在按原来的条件查。客服得把订单号复制过去，再把核对结果带回来，才能接着答复商户。客服能不能只在原会话里补一次订单号，就在这里拿到核对结果？采用 **Super-agent** 架构，主 Agent 在客服所在的主会话里跟进工单，把核对任务派到独立会话。它记得哪个会话正在查这笔订单，收到新线索就转交过去，再把核对结果带回来。

本文将从典型的 Coding Agent 多会话分工讲起，拓展到企业智能体场景，以一个订单客服 Agent 如何跨团队协作推进工单流程处理为例讲清楚 Super-agent 核心架构。再用 AgentScope Durable 为实操案例，看看派工的服务在中途重启后，后台任务的结果如何回到原会话。

## 01 从多会话窗口，到一个能协调工作的 Super-agent

多会话窗口有一个直接好处，那就是**上下文隔离**：查文档的 Agent 可以读几十页资料，写代码的 Agent 可以反复跑测试，各自保留完整的工作记录。但隔离也有代价，评审会话里的一条纠正，默认只存在于那个会话。开发者还得判断改代码的人是否需要马上知道、手里的测试要不要停。切换会话时，他还要想起上次在等什么。并行任务越多，花在协调上的注意力就越多。如果把所有工作搬回同一个会话，大段测试日志又会挤占上下文，耗时的工具调用也会拖住后续对话。

Super-agent 把过去由开发者承担的协调工作交给 **Router**。它是直接与用户交互的主 Agent，负责记住目标、验收条件和已委派的任务。**Worker** 是执行一项具体委派的 Agent，有自己的会话、工具和工作区。交接时，Router 提供必要的约束和材料，Worker 交回结论、证据与产物位置。完整的日志留在各自会话里，遇到疑问再沿引用追查。这样既保留了独立上下文，也有人负责让一项工作的新发现影响下一项工作。

要让 Router 真能接过这份责任，一次派工应该在任务受理时就返回。如果主 Agent 调用子 Agent 之后一直等到工具返回，即便几个子 Agent 同时开工，主 Agent 也可能被最慢的一项占住。AgentScope 异步子 Agent（async subagent）由运行时独立调度，任务一经受理，Router 就拿到可查询的任务 ID，可以答复用户、继续派活或结束本轮。Worker 完成后再交付结果，哪份先回来就可以先用哪份，只有下一步确实依赖两份证据，才有必要等齐。主 Agent 自己正在处理一轮对话时，新的输入仍要排队，或者转化为对当前轮次的插话，后台任务则按各自节奏推进。

![企业级 Super-agent 组件架构。业务入口经接入层连接 Router，任务运行时调度 Worker、保存进度并回传结果。](/v2.1.0-beta2/assets/imgs/v2/blogs/agentscope-durable-super-agent/01.png)

*图 1：Router 负责主会话，任务运行时负责派工和结果投递。虚线框中的远端 Worker 通过服务接口接受委派。*

从用户端看，Grok Bot 让用户在日常沟通工具里派活，在需要授权时回来找人。OpenAI 的 Dots 让用户在主对话里改要求，也能单独打开后台任务看进展。在架构层，DeepSeek 的 Super-agent 原型展示了 Router 如何为独立工作的 Worker 分配任务。Anthropic 描述的 always-on agent 则说明了任务怎么过夜。事件和定时器负责唤醒，两次运行之间靠持久状态接续。

这些实践指向同一个核心原则：把派活与主对话解耦，让确定的事件、等待与状态流转由应用和运行时兜底，大模型只在真正需要判断时接续工作。放到企业场景里，这就要求我们的主 Agent 架构能够按业务流程把跨团队的协作脉络串联起来。

## 02 企业里的 Super-agent，怎样跨团队推进任务

商户做月结时问客服：“后台有 1,001 笔订单，导出的表里却只有 1,000 笔。少的那笔还在吗？我什么时候能重新导出对账？”客服把这次反馈记在工单 CS-0317。我们让订单客服 Agent 担任 Router，替客服跟进这张工单。要回答商户，它得先向研发查清订单去了哪里，再确认修好的文件确实能供财务对账。

### 1. 少的是一笔订单，还是导出表里的一行？

Router 把商户给的订单号和导出文件交给复现 Worker，同时请另一个 Worker 找出财务平时用来对账的旧样表。复现时发现，导出程序每页取 1,000 笔，读完第一页就停了。第 1,001 笔还在订单系统里，只是没写进文件。客服这时已经能告诉商户：“订单还在，先别用这份文件结账。”旧样表则交给修复 Worker，供它改完翻页逻辑后比对新旧文件。

![工单 CS-0317 的两项并行调查。复现 Worker 查出订单仍在，Router 把结论交给客服。兼容性 Worker 找到财务旧样表，经 Router 交给修复 Worker。](/v2.1.0-beta2/assets/imgs/v2/blogs/agentscope-durable-super-agent/02a.png)

*图 2a：两项调查可以并行。客服拿到漏行原因就能先回话，修复 Worker 则用财务旧样表核对新表。*

### 2. 为什么要等第二版修复？

修复 Worker 刚把翻页修复送去测试，财务就在项目群里补了一句：“月结脚本按列号取值，列名和顺序都别动。”Router 把这个要求交给原来的修复 Worker。它用旧样表补上表头检查，提交第二版补丁。第一版即使通过测试，也只验证了订单能导全。财务关心的列名和顺序是否仍与旧表一致，要等第二版的结果。

工单接入服务把 CS-0317 与第二版提交及其回归检查关联起来。Router 可以告诉客服“正在等新版测试”，然后结束本轮。研发的自动测试（CI）在后台继续跑，接入服务负责接收测试通知。到了复查时间还没消息，接入服务就按工单里记下的版本去 CI 核实。

![工单接入服务核对两次测试通知。第一版只查订单数，工单继续等。第二版也查列名和顺序，符合等待条件，服务唤醒 Router 安排评审。](/v2.1.0-beta2/assets/imgs/v2/blogs/agentscope-durable-super-agent/02b.png)

*图 2b：Router 结束本轮后，由工单接入服务等测试通知。通知迟到时，接入服务按记录的版本和检查名向 CI 复查。*

### 3. 服务重启后，这张工单怎么接着办？

测试排队时，运行 Router 的服务恰好重启。接班实例从工单的等待记录读到“等第二版的回归检查”。先到的通过通知属于第一版，工单继续等。等到第二版通过，Router 才请评审 Worker 对着这次提交重跑导出，并把核实的结果写回 CS-0317。

![原 Router 实例在共享工单记录中写下等待第二版导出回归的条件。服务重启后，接班实例读回这条记录，收到匹配的结果后委派评审。](/v2.1.0-beta2/assets/imgs/v2/blogs/agentscope-durable-super-agent/02c.png)

*图 2c：两个实例用同一张工单交接。第二版的回归通过后，接班实例就能安排评审，商户无需重新报障。*

客服终于能回答商户的第二个问题：“新版本已经能导出全部 1,001 笔，列名和顺序也跟旧表一致。修复还在等维护者批准，正式上线后我会通知您重新导出。”这时研发的评审已结束，客服的工单仍然开着，要等商户收到上线通知、重新导出并确认对账成功，才算办结。

## 03 用 AgentScope 搭建持续在线的 Super-agent

前面的协作里，有一个容易被忽略的间隔。主 Agent 已经答复了用户，它派出去的工作却可能才刚开始。过一会儿，另一个 Agent 交回结果，主 Agent 要能找到当初的目标，接着做决定。在 AgentScope 里，Harness 定义一个 Agent 怎么工作、能调用哪些工具和子 Agent。Durable 把任务归属、执行进度和等待条件保存下来，让下一轮能够接着上一轮的结果继续。

### 1. Durable 怎样组织会话和执行

从一次普通的对话看起。用户发来一条消息，Agent 查资料、调工具，可能经过几次模型推理才给出答复。用户稍后追问时，希望它记得上文。另一项独立调查却需要自己的上下文，否则两边的日志和中间结论很快会混在一起。Durable 用三种有不同生命周期的对象来组织这些工作。

| 对象 | 在运行中负责什么 |
| --- | --- |
| Session | 应用用命名空间和业务标识找回同一次业务会话。创建 Session 时会创建主 Thread。同一 Session 可以容纳多条 Thread，并提供统一的事件时间线。 |
| Thread | 保存一个 Agent 能接着使用的对话历史、检查点和有序任务队列。同一 Thread 依次推进各个 Turn，同一 Session 的不同 Thread 可以并行，各自保留上下文。 |
| Turn | 一次提交后可追踪的执行。一个 Turn 可以包含多次推理和工具调用，也可能停下来等审批。恢复后仍是原来的 Turn，后续追问则可以开新 Turn。 |

平时调用 `session.submit(...)`，输入就进入主 Thread。如果当前 Turn 还没结束，运行时可以先收下新消息，把它排到当前 Turn 之后。要给正在运行的这一轮补充条件，可以显式发出指导（steer），让 Agent 在下一次推理时读到它。

这个顺序也解释了同步与异步子 Agent 的差别。同步委派时，父 Turn 留在工具调用处等子 Agent 答复。异步委派时，Durable 登记一份 Job，创建这项委派的子 Thread 并受理首个子 Turn，然后把 Job ID 交还父 Agent。此时子任务可能还在排队，父 Agent 已经可以答复用户、结束本轮。子 Agent 的角色可以重复使用，每次新派工都有自己的 Job。给同一份工作追加一步，则可以沿用原 Job 和子 Thread，再开一个子 Turn。

![同步委派时新用户 Turn 排队。异步 Job 受理后，Router 可在修复期间开始新 Turn 并指导同一个 Worker。](/v2.1.0-beta2/assets/imgs/v2/blogs/agentscope-durable-super-agent/03.png)

*图 3：同步调用时，子任务返回后，父 Turn 才能从委派处继续。异步调用先返回受理回执，下一条用户消息便有机会在子任务运行期间得到处理。*

这些身份由持久后端保存。执行实例领取就绪的 Turn，在执行边界提交检查点。进程退出后，等原租约到期，能加载对应 Agent 定义版本的实例可以领取同一个 Turn，从最近一次已提交的进度继续。对于已经发到外部系统、却来不及记下回执的写操作，接班者还要凭业务标识核实外部结果。

### 2. 主 Thread 上的 Router 如何与 Worker 配合

把这套机制用在 Super-agent 上，先定下来的是谁对业务方负责。让 Router 使用主 Thread，记住用户的目标、已派的任务和仍欠缺的证据。开发者用 `SubagentDeclaration.async` 声明各个 Worker 的职责，用 `.subagents(...)` 把它们挂在 Router 上，各角色分别配置模型、工具、权限和工作区。宿主只需注册一次 Router 根定义，再调用 `runtime.start()` 启动调度。一个 Worker 角色可以服务多张业务单据，每份 Job 在自己的子 Thread 中运行。Worker 被调度时默认收到这次派工的任务说明和适用的权限限制。需要父会话的信息时，也可以显式附上近期对话摘录。

Router 通过 `start_job` 派工。可以独立取证的 Worker 各拿一个 Job，谁先做完，谁的证据就先可用。团队问进度时，Router 用 `list_jobs` 找回已派任务，再用 `get_job` 读某项任务的状态或完整结果。遇到中途变更，`update_job` 可以指导活动子 Turn、在原来的子 Thread 排入续办，或中断当前轮并安排替代任务。业务方撤回委派时，用 `cancel_job` 显式停止对应的 Job。即使派工的父 Turn 已经结束或被取消，已受理的子任务仍有自己的生命周期。确实需要在本轮等待某个结果时，再用带时限的 `await_job`。

结果沿派工时记录的关系回到父 Thread。子 Turn 结束时，Durable 一起提交终态和待投递的完成通知。父收件箱按子 Turn ID 去重，保存成功后才确认投递。Router 会收到任务身份、状态和简短预览，详细日志可以留在子 Thread，按需取回。

![子任务完成通知先持久写入父 Thread。执行中的父 Turn 在下次推理读取，空闲时可启动后台 Turn，等待审批时保留通知。](/v2.1.0-beta2/assets/imgs/v2/blogs/agentscope-durable-super-agent/04.png)

*图 4：通知先持久化。父 Thread 当前的状态决定了哪一轮能用上这份结果。*

Router 正忙时，当前 Turn 可在下一次推理前读到通知。Router 已经答复用户、队列也空了，如果 Job 请求了完成唤醒且宿主允许，Durable 会在原主 Thread 上受理一个后台 Turn。队列里已有用户请求时，用户 Turn 优先。父 Turn 正等人工审批时，结果先保留，原审批仍由有权的人回应。两轮之间可以没有任何模型调用。宿主继续接收用户输入和任务通知，有了需要 Router 判断的新情况，才再次运行它。

谁能接手下一轮，取决于运行时把状态放在哪里。Standalone Harness 可以用 `agent_spawn(timeout_seconds=0)` 在进程内启动后台子任务。宿主接好消息总线（`MessageBus`）和唤醒调度器（`WakeupDispatcher`）后，任务可请求通过 Gateway 唤醒本机的父会话。`DistributedStore` 支持装配共享状态、任务仓库和消息组件。本地执行句柄仍随进程退出而失效。远端已受理的任务可以独立继续，父端还需要保存任务 ID 才能再查。需要在多台机器间自动接手时，由 Durable 保存执行和投递进度，副本共享持久后端，加载任务绑定的定义版本，并能访问执行所需的工作区和产物。

![节点 A 提交修复结果后，Durable 从子 Thread 发件箱投递到父 Thread 收件箱，唤醒节点 B 上的 Router。A 或 B 中途退出，兼容副本可从检查点接管原 Turn。](/v2.1.0-beta2/assets/imgs/v2/blogs/agentscope-durable-super-agent/05.png)

*图 5：节点 A 写下 Worker 结果后即可退出。待投递的通知可以补发，节点 B 可以领取被唤醒的父 Turn。*

图中采用 Brain 与 Hands 分开部署的方式。Brain 副本按 Turn 领取工作，运行 Router 或 Worker 的模型推理，推进执行状态。耗时的工具操作可以交给 Hands，例如在沙箱中修改代码、运行测试，再把输出交还 Brain。节点 A 收到 Hands 的结果并提交子 Turn 时，最初运行 Router 的机器可以已经下线。只要子结果已提交，其他副本就能继续投递。如果后台 Turn 已经开始执行，接管者则从这个父 Turn 的检查点继续。生产部署可以由 Brain 从 PostgreSQL 发现就绪工作，也可以用 RocketMQ 通知 Brain 领取。若 Worker 由另一团队独立部署，应用还可以把同一个 Worker 名称绑定到远端 Agent，父端凭持久记录中的远端任务身份取回结果。

### 3. 把订单导出异常工单 CS-0317 接进来

CS-0317 里，客服要给商户两次答复。确认第 1,001 笔订单仍在，就可以先解释为什么导出的文件少了一行。要请商户重新导出，还得等修复通过财务的对账检查并正式上线。接入时，用工单号标识同一个 Session，让这些相隔几轮、甚至跨过一次服务重启的消息都回到同一个 Router。

先声明 Router 可以把活交给谁。复现 Worker 的工厂每次都创建一个新的 `HarnessAgent.Builder`，使用应用传入的模型和查验导出的工具集。其余四个工厂 `orderSupport`、`compatibility`、`fix` 和 `review` 也是同类型，分别配置各自的提示词、工具和权限。每个服务实例用同一版本的 Router 定义启动，连接共享持久后端 `backend`，四个 Worker 随根定义一起注册。

```java
Supplier<HarnessAgent.Builder> reproduce = () -> HarnessAgent.builder()
        .name("reproduce").model(model).toolkit(exportTools.get());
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

一张工单可以接收多次输入。客服建单时创建 Session，`submit` 默认把消息交给主 Thread，返回可跟踪的 `DurableTurn`。稍后财务从项目群补充要求，接入服务按工单号找回同一个 Session。两个事件各有稳定的请求 ID，同一事件重投时可以取回原 Turn。

```java
var key = new SessionKey("customer-service", "CS-0317");
DurableSession ticket = runtime.createSession(key, "orders-router");
// requestId 由应用指定（1～256 个字符），可直接用来源系统的事件 ID。
// 冒号分段只是本例的写法。同一 Thread 内，新事件用新 ID，重试沿用原 ID 和原内容。
DurableTurn opened = ticket.submit("support:CS-0317:opened",
        "后台有 1,001 笔订单，导出表只有 1,000 笔。少的那笔还在吗？");
// 稍后，项目群收到财务消息
runtime.getSession(key).submit("finance:msg-1755",
        "月结按列号取值，请保留原来的列名和顺序。");
```

建单这一轮，Router 用 `start_job` 分别派出复现和兼容性调查。复现 Worker 查出导出只读了第一页，结果回到主 Thread，客服就能先告诉商户“订单还在”。两份证据齐了，Router 把漏行原因和财务旧样表一起交给修复 Worker。财务的群消息到达时，第一版修复已经送测。Router 用 `update_job` 把新要求交给原来的修复 Job。子 Turn 仍在执行时用 `STEER` 指导它，已经结束就用 `ENQUEUE` 在同一子 Thread 续办。这样第二版会同时验证订单数、列名和顺序。

外部测试通过后，谁来唤醒 Router？Worker 的完成通知由 Durable 投递。研发 CI 的通知由工单接入服务接收。修复 Worker 交回第二版提交后，接入服务把提交标识和回归检查名写进 CS-0317 的持久等待记录，Router 就可以结束本轮。接入服务先验签，再按仓库和变更单找到对应工单。期望的提交和检查名来自工单，实际值和通过状态来自 CI。

```java
if (passed && expectedCommit.equals(commit) && expectedCheck.equals(checkName)) {
    runtime.getSession(key).submit("ci:" + checkRunId,
            "提交 " + commit + " 已通过订单导出回归，请评审这一版。");
}
```

第一版即使通过，也不会产生评审 Turn。服务重启后，接班的应用实例从共享存储读回这条等待记录。如果通知迟到，接入服务按记录向 CI 复查，仍用同一个检查运行 ID 提交结果。第二版通过后，Router 才派评审 Worker 对着该提交重跑导出。接入应用把“1,001 笔齐全、表头与旧表一致、等待维护者批准”写回客服系统。修复上线后由客服通知商户，商户重新导出并确认对账成功，工单才办结。

仓库里的离线示例可以用两个 JVM 体验这次交接。第一个进程派出两个调查 Job、接收财务补充后退出。第二个进程从同一个 SQLite 后端恢复，Worker 的完成通知唤醒 Router，评审 Worker 核对候选 SQL 的摘要并实际导出 1,001 行。示例运行到“候选修复已验证，等待批准”。在生产系统中，上面的 CI 回调、发布通知和客服工单写回由接入应用提供。

周一换班，下一位客服打开 CS-0317，仍然能回答商户最初的两个问题——订单有没有丢，现在能不能重新导出。四个 Worker 各自结束了自己的任务，Super-agent 在同一张工单里把答复跟到了最后。

## 04 总结

AgentScope 通过异步子 Agent（Subagent）支持 Super-agent 的分工。开发者为 Router 声明可以委派的 Worker，给每个角色配好工具和权限。Router 在主会话里跟进业务目标，Worker 在各自的 Thread 中执行，完成后把结果送回主会话。CS-0317 里，复现结果一回来，客服就能先回答“订单还在”。之后财务补充验收条件，Router 也能交给原来的修复 Worker 续办。

当 Router 和 Worker 分布在多台机器上，Durable 把任务状态、执行检查点和待投递的结果通知保存在共享后端。一个节点退出后，加载了对应 Agent 定义版本的其他实例可以在租约到期后接手，从最近一次已提交的检查点继续。已经提交的子任务结果也可以补投，在主会话空闲且允许唤醒时触发下一轮。想进一步了解 Agent 在分布式部署和故障恢复中如何稳定运行，可以从下面三篇官网博客读起。

欢迎使用 AgentScope 2.1.0-beta2，从一项需要跨会话跟进的业务开始，搭建自己的 Super-agent。

相关链接：

- [1] [《AgentScope Durable：让企业 Agent 持续、可靠地运行》](/v2.1.0-beta2/zh/blogs/agentscope-durable)
- [2] [《Durable Agent 详解：如何让 Agent 在云端长期稳定运行》](/v2.1.0-beta2/zh/blogs/durable-agent-deep-dive)
- [3] [《从 Personal Agent 到企业智能体：AgentScope 的 Agent as a Service 架构》](/v2.1.0-beta2/zh/blogs/agent-as-a-service-architecture)
- [4] [AgentScope Java 官网](/v2.1.0-beta2/en/intro) · [GitHub 仓库](https://github.com/agentscope-ai/agentscope-java)
- [5] [运行 Super Agent 示例](https://github.com/agentscope-ai/agentscope-java/blob/v2.1.0-beta2/agentscope-examples/super-agent/README.md)
- [6] [Durable 部署架构的三种拓扑](/v2.1.0-beta2/zh/docs/durable/deployment)
