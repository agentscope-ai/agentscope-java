---
title: Capability Grant
description: Supply per-request tool and skill grants from your server or resolve them when the agent starts a call.
zh_link: /dev/zh/docs/building-blocks/capability-grant
---

## Overview

An order-support agent has two registered tools, `lookup_order` and `issue_refund`. Support staff can look up orders, while supervisors can also issue refunds. Both roles use the same agent configuration. A **Capability Grant** ensures that a staff member's model sees only the lookup tool and that the tool executor rejects an attempt to call the refund tool by name.

`CapabilitySurface` is the immutable grant list for one invocation. It can grant skills, tool groups, or individual tools. Your application determines the grants from the authenticated caller's identity. The agent uses them when preparing tool schemas and skill catalogs and when activating or executing capabilities. The order service still checks which orders the caller may access.

> **Deployment boundary**: the file-system boundary of the grant layer is the sandbox projection — a restricted user's reach ends at what the current call projects into their sandbox. Local-with-shell deployments (no sandbox) have no such boundary: the shared host `.skills-cache` residue and workspace files remain directly readable by any caller holding shell or file-read tools. Serve restricted users from a sandboxed deployment.

| Order-support requirement | What to configure |
| --- | --- |
| Staff can look up orders. Supervisors can also refund, with no extra confirmation. | Grant only. Supply a surface or configure `capabilityResolver`. |
| Everyone can use both tools, but each refund needs confirmation. | Permission only. Configure `permissionContext` with a refund rule. |
| Only supervisors can refund, and each refund needs confirmation. | Use the role-based grant and the refund rule together. |

## Quick start

Choose the entry point that already has access to the caller's permissions. The examples use the same order tools and the types `CapabilitySurface`, `CapabilityResolver`, and `RuntimeContext` from `io.agentscope.core.agent`.

### Pass a surface from the request handler

Use this path when your server has already authenticated the user and loaded their permissions. In this handler, `userId` and `grantedToolNames` come from that trusted server-side result. For a staff member the set is `Set.of("lookup_order")`; for a supervisor it is `Set.of("lookup_order", "issue_refund")`. The first two constructor arguments are empty because this example grants tools individually.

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

Configure `supportBuilder` with the model and toolkit and leave its resolver unset. Create a fresh context for each request so each caller gets their own surface.

### Configure grants and refund approval together

This configuration uses a `CapabilityResolver` to look up the authenticated user's role in your application's `supportRoles` service. The two `ToolBase` instances, `lookupOrder` and `issueRefund`, expose the names `lookup_order` and `issue_refund`. Configure the builder at startup.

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

For each request, pass the authenticated user and session.

```java
RuntimeContext ctx = RuntimeContext.builder().userId(userId).sessionId(sessionId).build();
return Mono.using(supportBuilder::build, agent -> agent.call(question, ctx), ReActAgent::close);
```

Both roles can look up an order immediately. A staff member's refund call is rejected before approval. A supervisor's refund pauses for confirmation before the tool executes. See [how to handle the confirmation](/dev/en/docs/building-blocks/permission-system#interaction-flow).

`HarnessAgent.builder()` also accepts a resolver. If a surface is already present in the request, a configured resolver replaces it. Returning `null` means `ALLOW_ALL`. Return `CapabilitySurface.DENY_ALL` to grant no business capabilities. An agent or subagent without a resolver uses the incoming surface, or skips trimming when there is none.

## How grants, middleware, and permissions work together

Agent middleware can record tool attempts or customize reasoning. Grant determines which tools are available to the caller, and Permission evaluates a particular call to an available tool.

Server-side request middleware can supply the surface in the first example. Agent middleware runs later. Harness reads the surface **before acquiring the sandbox and staging skill files**, so preparing a surface in an agent's `onAgent` hook is too late for those steps. The prompt, skill loader, and tool executor all use the grants established at entry. See [Middleware](/dev/en/docs/building-blocks/middleware) and [Permission System](/dev/en/docs/building-blocks/permission-system).

`SkillFilter` and its runtime overrides select from the agent's configured skills. The grant further restricts that selection. Session activation controls which granted groups are currently enabled. Caller-provided external tools in `ToolRequestConfig` are executed by the client and remain under its control.

The surface lives in the request context and is never persisted as user authorization. Changes in your authorization service take effect when a later call obtains fresh grants. If you cache resolver results, choose an expiry that matches your revocation requirements. A grant may name capabilities the agent does not register; those names have no effect.

## The three surface shapes (read this)

A `CapabilitySurface` has exactly three shapes with clear meanings:

| Shape | Meaning |
|-------|---------|
| All three dimensions **`null`** (nothing set) | **No trimming at all** — everything is allowed (`ALLOW_ALL`) |
| All three dimensions **`Set.of()`** (explicitly empty) | **Deny everything** except system capabilities (`DENY_ALL`) |
| Any 1–3 dimensions set | The surface is a **complete grant enumeration**: a tool passes if it matches **any set dimension** (per-name / its groups / a granted skill's tool group); unset (`null`) dimensions grant nothing |

```java
// Only tools in the "reporting" group; unset dimensions grant nothing extra
new CapabilitySurface(null, Set.of("reporting"), null);

// No trimming at all — the only unconditionally open shape
new CapabilitySurface(null, null, null);

// Deny everything except system capabilities
new CapabilitySurface(Set.of(), Set.of(), Set.of());
```

`null` (not set) and `Set.of()` (explicitly empty) are two different things: the latter declares "zero grants via this dimension", the former "not participating". Once the surface is not all-`null`, the two have the same grant outcome (nothing passes via that dimension); the accessors (`allowedSkills()` etc.) still preserve the distinction.

## Grant decision rules

Whitelists only — matching **any set dimension** grants:

- Granting a **skill** implicitly grants its manual, scripts and associated tools (the skill tool group, convention-named `skillId + "_skill_tools"`), **and automatically enables custom tool groups bound to it via `activateOnSkill`** (the call entry merges bound groups into the grant set);
- Granting a **ToolGroup** implicitly grants every tool in it;
- Granting a **tool** by name grants exactly that tool (grouping is ignored, and it does not amplify to sibling tools in the same group).

**Grant skills by name, not by skillId.** The name is the business identity and the industry-standard unique locator: one entry covers every copy of that name in the catalog (catalogs use the standard merge semantics — same name keeps the higher-priority repository's copy), and — by design — **every version of that name**: a version pinned by the skill version policy, a historical version still resident in the mirror cache, and the current latest are all covered by the same entry, because version references never participate in grant matching (per-version authorization is a future requirement, not a current behavior). The skillId (`name + "_" + source`) remains the framework-internal registration and addressing key: loading takes a skillId, and because the standard naming rule forbids underscores in names, the first underscore in a skillId is always the separator — the split is unambiguous.

Only whitelists are provided; there is no deny (reverse-ban) capability. Default is deny — anything not reachable from the enumeration does not exist.

## System capability markers (`system`)

Which capabilities skip trimming? **Basic core capabilities that keep the agent running** (the framework meta tools are exactly this). The marker is not a control axis for business-shaped capability trimming — do not use it as a business capability switch.

The framework's own meta tools (`reset_equipped_tools`, `load_skill_through_path`) are marked system and stay usable under any surface (including DENY_ALL). Assemblers may also mark their own tools/groups/skills `system = true` (`@Tool(system = true)` or the corresponding builder) — an explicit declaration that the capability is exempt from trimming; registration logs an INFO trace for auditability.

**The marker applies only to the object it marks — it does not propagate**:

- a tool's `system` exempts that tool's visibility and execution;
- a group's `system` exempts only the group's own enumeration and activation — member tools stay governed by the grant surface (mark each member `system` if it needs the exemption);
- a skill's `system` exempts its prompt visibility and loading.

> **Trust boundary**: the `system` marker is open to and trusted from the assembler (the agent developer). The threat model is "end user vs. the agent's capability surface", not defense against the assembler.

## Fail-closed behavior

Principle: **when the authorization infrastructure fails, fail the call — never open up.**

- A throwing resolver **aborts the call**: the exception propagates to the caller and ERROR is logged — an authorization-infrastructure failure is not "no grants". Catch inside your resolver and return `DENY_ALL` if graceful degradation is wanted.
- Direct execution: paths that execute tools directly without going through an agent `call()` entry (e.g. `Toolkit.callTool` / `callTools`) bypass grant resolution — a missing surface means no trimming; invoking `DynamicSkillMiddleware` directly behaves the same (no surface on the rc = trusted assembler code, skills stay visible). Place a surface on the `RuntimeContext` (`rc.put(CapabilitySurface.class, surface)`) to have grants applied.

## Static skillBox path limitation

`skillBox(...)` is deprecated since 2.0.0 (retiring with the hook system); **do not use it in new code** — register skills with `skillRepositories(...)` (the default dynamic path) instead.

Authorization compatibility: `skillBox(...)` **combines** with a capability resolver. The static prompt is trimmed to the current grant surface right before injection — the SkillHook reads the surface from the call's runtime context and filters through the same rendering pipeline. When authorization is not engaged (or the surface is ALLOW_ALL) the prompt stays byte-identical to previous versions; when no skill is granted the whole block is omitted; sub-agents inheriting a parent surface are covered the same way.

One combination is still rejected: `skillRepositories(...)` + `dynamicSkillsEnabled(false)` + resolver — that shape renders no per-call skill prompt at all, so the configuration would be a silently ineffective authorization; `build()` fails with an `IllegalStateException` (an authorization setting must never silently degrade to an untrimmed agent).

## Sandboxed skills and persistence

Harness projects only the granted skills' `.skills-cache` directories into the sandbox. If the next request has a narrower grant, Harness also withdraws previously projected files from a reused or restored workspace. The backing cache can retain files until its cleanup grace period expires.

Persistence and downgrade: authorization state (the surface, the managed marker, revoke scopes) is never persisted; the revocation manifest (`projectedWorkspacePaths`) is written only once authorization is engaged — deployments that never enable it keep a persisted JSON shape identical to older versions and can roll back safely. A grant-enabled deployment rolled back to an older version loses the unrecognized field: the old code discards the resumed sandbox state and recreates the workspace (WARN, calls unaffected). Multi-instance deployments should configure a real execution guard (`DistributedStore`) — under the default Noop guard, concurrent calls on one scope resolve projection state last-write-wins.
