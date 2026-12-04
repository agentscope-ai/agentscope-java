# PR 标题（直接粘贴）

perf(skill): register skills head-only and read body/resources on demand

# PR 描述（按官方模板结构，直接粘贴到 PR 正文）

## AgentScope-Java Version

2.1.0-SNAPSHOT (main @ dcb131a3)

## Description

Refs #3347. Complements #3376 (same lazy + originDir model, different consumer).

### Problem

Skill registration (`getAllSkills()`) loads every skill **whole**: the SKILL.md body plus
every resource file stay resident per agent. A skill that ships multi-MB template assets
(base64-encoded documents, binaries) therefore multiplies heap usage by the number of
agents/sessions, even when the model never loads most of those skills.

We hit this in a **multi-tenant deployment**: every tenant contributes its own namespaced
skill catalog (per-user workspace skill repositories), and eager registration materialized
each tenant's full catalog — bodies and resource bytes alike — into the heap. With the
per-tenant catalogs stacked, skill residency alone drove a ~520MB steady-state heap and
eventually OOM'd the process, even though each agent actually loads only a small fraction
of the visible skills per turn.

#3347 reports the same O(total resource bytes) peak for the JDBC repository, and proposes
a "projection-limited variant for metadata-only callers" — this PR is that variant for the
filesystem-backed repositories; #2881 reports the CPU twin (full-tree SHA-256 every turn).

### What changes

**1. Registration keeps metadata only (head-only).**

- `AgentSkill.headOf(metadata, source, originDir[, contentDigest])` — new factory for
  metadata-only instances (`getSkillContent()` returns null, resources empty); the
  optional digest (SHA-256 of SKILL.md, computed during the transient parse) backs change
  detection for lazy sources without a disk path. The non-null body validation of the
  existing constructors is unchanged.
- `FileSystemSkillRepository` in lazy mode, `ClasspathSkillRepository.getAllSkills()`, and
  the harness `WorkspaceSkillRepository` now load heads only. The eager
  `FileSystemSkillRepository` default (lazy=false) and `getSkill(name)` fallbacks keep the
  full load where callers still expect a body.
- Harness registers the project-global and workspace skill directories with lazy=true, so
  Layer 1/3/4 skills are head-only end to end.

**2. Read paths read through on demand — model-visible semantics unchanged.**

- `SkillFileSystemHelper` gains the shared read-through channel: `loadSkillHead`,
  `getAllSkillHeads`, `readFullMarkdownFromDir`, `readResourceFromDir` (same sanitisation
  as before: no absolute paths, no `..`; binaries keep the `base64:` prefix convention).
- The core `SkillToolFactory` and the harness `SkillLoadTool` / `SkillPromoter` fall back
  to it whenever the in-memory map misses, replacing their private disk-read copies. The
  `load_skill_through_path` contract stays "memory hit → disk read → not-found with a
  full enumeration of available paths".

**3. 512KB inline guard.**

`SkillFileSystemHelper.MAX_INLINE_RESOURCE_BYTES` (512KB): a resource above the limit is
not inlined into the conversation; the tool returns the file's absolute path and tells the
model to use shell / read_file with it. Large assets are consumed by path, not content.

**4. Cheaper visible-set fingerprints.**

`DynamicSkillMiddleware.computeSignature` fingerprints disk-backed skills by file manifest
(relative path + size + mtime) instead of hashing resident bytes — equivalent change
detection, no multi-MB hashing per signature pass (see also #2881). Metadata hashing from
main is kept and still applies to head-only instances.

### Compatibility

- No public signature changes; `getSkillContent()` only newly returns null on head-only
  instances, and its javadoc documents that. All in-repo callers were audited: every one
  either null-checks already or was updated with an originDir / lazyResources fallback.
- The not-found / sanitisation behaviour of the load tools is unchanged (covered by
  existing tests).
- Marketplace staging (#3376) operates on the same originDir model and is unaffected.

### How to test

```
mvn -T1C -pl agentscope-core -am test        # 2788 tests, 0 failures
mvn -T1C -pl agentscope-harness -am test     # 1401 tests, 0 failures
mvn -T1C -pl agentscope-core,agentscope-harness spotless:check
```

New `SkillHeadOnlyTest` covers the contract: head-only registration (no resident
body/resources, digest present, originDir present), disk read-through for body and
binary resources, the oversize guard, and path traversal rejection. Updated
`ClasspathSkillRepositoryTest`, `WorkspaceSkillRepositoryTest`, `SkillManageToolTest`
assert bodies through the on-demand read channels instead of residency.

## Checklist

- [x] Code has been formatted with `mvn spotless:apply`
- [x] All tests are passing (`mvn test`)
- [x] Javadoc comments are complete and follow project conventions
- [x] Related documentation has been updated (docs/v2 harness/skill, EN + ZH)
- [x] Code is ready for review

---

# 备选：如果你想拆成两个更小的 PR（review 摩擦更小）

上游偏好小而独立的 PR（见 #3694 的 "Independent PR 4/4" 文化）：

- **PR A（core）**: AgentSkill.headOf + SkillFileSystemHelper + 两个 core repository +
  DynamicSkillMiddleware 指纹 + SkillToolFactory + SkillHeadOnlyTest
  → `perf(core): load skills head-only with on-demand disk read-through`
- **PR B（harness，依赖 A）**: WorkspaceSkillRepository + SkillLoadTool + SkillPromoter +
  HarnessAgentBuilderSupport lazy 注册 + 相关测试 + 文档
  → `perf(harness): adopt head-only skill registration across harness repositories`

拆分方法：在 worktree 里 `git rebase -i` 或重新 cherry-pick 按模块分两次提交，
分别推两个分支。单 PR 也完全可行——本分支当前就是单提交完整功能。
