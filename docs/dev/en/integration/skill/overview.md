---
title: Overview
zh_link: /dev/zh/integration/skill/overview
---

An `AgentSkill` is AgentScope's Markdown + resource-file format for describing a reusable "skill" (see [Harness · Skill](/dev/en/docs/harness/skill)). The `AgentSkillRepository` interface loads skills from external storage and hands them to the `Toolkit` / `ReActAgent`.

The `agentscope-extensions-*` repository ships the following ready-to-use implementations:

| Extension | Backend | Best for |
| --- | --- | --- |
| [Git Repository](/dev/en/integration/skill/git-repository) | Remote Git repo | Git-based versioning and review |
| [MySQL Repository](/dev/en/integration/skill/mysql-repository) | MySQL database | Online editing via admin console / business systems |
| [PostgreSQL Repository](/dev/en/integration/skill/postgresql-repository) | PostgreSQL database | Existing PostgreSQL infra, online editing |

> Nacos also provides an `AgentSkillRepository` implementation: see [Nacos](/dev/en/integration/infrastructure/nacos).

## Public Registry Discovery (ClawHub)

To browse, search, and download community skills from the public ClawHub catalog (`https://clawhub.ai`), add `agentscope-extensions-hub` and use `ClawSkillHub` together with `SkillArchiveInstaller`:

```java
ClawSkillHub hub = ClawSkillHub.builder()
    .apiToken(System.getenv("CLAWHUB_API_TOKEN")) // optional Bearer clh_... token
    .build();

SkillHub.Page page = hub.listSkills("git", null, 20).block();
SkillArchiveInstaller installer = new SkillArchiveInstaller();
Path skillsDir = Paths.get("workspace-skills");

hub.download("alice/git-helper")
    .flatMap(archive -> installer.installToDirectory(archive, skillsDir, true))
    .block();

AgentSkillRepository repo = new FileSystemSkillRepository(skillsDir, false, "clawhub");
```

`listSkills` supports cursor pagination (`cursor` when `q` is omitted) and relevance search (`q`). `download` streams ZIP archives in 64 KiB chunks with automatic `Retry-After` rate-limit backoff, and `SkillArchiveInstaller` unpacks them into a `FileSystemSkillRepository` directory (ready for Harness `MarketplaceStager`) or directly into any writable `AgentSkillRepository`.

## Wiring

```java
AgentSkillRepository repo = ...;        // any implementation
List<AgentSkill> skills = repo.getAllSkills();

Toolkit toolkit = new Toolkit();
skills.forEach(toolkit::registerSkill);

ReActAgent agent = ReActAgent.builder()
    .name("Assistant")
    .model(model)
    .toolkit(toolkit)
    .build();
```

## Choosing one

- **Want Git PR flow, reviewable text** → Git
- **Want admin console / live config edits** → MySQL, PostgreSQL, or Nacos
- **Mix multiple sources** → implement `AgentSkillRepository`, or register multiple repos to the same toolkit

## Scope isolation

Skill names are human-chosen (`code-review`, `git-helper`), so the same name from different teams or scopes is normal. The `AgentSkillRepository` contract requires **one scope per repository instance**: the same name coexists across scopes, and reads, overwrites (including `force`), and deletes stay inside the instance's bound scope; a scope the instance cannot address is rejected explicitly, never silently redirected.

Each source expresses the scope with its backend's native dimension, bound at construction:

| Source | Isolation dimension | Usage |
| --- | --- | --- |
| FileSystem | `baseDir` directory | one directory and one repository instance per scope |
| Classpath | `resourcePath` prefix | same |
| Workspace (Harness) | `RuntimeContext` user | `workspace/<userId>/skills/` isolates per user |
| Git | repository / branch / `skillsRoot` | one repository, branch, or in-repo subdirectory per scope |
| Nacos | the native `namespaceId` | one namespace bound at construction |
| JDBC | the `namespace` column | bound at construction, see [JDBC](/dev/en/integration/distributed/jdbc#scope-isolation-namespaces) |

An application needing several scopes registers one repository per scope and composes them — `HarnessAgent.builder().skillRepository(a).skillRepository(b)`, later registrations winning — rather than querying one repository across scopes.

Custom implementations follow the same rules: pick your backend's native dimension, bind it at construction, keep every operation inside the bound scope, and reject unreachable scopes explicitly.

## Instance reuse

When several agents point at the same skill source (the same baseDir, Nacos namespaceId, Git repository, …), construct one repository instance and share it instead of building one per agent. A repository addresses its scope through its constructor arguments and is safe to share; the cost of needless instances varies by source — every Nacos repository instance opens its own client connection to the server, and a Git repository without a local path clones its own copy. In Spring, declare the repository as a singleton bean and inject it. Different scopes, correspondingly, get one instance each (see above).
