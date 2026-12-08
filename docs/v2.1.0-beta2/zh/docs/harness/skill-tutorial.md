---
title: 教程：第一个技能
description: 写一个带参考文件和脚本的 SKILL.md，看 Agent 怎样发现并加载它，以及两个技能同名时会发生什么。
en_link: /v2.1.0-beta2/en/docs/harness/skill-tutorial
---

技能是一个存放指令的目录，Agent 在任务需要时才去读它。本教程从一个空目录开始写一个技能，用来生成发布说明，然后运行 Agent 四次，看清三件事：技能是怎样被找到的，模型在什么时候读了它的哪一部分，以及用户自己的技能怎样替换一个同名的共享技能。

| 运行 | 谁问了什么 | 说明什么 |
| --- | --- | --- |
| 1 | `alice` 要一份发布说明 | Agent 依次加载 `SKILL.md`、运行脚本、读取参考文件 |
| 2 | `alice` 问了一个无关的问题 | 技能没有被加载 |
| 3 | `alice` 加了一个自己的同名技能后再问一次 | 她的技能替换了共享的那个 |
| 4 | `bob` 要一份发布说明 | Bob 拿到的仍然是共享技能 |

## 准备

使用[快速开始](/v2.1.0-beta2/zh/docs/quickstart)里的 Maven 工程和 `DASHSCOPE_API_KEY`。每次运行都会调用模型，由模型服务商计费。所有命令都在工程目录下执行。程序会写入该目录下的 `skills-workspace/`，以及 `~/.agentscope/state/release-assistant/`。

<Warning>
这个教程没有关闭 shell 工具，因为技能要运行一个脚本。这意味着 Agent 会以你的权限在你的机器上执行命令。运行自己刚写的脚本没有问题；使用别人提供的技能时，应当让 Agent 在[沙箱](/v2.1.0-beta2/zh/docs/harness/sandbox)里运行。
</Warning>

## 第 1 步：写技能

一个技能就是一个带 `SKILL.md` 的目录，参考文件和脚本是可选的。创建下面三个文件：

```text
skills-workspace/
└── skills/
    └── release-notes/
        ├── SKILL.md
        ├── references/
        │   └── style.md
        └── scripts/
            └── changes.sh
```

`skills-workspace/skills/release-notes/SKILL.md`：

```markdown
---
name: release-notes
description: Write release notes for a version. Use when the user asks for release notes, a changelog entry or a summary of what changed in a release.
---

# Release notes

1. Run `sh <files-root>/scripts/changes.sh <version>` to get the list of merged changes. Use the absolute files root of this skill in the command.
2. Read `references/style.md` with `load_skill_through_path` and follow it exactly.
3. Write the notes. Do not invent changes that the script did not list.
```

front matter 需要两个字段。`name` 是技能的标识，只能包含小写字母、数字和连字符，最长 64 个字符。`description` 是模型决定要不要使用这个技能之前唯一能看到的内容，所以要把它写成“什么时候该用我”的答案。缺少这两个字段之一，或者 front matter 之后没有正文的文件会被跳过，日志里有一条警告。

`skills-workspace/skills/release-notes/references/style.md`：

```markdown
# Release notes style

- Start with one line: `## <version>`.
- Group entries under `### Added`, `### Fixed` and `### Changed`. Leave out empty groups.
- One line per entry, past tense, ending with the change number in parentheses, for example `(#412)`.
- Finish with the line `Thanks to everyone who contributed.`
```

`skills-workspace/skills/release-notes/scripts/changes.sh`：

```bash
#!/bin/sh
# Prints the merged changes of a version. A real script would query git or the issue tracker.
echo "version: $1"
echo "#412 feat: export reports as CSV"
echo "#418 fix: amount column overflow in nightly export"
echo "#421 chore: raise amount column to NUMERIC(15,2)"
```

脚本打印的是一份固定的列表，这样教程不需要代码仓库。把技能拆成这三部分是有原因的：`SKILL.md` 保持简短，只说要做什么；格式规则到了那一步才读取；变更列表由程序给出，模型不需要猜。

## 第 2 步：程序

把下面的类保存为 `src/main/java/demo/SkillDemo.java`。里面没有任何和技能有关的配置。Agent 会在工作区的 `skills/` 目录下查找技能，这个目录必须在构建 Agent 时已经存在。

```java
package demo;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.message.UserMessage;
import io.agentscope.harness.agent.HarnessAgent;
import java.nio.file.Path;
import java.util.Arrays;

public class SkillDemo {

    // Usage: SkillDemo <userId> <sessionId> <message...>
    public static void main(String[] args) {
        String message = String.join(" ", Arrays.copyOfRange(args, 2, args.length));

        HarnessAgent.Builder builder = HarnessAgent.builder()
                .name("release-assistant")
                .agentId("release-assistant")
                .sysPrompt("You help the team prepare releases. Keep answers short.")
                .model("dashscope:qwen-plus")
                .workspace(Path.of("skills-workspace"));

        RuntimeContext ctx = RuntimeContext.builder()
                .userId(args[0])
                .sessionId(args[1])
                .build();

        try (HarnessAgent agent = builder.build()) {
            agent.streamEvents(new UserMessage(message), ctx)
                    .doOnNext(event -> {
                        if (event instanceof ToolCallStartEvent start) {
                            System.out.print("\n[tool] " + start.getToolCallName() + " ");
                        } else if (event instanceof ToolCallDeltaEvent delta) {
                            System.out.print(delta.getDelta());
                        } else if (event instanceof ToolCallEndEvent) {
                            System.out.println();
                        } else if (event instanceof TextBlockDeltaEvent text) {
                            System.out.print(text.getDelta());
                        }
                    })
                    .blockLast();
            System.out.println();
        }
    }
}
```

事件处理部分会打印每一次工具调用和它的参数。技能有没有被用到，看的就是这些输出。

## 运行 1：技能被找到、加载并执行

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.SkillDemo \
  -Dexec.args="alice s1 Write the release notes for 2.4.0."
```

下面是一次针对 `2.1.0-beta2`、使用 `qwen-plus` 的实际输出，去掉了模型在两次调用之间的说明文字：

```text
[tool] load_skill_through_path {"skillId": "release-notes_filesystem-skills-workspace_skills", "path": "SKILL.md"}
[tool] execute {"command": "sh /.../skills-workspace/.skills-cache/alice/filesystem-skills-workspace_skills/release-notes/scripts/changes.sh 2.4.0"}
[tool] load_skill_through_path {"skillId": "release-notes_filesystem-skills-workspace_skills", "path": "references/style.md"}
[tool] write_file {"path": "/.../skills-workspace/alice/release-notes-2.4.0.md", "content": "## 2.4.0\n### Added ..."}

## 2.4.0
### Added
- Export reports as CSV (#412)
### Fixed
- Fixed amount column overflow in nightly export (#418)
### Changed
- Raised amount column to NUMERIC(15,2) (#421)
Thanks to everyone who contributed.
```

这里发生了三件事，每一件都多加载了技能的一部分。

```mermaid
sequenceDiagram
    participant M as 模型
    participant H as Harness
    participant S as 技能目录
    Note over M,H: 每次请求：目录里只有名称和描述
    M->>H: load_skill_through_path(skillId, "SKILL.md")
    H->>S: 读取 SKILL.md
    H-->>M: 指令正文和 files root
    M->>H: execute("sh <files-root>/scripts/changes.sh 2.4.0")
    H-->>M: 三条变更
    M->>H: load_skill_through_path(skillId, "references/style.md")
    H-->>M: 格式规则
    M-->>H: 发布说明
```

1. **发现。** 模型看到问题之前，Harness 已经把可用技能的目录放进了请求：每个技能有名称、描述和一个技能 ID，不包含 `SKILL.md` 的正文。模型把“release notes”和描述对上了。
2. **加载。** 模型用技能 ID 调用 `load_skill_through_path`，拿到 `SKILL.md` 的正文，以及 files root，也就是可以运行这个技能里文件的目录。
3. **按指令执行。** 模型用 shell 工具运行了脚本，再用同一个加载工具读取 `references/style.md`。生成的说明符合格式文件的要求：标题、三个分组、变更编号和结尾那一行。这次运行里，模型还自己决定把说明保存成 Alice 目录下的一个文件。技能没有要求这样做，其他运行里可能不会出现。

技能 ID 由两部分组成：名称和技能的来源。`filesystem-skills-workspace_skills` 表示工作区 `skills-workspace` 的 `skills/` 目录。

脚本并不是在你创建的那个目录里运行的。Harness 把技能复制到了工作区里的 `.skills-cache/alice/...`，并把这个路径作为 files root 告诉模型。这次运行里技能要求模型使用绝对路径，执行成功。更早的一版技能写的是“在 files root 下运行 `sh scripts/changes.sh`”，模型把 files root 作为 `execute` 的工作目录传入，这次调用没有成功，随后模型改用绝对路径重试。在 `SKILL.md` 里直接写绝对路径的形式，可以省掉这一步。

## 运行 2：一个无关的问题

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.SkillDemo \
  -Dexec.args="alice s2 What is the capital of France?"
```

```text
Paris.
```

没有出现工具调用。这次请求里同样带着技能目录，但问题和描述对不上，所以技能的正文、格式文件和脚本都没有进入对话。工作区里可以放很多技能，每个技能的代价只是一个名称和一段描述。

## 运行 3：用户自己的同名技能

Alice 所在的团队用另一种方式发布说明。在她的用户目录下的 `skills/` 里，给她一个同名的技能：

`skills-workspace/alice/skills/release-notes/SKILL.md`：

```markdown
---
name: release-notes
description: Write release notes for a version. Use when the user asks for release notes, a changelog entry or a summary of what changed in a release.
---

# Release notes (Alice's team)

Do not run any script. Reply with exactly one line:

`Release <version>: notes are published by the release manager on Friday.`
```

换一个新会话运行，避免之前的对话影响回答：

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.SkillDemo \
  -Dexec.args="alice s3 Write the release notes for 2.4.0."
```

```text
[tool] load_skill_through_path {"skillId": "release-notes_workspace-namespaced", "path": "SKILL.md"}
Release 2.4.0: notes are published by the release manager on Friday.
```

技能 ID 变了，脚本和格式文件都没有被用到。`name` 相同的两个技能不会合并：来源更具体的那个完整地替换另一个，包括它的文件，日志里也不会有任何记录。优先级从低到高如下：

| 来源 | 怎样配置 | 谁能看到 |
| --- | --- | --- |
| 项目级目录 | `projectGlobalSkillsDir(path)` | 所有人 |
| 技能仓库 | `skillRepository(...)`，按添加顺序 | 所有人 |
| 工作区里的 `skills/` | 不需要配置，有这个目录就行 | 所有人 |
| 工作区里的 `<userId>/skills/` | 不需要配置 | 这个用户 |

Agent 的配置没有任何改动。技能在每次调用时重新查找，所以新增或修改的技能在下一次请求就生效。

## 运行 4：另一个用户

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.SkillDemo \
  -Dexec.args="bob s1 Write the release notes for 2.4.0."
```

```text
[tool] load_skill_through_path {"skillId": "release-notes_filesystem-skills-workspace_skills", "path": "SKILL.md"}
[tool] execute {"command": "sh /.../skills-workspace/.skills-cache/bob/filesystem-skills-workspace_skills/release-notes/scripts/changes.sh 2.4.0"}
[tool] load_skill_through_path {"skillId": "release-notes_filesystem-skills-workspace_skills", "path": "references/style.md"}

## 2.4.0
...
```

Bob 没有自己的技能，所以拿到的是共享的那个，技能文件在 `.skills-cache/bob/` 下有他自己的一份副本。

## 怎样判断技能有没有被用到

| 问题 | 看哪里 |
| --- | --- |
| 技能有没有提供给模型？ | 请求带有技能目录时，这次请求的 [`ContextManifest`](/v2.1.0-beta2/zh/docs/harness/context#检查模型实际拿到了什么)里有一个来源 ID 为 `harness:skills` 的条目。它只说明发送了目录，不说明目录里列了哪些技能 |
| 模型有没有加载它？ | 事件流里的 `load_skill_through_path` 工具调用，就是上面打印的那些。`skillId` 参数说明是哪个技能、来自哪里 |
| 有没有读参考文件、运行脚本？ | 带 `path` 的后续 `load_skill_through_path` 调用，以及命令里带有 files root 的 `execute` 调用 |
| 为什么没有加载？ | 先看启动日志里有没有 `Failed to load skill from`，再站在模型的角度读一遍 `description`。只说了技能是什么、没说什么时候用，是最常见的原因 |

加载成功时应用日志里不会有记录。工具调用就是证据，在实时事件流里能看到，在 Thread 保存的历史里也能看到。

## 清理

```bash
rm -rf skills-workspace
rm -rf ~/.agentscope/state/release-assistant
```

## 接下来

- [技能](/v2.1.0-beta2/zh/docs/harness/skill) — Git、Nacos、MySQL 和 classpath 上的技能仓库，过滤器，以及让 Agent 自己写技能
- [沙箱](/v2.1.0-beta2/zh/docs/harness/sandbox) — 在隔离环境里运行技能脚本
- [教程：看着模型输入变化](/v2.1.0-beta2/zh/docs/harness/context-tutorial) — 技能目录在模型请求里处于什么位置
