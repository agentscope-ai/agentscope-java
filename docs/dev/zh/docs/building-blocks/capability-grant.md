---
title: Capability Grant (能力裁剪)
description: 在请求入口传入用户获准使用的工具和技能，或由 Agent 在调用开始时查询授权。
en_link: /dev/en/docs/building-blocks/capability-grant
---

## 概述

一个订单客服 Agent 注册了两个工具：查单工具 `lookup_order` 和退款工具 `issue_refund`。客服只能查单，主管还可以退款，两类用户共用同一套 Agent 配置。**Capability Grant（能力授权）**让客服的模型只看到查单工具。即使模型按名字发起退款调用，工具执行器也会拒绝执行。

`CapabilitySurface` 是一次调用的授权清单，创建后不可变，可以按技能、工具组或单个工具授权。应用根据已认证的用户身份确定清单，Agent 在生成工具描述、准备技能目录、激活能力和执行工具时使用它。至于用户能查哪一笔订单，仍由订单服务校验。

> **部署边界**：grant 层的文件系统边界是沙箱投影——受限用户的可及范围止于本次调用投影进其沙盒的内容。Local-with-shell（无沙箱）形态没有这道边界：宿主共享的 `.skills-cache` 残留与 workspace 文件，对任何持有 shell/文件读取工具的调用方仍然直接可读。受限用户请使用带沙箱的部署形态。

| 订单客服的需求 | 需要的配置 |
| --- | --- |
| 客服能查单，主管还可退款，退款无需额外确认。 | 只配 Grant，传入授权清单或配置 `capabilityResolver`。 |
| 所有人都能查单和退款，但每笔退款执行前都要确认。 | 只配 Permission，在 `permissionContext` 中设置退款确认规则。 |
| 只有主管能退款，而且每笔退款执行前都要确认。 | 同时配置角色授权和退款确认规则。 |

## 快速接入

授权信息在哪里取得，就从哪里提供清单。下面两种方式使用同一组订单工具。示例中的 `CapabilitySurface`、`CapabilityResolver` 和 `RuntimeContext` 均来自 `io.agentscope.core.agent` 包。

### 在请求入口传入 CapabilitySurface

如果服务端在处理请求时已经完成身份认证并取得权限，可以直接传入授权清单。下面的 `userId` 和 `grantedToolNames` 都取自服务端的鉴权结果。普通客服的工具集合是 `Set.of("lookup_order")`，主管的是 `Set.of("lookup_order", "issue_refund")`。示例按工具名授权，因此构造函数前两个参数（技能和工具组）均为空集合。

```java
Mono<Msg> answer(ReActAgent.Builder supportBuilder, String userId, String sessionId,
                 Set<String> grantedToolNames, String question) {
    CapabilitySurface surface = new CapabilitySurface(Set.of(), Set.of(), grantedToolNames);
    RuntimeContext ctx = RuntimeContext.builder()
            .userId(userId)
            .sessionId(sessionId)
            .put(CapabilitySurface.class, surface)
            .build();

    return Mono.using(supportBuilder::build, agent -> agent.call(question, ctx), ReActAgent::close);
}
```

为 `supportBuilder` 配好模型和工具集，保持 resolver 未设置。每个请求创建独立的上下文，这样不同用户的授权清单各自生效。

### 同时配置角色授权与退款确认

通过 `CapabilityResolver` 在每次调用时查询已认证用户的角色。示例中的 `supportRoles` 是应用的角色服务，`lookupOrder` 和 `issueRefund` 是两个 `ToolBase` 工具实例，注册名分别为 `lookup_order` 和 `issue_refund`。在应用启动时配置一次 builder 即可。

```java
CapabilityResolver grants = (ctx, agent) -> {
    Set<String> tools = switch (supportRoles.roleOf(ctx.getUserId())) {
        case STAFF -> Set.of("lookup_order");
        case SUPERVISOR -> Set.of("lookup_order", "issue_refund");
        default -> Set.of();
    };
    return new CapabilitySurface(Set.of(), Set.of(), tools);
};

var lookup = new PermissionRule("lookup_order", null, PermissionBehavior.ALLOW, "order-support");
var refund = new PermissionRule("issue_refund", null, PermissionBehavior.ASK, "order-support");
var approvals = PermissionContextState.builder()
        .addAllowRule(lookup.toolName(), lookup)
        .addAskRule(refund.toolName(), refund)
        .build();

Toolkit toolkit = new Toolkit();
toolkit.registerAgentTool(lookupOrder);
toolkit.registerAgentTool(issueRefund);
ReActAgent.Builder supportBuilder = ReActAgent.builder()
        .name("order-support").agentId("order-support")
        .model(model).toolkit(toolkit)
        .capabilityResolver(grants)
        .permissionContext(approvals);
```

处理请求时传入已认证的用户和会话。

```java
RuntimeContext ctx = RuntimeContext.builder().userId(userId).sessionId(sessionId).build();
return Mono.using(supportBuilder::build, agent -> agent.call(question, ctx), ReActAgent::close);
```

客服和主管都可以直接查单。客服尝试退款时，调用在审批前就会被拒绝。主管发起退款时，Agent 会在工具执行前暂停，等待确认。参见[如何处理确认请求](/dev/zh/docs/building-blocks/permission-system#交互流程)。

`HarnessAgent.builder()` 同样支持 resolver。若请求中已有清单，已配置的 resolver 会替换它。返回 `null` 表示 `ALLOW_ALL`，明确不授予业务能力时请返回 `CapabilitySurface.DENY_ALL`。未配置 resolver 的 Agent 或子 Agent 沿用传入的清单，两处都没有清单时不做裁剪。

## 与 Middleware、Permission 的分工

Agent Middleware 可用于记录工具调用或调整推理过程。Grant 决定调用者可以使用哪些工具，Permission 决定一次具体的工具调用能否执行。

第一种接入方式可以由服务端的请求中间件提供清单。Agent Middleware 的执行时机更晚：Harness **先读取清单，再获取沙箱、准备技能文件**。等到 Agent 的 `onAgent` 钩子里才查询权限，就已经错过了这些步骤。之后生成提示词、加载技能和执行工具时，框架都会使用入口确定的授权。参见 [Middleware](/dev/zh/docs/building-blocks/middleware) 和 [Permission System](/dev/zh/docs/building-blocks/permission-system)。

`SkillFilter` 及其运行时覆盖决定当前配置展示哪些技能，grant 进一步限定用户能使用的部分。会话的激活状态决定已获授权的工具组当前是否启用。调用方通过 `ToolRequestConfig` 传入的外部工具由客户端执行，其权限由调用方控制。

授权清单随请求上下文传递，不作为用户权限持久化。后续调用取得新清单时，权限变更才会生效。如果缓存 resolver 的查询结果，应按业务允许的撤权延迟设置有效期。清单中即使包含 Agent 尚未注册的能力，也不会因此增加工具或技能。

## 三维语义（必读）

`CapabilitySurface` 只有三种形态，含义明确：

| 形态                                      | 语义                                                                                                                                     |
| ----------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------- |
| 三个维度**全部为 `null`**（全部未设置）   | **不做任何裁剪**，全部放行（`ALLOW_ALL`）                                                                                                |
| 三个维度**全部为 `Set.of()`**（明确为空） | **全部禁止**（system 能力除外，即 `DENY_ALL`）                                                                                           |
| 任意 1~3 个维度已设置                     | surface 即一份**完整授权清单**：工具只要命中**任一已设置维度**（逐名 / 所属组 / 技能派生组）即通过；未设置（`null`）的维度不产生任何授权 |

```java
// 仅授权 reporting 组内的工具；未设置的技能/工具维度不产生额外授权
new CapabilitySurface(null, Set.of("reporting"), null);

// 完全不裁剪（唯一无条件放行的形态）
new CapabilitySurface(null, null, null);

// 全部禁止（除 system 能力）
new CapabilitySurface(Set.of(), Set.of(), Set.of());
```

`null`（未设置）与 `Set.of()`（明确为空）是两回事：前者是「未参与」，后者是「显式声明该维度零授权」。surface 一旦不是三维全 `null`，两者在判定上效果一致（都不放行该维度）；访问器（`allowedSkills()` 等）仍保留这一区分。

## 授权判定规则

只看白名单，命中**任一已设置维度**即放行：

- 授权一个 **skill** 即隐含授权其手册、脚本与关联工具（技能组，约定组名 `skillId + "_skill_tools"`），**并自动放行经 `activateOnSkill` 绑定到该 skill 的自定义工具组**（call 入口把绑定组并入授权面）；
- 授权一个 **ToolGroup** 即隐含授权组内全部工具；
- 逐名授权一个**工具**即授权该工具本身（不问分组，也不放大到组内其他工具）。

**技能用名字授权，不用 skillId。** 名字是业务身份、行业标准唯一定位：一份名单条目覆盖该名字在目录中的全部副本（目录按标准语义合并，同名只保留高优先仓库那份），并且**有意覆盖该名字的所有版本**——技能版本策略 PIN 住的旧版本、镜像缓存中仍驻留的历史版本、当前最新版本，均由同一条目覆盖：版本引用不参与授权匹配（按版本授权是未来需求，不是当前行为）。skillId（`name + "_" + source`）仍是框架内部的注册与寻址键：加载入参用 skillId；标准命名规则禁止名字含下划线，因此 skillId 的第一个下划线必是分隔符、拆分无歧义。

只提供白名单，不提供 deny（反向禁用）；默认拒绝——不在授权清单内的能力即「不存在」。

## 系统能力标记（`system`）

哪些能力不参与裁剪？**保证 agent 正常运行的基本核心能力**（框架元工具即属此类）。该标记不是业务形态的裁剪控制手段，不要拿它充当业务能力的开关。

框架自身的元工具（`reset_equipped_tools`、`load_skill_through_path`）标记为 system，在任何授权面下（包括 DENY_ALL）保持可用。装配方也可将自己的工具/组/skill 标记 `system = true`（`@Tool(system = true)` 或对应 Builder）——等同于装配方显式声明该能力免裁剪，注册时会输出 INFO 留痕。

**标记只作用于被标记的对象，不传染**：

- 工具 `system`：豁免该工具自身的可见与执行；
- 组 `system`：仅豁免该组自身的枚举与激活，组内成员工具仍受授权面控制（成员需要豁免时逐一标记）；
- 技能 `system`：豁免其提示词可见与加载。

> **信任边界**：`system` 标记对装配方（agent 开发者）开放且可信。该授权层的威胁模型是「终端用户 vs agent 能力面」，不设防装配方自身。

## fail-closed 行为

原则：**授权体系出问题时，宁可中止，不可放开。**

- resolver 抛异常 → **中止本次调用**：异常传播给调用方并记录 ERROR（授权体系故障 ≠「无授权」）；需要降级继续服务，请在 resolver 内部捕获并返回 `DENY_ALL`。
- 直连执行 → `Toolkit.callTool` / `callTools` 等不经 agent `call()` 入口的路径不经过授权解析，无 surface 即视为不裁剪；直连调用 `DynamicSkillMiddleware` 同理（rc 无 surface = 可信装配代码，技能照常可见）。需要按权限裁剪时，在 `RuntimeContext` 中显式放入即可（`rc.put(CapabilitySurface.class, surface)`）。

## 静态 skillBox 路径限制

`skillBox(...)` 已随 hook 系统于 2.0.0 标记为过时，**新代码不要使用**——skill 接入一律使用 `skillRepositories(...)` 动态路径（默认）。

授权兼容：`skillBox(...)` 与 capability resolver **可以组合**。静态提示词在注入前按当次授权面裁剪——SkillHook 从调用上下文读取授权面，经同一渲染管线过滤；未启用授权（或授权面为 ALLOW_ALL）时提示词与历史版本逐字节一致，零技能获授时整块不注入；子代理继承父级授权面时同样生效。

仍被拒绝的组合只有一种：`skillRepositories(...)` + `dynamicSkillsEnabled(false)` + resolver——该形态没有任何 per-call 技能提示词可供裁剪，配置等于无效授权，`build()` 直接抛 `IllegalStateException`（授权配置绝不允许静默退化为不裁剪的 agent）。

## 沙箱中的技能文件与持久化

Harness 只把当前获准使用的技能的 `.skills-cache` 子目录投影到沙箱。下一次请求的授权缩小时，即使复用工作区或从快照恢复，Harness 也会撤回先前投影的相应文件。底层缓存文件可以保留到清理宽限期结束。

持久化与降级：授权状态（surface、托管标记、撤销范围）从不写入持久化状态；撤销清单（`projectedWorkspacePaths`）仅在启用授权后写入——未启用的部署持久化 JSON 与旧版逐字段一致，可安全回滚。已启用授权的部署回滚到旧版时，旧版无法识别该字段，会放弃恢复的沙箱状态并重建工作区（WARN 提示，不影响调用）。多实例部署请配置真实的执行互斥（`DistributedStore`）——默认的 Noop 互斥下，同作用域并发调用的投影状态为最后写入者胜出。
