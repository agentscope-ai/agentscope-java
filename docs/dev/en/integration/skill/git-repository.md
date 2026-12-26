---
title: Git Skill Repository
zh_link: /dev/zh/integration/skill/git-repository
---

`agentscope-extensions-skill-git-repository` treats a remote Git repo as a skill repository. It runs a lightweight remote-ref check on each read and only pulls when the remote HEAD changes — near-zero overhead at idle.

## When to use

- You want Git to manage versioning and review of skill content.
- You want to share a single skill set across multiple projects.
- You don't want to embed a database or config center in production.

## Add the dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-skill-git-repository</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

It uses JGit under the hood and supports both HTTPS and SSH.

## Quickstart

```java
import io.agentscope.core.skill.repository.GitSkillRepository;
import io.agentscope.core.skill.AgentSkill;

// Public repo + default branch, temporary local directory
GitSkillRepository repo = new GitSkillRepository(
    "https://github.com/agentscope/skills.git"
);

// Register all skills into a Toolkit
Toolkit toolkit = new Toolkit();
repo.getAllSkills().forEach(toolkit::registerSkill);

// Clean up the temp directory on shutdown
Runtime.getRuntime().addShutdownHook(new Thread(repo::close));
```

## Pin branch / use a fixed local path

```java
GitSkillRepository repo = new GitSkillRepository(
    "https://github.com/agentscope/skills.git",
    "develop",                   // branch
    Path.of("/var/skills/repo"), // local path (null = temp dir)
    "agentscope-public",         // source label (visible in Toolkit)
    true                         // autoSync
);
```

## Auth for private repos

For a private HTTPS repository, pass a JGit `CredentialsProvider` to the constructor. This example reads a username and a token with read access to the repository from the environment.

```java
import io.agentscope.core.skill.repository.GitSkillRepository;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;

var credentials = new UsernamePasswordCredentialsProvider(
        System.getenv("GIT_USERNAME"), System.getenv("GIT_TOKEN"));
GitSkillRepository repo = new GitSkillRepository(
        "https://github.com/my-org/private-skills.git",
        "main", null, null, true, null, credentials);
try {
    System.out.println(repo.getAllSkillNames());
} finally {
    repo.close();
    credentials.clear();
}
```

Clone, remote ref checks and pull use this provider for the configured repository URL. Use separate providers and checkout directories for different repositories. Keep tokens out of URLs because logs, repository metadata and the saved remote all include the URL. The application owns the provider and can clear it after its last use.

Omit the provider to keep JGit's default authentication. SSH setup is unchanged.

```java
// Private SSH repository
GitSkillRepository repo = new GitSkillRepository(
    "git@github.com:my-org/private-skills.git"
);
```

In CI, make sure the runner user has the credentials or has the SSH agent configured.

## Auto-sync vs. manual sync

- `autoSync=true` (default): every read first runs `ls-remote`; pull happens only if the remote moved.
- `autoSync=false`: never pulls automatically; call `repo.sync()` to refresh.

```java
GitSkillRepository repo = new GitSkillRepository(remoteUrl, false);
repo.sync();              // sync once at startup
schedule(() -> repo.sync(), 5, TimeUnit.MINUTES);
```

## Operational notes

- Hold the repo as a singleton Spring Bean; close it once during shutdown.
- The temp directory has a JVM shutdown hook, but force-killed processes may leave residue — clean up externally if needed.
- Multi-instance deployments each maintain their own clone; no lock contention.
