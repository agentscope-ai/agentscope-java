# 提 PR 之前：先在 #3347 下认领（CONTRIBUTING 要求）

按 CONTRIBUTING 的流程，提 PR 前应先在相关 issue 下评论表达认领意向，
避免与维护者的规划撞车。建议评论（英文，贴到
https://github.com/agentscope-ai/agentscope-java/issues/3347）：

---

Hi — we hit the same residency blow-up in production on the FS-backed side
(workspace + project-global `FileSystemSkillRepository`, classpath repo): skills
carrying multi-MB template assets kept whole per agent drove a ~520MB steady-state
heap.

I'd like to contribute the metadata-only ("head-only") variant for those
repositories: registration keeps only SKILL.md frontmatter, bodies/resources are
read from disk through `originDir` on demand, plus a 512KB inline guard on the
load path so oversized assets return a file-path hint instead of entering the
context. The visible-set fingerprint also switches to a file-manifest
(path+size+mtime) so no bytes are hashed per turn — which also addresses the CPU
half of #2881 for these repos.

The JDBC projection variant you describe would follow the same pattern — happy to
take that as a follow-up if maintainers want it.

---

要点：
- 说明生产事故规模（有说服力，但不泄露内部细节）
- 明确范围：FS-backed 一侧，JDBC 留作 follow-up（不越界认领整个 issue）
- 顺带关联 #2881（CPU 问题），让维护者看到方案覆盖面
- 若维护者回复认可，再推分支、开 PR，PR 描述里 Refs #3347

# 推送与建 PR 步骤

```bash
# 0) 在 GitHub 网页上 fork agentscope-ai/agentscope-java（若还没有你名下的 fork）

# 1) 进入 PR worktree（分支 feat/skill-head-only，基于 origin/main @ dcb131a3，
#    单提交 0aad6ff0，16 文件 +710/-108，core 2788 / harness 1401 测试全绿）
cd /Users/pengzuyu/Documents/trae_projects/agentscope-java-pr-skill

# 2) 添加你的 fork 远端并推送（替换 <your-github-id>）
git remote add fork git@github.com:<your-github-id>/agentscope-java.git
git push -u fork feat/skill-head-only

# 3) 开 PR（二选一）
#    a. 网页：打开你的 fork → Compare & pull request → base: agentscope-ai/agentscope-java main ← head: feat/skill-head-only
#       标题/正文直接粘贴 PR_DESCRIPTION.md 里的内容
#    b. 命令行：brew install gh && gh auth login，然后
gh pr create --repo agentscope-ai/agentscope-java \
  --base main --head <your-github-id>:feat/skill-head-only \
  --title "perf(skill): register skills head-only and read body/resources on demand" \
  --body-file PR_DESCRIPTION.md
```

注意事项：
- 不要把小海灵 fork 的其它提交（版本号 2.0.3-xhl.1、权限传播、spawn path、
  流式重试等）带进这个 PR——当前分支已确认只含 skill head-only 一个提交
- CI 会跑完整 `mvn -B -T1C clean verify`；本地已预跑 core/harness 模块测试与
  spotless:check
- docs 的 `npm test` 在新 worktree 需要 `npm install`（本次因安装耗时未跑完，
  改动仅 markdown 表格；建议推送前在 docs/ 目录补跑一次 `npm test`）
- 若维护者要求拆分：按 PR_DESCRIPTION.md 末尾的方案拆成 core / harness 两个 PR
