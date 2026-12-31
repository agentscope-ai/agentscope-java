---
title: 'Tutorial: your first skill'
description: Write a SKILL.md with a reference file and a script, watch the agent discover and load it, and see what happens when two skills share a name.
zh_link: /dev/zh/docs/harness/skill-tutorial
---

A skill is a directory of instructions that the agent picks up when a task calls for it. This tutorial writes one from an empty directory, a skill for release notes, and runs the agent four times to show how the skill is found, how much of it the model reads and when, and how a user's own skill replaces a shared one with the same name.

| Run | Who asks what | Shows |
| --- | --- | --- |
| 1 | `alice` asks for release notes | The agent loads `SKILL.md`, runs the script and reads the reference file, in that order |
| 2 | `alice` asks an unrelated question | The skill is not loaded |
| 3 | `alice` asks again, after adding her own skill with the same name | Her skill replaces the shared one |
| 4 | `bob` asks for release notes | Bob still gets the shared skill |

## Prerequisites

Use the Maven project and the `DASHSCOPE_API_KEY` from the [Quickstart](/dev/en/docs/quickstart). Every run calls the model and is billed by the provider. Run the commands from the project directory. The program writes to `skills-workspace/` in that directory and to `~/.agentscope/state/release-assistant/`.

<Warning>
This tutorial leaves the shell tool on, because the skill runs a script. The agent then executes commands on your machine with your permissions. That is acceptable for a script you just wrote yourself. For skills from other people, run the agent in a [sandbox](/dev/en/docs/harness/sandbox).
</Warning>

## Step 1: write the skill

A skill is a directory with a `SKILL.md`. Reference files and scripts are optional. Create these three files:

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

`skills-workspace/skills/release-notes/SKILL.md`:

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

The front matter needs two fields. `name` identifies the skill and may contain lowercase letters, digits and hyphens, up to 64 characters. `description` is the only part of the skill the model sees before it decides to use it, so write it as an answer to "when should I use this?". A file without both fields, or without any text after the front matter, is skipped with a warning in the log.

`skills-workspace/skills/release-notes/references/style.md`:

```markdown
# Release notes style

- Start with one line: `## <version>`.
- Group entries under `### Added`, `### Fixed` and `### Changed`. Leave out empty groups.
- One line per entry, past tense, ending with the change number in parentheses, for example `(#412)`.
- Finish with the line `Thanks to everyone who contributed.`
```

`skills-workspace/skills/release-notes/scripts/changes.sh`:

```bash
#!/bin/sh
# Prints the merged changes of a version. A real script would query git or the issue tracker.
echo "version: $1"
echo "#412 feat: export reports as CSV"
echo "#418 fix: amount column overflow in nightly export"
echo "#421 chore: raise amount column to NUMERIC(15,2)"
```

The script prints a fixed list so that the tutorial needs no repository. Splitting the skill this way has a purpose. `SKILL.md` stays short and says what to do. The style rules are read only when the agent reaches that step. The list of changes comes from a program, so the model does not have to guess it.

## Step 2: the program

Save this class as `src/main/java/demo/SkillDemo.java`. It has no skill configuration at all. An agent looks for skills in `skills/` under its workspace, and that directory must exist when the agent is built.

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

The event handler prints each tool call with its arguments. That is how you will see the skill being used.

## Run 1: the skill is found, loaded and followed

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.SkillDemo \
  -Dexec.args="alice s1 Write the release notes for 2.4.0."
```

Output from one run against `2.1.0-beta2` with `qwen-plus`, with the model's commentary between the calls removed. The same program was also run against a build of `main` (`2.1.0-SNAPSHOT`), with the same tool calls and skill IDs in all four runs:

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

Three things happened, and each one loaded a little more of the skill.

```mermaid
sequenceDiagram
    participant M as Model
    participant H as Harness
    participant S as Skill directory
    Note over M,H: Every request: catalog with name + description only
    M->>H: load_skill_through_path(skillId, "SKILL.md")
    H->>S: read SKILL.md
    H-->>M: the instructions, and the files root
    M->>H: execute("sh <files-root>/scripts/changes.sh 2.4.0")
    H-->>M: the three changes
    M->>H: load_skill_through_path(skillId, "references/style.md")
    H-->>M: the style rules
    M-->>H: release notes
```

1. **Discovery.** Before the model saw the question, Harness had put a catalog of the available skills into the request: for each skill its name, its description and a skill ID. The body of `SKILL.md` was not in it. The model matched "release notes" against the description.
2. **Loading.** The model called `load_skill_through_path` with the skill ID and received the body of `SKILL.md`, together with the files root, the directory where the skill's files can be run.
3. **Following the instructions.** The model ran the script with the shell tool and then loaded `references/style.md` with the same loading tool. The notes follow the style file: the heading, the three groups, the change numbers and the closing line. In this run the model also chose to save the notes to a file in Alice's directory. The skill did not ask for that, and other runs skip it.

The skill ID has two parts, the name and the place the skill came from. `filesystem-skills-workspace_skills` stands for the `skills/` directory of the workspace `skills-workspace`.

The script did not run from the directory you created. Harness copied the skill to `.skills-cache/alice/...` inside the workspace and gave the model that path as the files root. In this run the model was told to use the absolute path, and that worked. An earlier version of the skill said "run `sh scripts/changes.sh` from the files root", the model passed the files root as the working directory of `execute`, that call did not go through, and the model retried with the absolute path. Writing the absolute form into `SKILL.md` saves that step.

## Run 2: an unrelated question

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.SkillDemo \
  -Dexec.args="alice s2 What is the capital of France?"
```

```text
Paris.
```

No tool call appears. The catalog was in this request as well, but nothing in the question matched the description, so the body of the skill, the style file and the script never entered the conversation. A workspace can hold many skills at the price of one name and one description each.

## Run 3: a user's own skill with the same name

Alice's team publishes its notes differently. Give Alice her own skill with the same name, in the `skills/` directory under her user directory:

`skills-workspace/alice/skills/release-notes/SKILL.md`:

```markdown
---
name: release-notes
description: Write release notes for a version. Use when the user asks for release notes, a changelog entry or a summary of what changed in a release.
---

# Release notes (Alice's team)

Do not run any script. Reply with exactly one line:

`Release <version>: notes are published by the release manager on Friday.`
```

Run with a new session, so the earlier conversation does not influence the answer:

```bash
mvn -q compile exec:java -Dexec.mainClass=demo.SkillDemo \
  -Dexec.args="alice s3 Write the release notes for 2.4.0."
```

```text
[tool] load_skill_through_path {"skillId": "release-notes_workspace-namespaced", "path": "SKILL.md"}
Release 2.4.0: notes are published by the release manager on Friday.
```

The skill ID changed, and neither the script nor the style file was touched. Two skills with the same `name` are not merged. The one from the more specific place replaces the other completely, including its files, and nothing is written to the log. The order, from weakest to strongest:

| Source | Configured with | Visible to |
| --- | --- | --- |
| Project-wide directory | `projectGlobalSkillsDir(path)` | Everyone |
| Skill repositories | `skillRepository(...)`, in the order added | Everyone |
| `skills/` in the workspace | Nothing, the directory is enough | Everyone |
| `<userId>/skills/` in the workspace | Nothing | That user |

The agent was not rebuilt with new configuration. Skills are looked up again on every call, so a new or edited skill takes effect on the next request.

## Run 4: another user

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

Bob has no skill of his own, so he gets the shared one, with his own copy of the files under `.skills-cache/bob/`.

## How to tell whether a skill was used

| Question | Where to look |
| --- | --- |
| Was the skill offered to the model? | The [`ContextManifest`](/dev/en/docs/harness/context#inspect-a-request-with-contextmanifest) of the request has an item with the source ID `harness:skills` when a catalog was included. It shows that a catalog was sent, not which skills it listed |
| Did the model load it? | A `load_skill_through_path` tool call in the event stream, as printed above. The `skillId` argument says which skill, and from which source |
| Did it read a reference file or run a script? | Further `load_skill_through_path` calls with a `path`, and `execute` calls with the files root in the command |
| Why was it not loaded? | Check the log for `Failed to load skill from` at startup, then read the `description` as the model would. A description that says what the skill is, but not when to use it, is the usual cause |

A successful load writes nothing to the application log. The tool calls are the evidence, in the live event stream and in the stored history of the Thread.

## Clean up

```bash
rm -rf skills-workspace
rm -rf ~/.agentscope/state/release-assistant
```

## Where to go next

- [Skill](/dev/en/docs/harness/skill) — skill repositories on Git, Nacos, MySQL and the classpath, filters, and letting the agent write skills
- [Sandbox](/dev/en/docs/harness/sandbox) — running skill scripts in an isolated environment
- [Tutorial: watch the model input change](/dev/en/docs/harness/context-tutorial) — where the skill catalog sits in a model request
