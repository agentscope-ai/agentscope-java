---
title: JDBC
zh_link: /dev/zh/integration/distributed/jdbc
---

`agentscope-extensions-jdbc` provides full-stack distributed storage over standard JDBC and is the single entry point for relational databases: pass any JDBC `DataSource` and the dialect is auto-detected via SPI — no per-database setup. A natural fit for teams with existing relational database infrastructure.

Currently supported databases:

| Database | Role |
|----------|------|
| MySQL | Common production choice |
| PostgreSQL | Common production choice |
| H2 | In-memory / embedded, testing and development |
| SQLite | Embedded, lightweight single-node scenarios |

Support for more relational databases is on the roadmap, including Oracle and domestic Chinese databases such as DM (Dameng), GaussDB, and OceanBase.

> The legacy modules `agentscope-extensions-mysql`, `agentscope-extensions-postgresql`, `agentscope-extensions-skill-mysql-repository`, and `agentscope-extensions-skill-postgresql-repository` are deprecated and replaced by this module. See [migration](#migrating-from-legacy-modules) below.

## Dependency

```xml
<dependency>
    <groupId>io.agentscope</groupId>
    <artifactId>agentscope-extensions-jdbc</artifactId>
    <version>${agentscope.version}</version>
</dependency>
```

Add your database driver separately (e.g. `mysql-connector-j`, `postgresql`, `sqlite-jdbc`).

## One-Line Setup

```java
import io.agentscope.extensions.jdbc.JdbcDistributedStore;

DataSource dataSource = ...;  // HikariCP, Druid, etc.
DistributedStore store = JdbcDistributedStore.create(dataSource);

HarnessAgent agent = HarnessAgent.builder()
    .distributedStore(store)
    .filesystem(new RemoteFilesystemSpec()
            .isolationScope(IsolationScope.USER))
    .build();
```

For table-name customization, setting a shared `tablePrefix` is recommended. The builder also offers `storeTableName` / `sessionStateTableName` / `snapshotTableName` for full per-table overrides, which are rarely needed:

```java
AbstractJdbcDialect dialect = AbstractJdbcDialect.from(dataSource)
    .tablePrefix("myapp_")            // default: agentscope_
    .build();

DistributedStore store = JdbcDistributedStore.create(dataSource, dialect);
```

Table creation and schema validation happen once, at assembly in `AbstractJdbcDialect.from(ds).build()`: `autoCreateTable` (default true) controls whether DDL is executed, and all enabled business tables are validated either way — a missing table or column fails fast with the reference DDL (in Spring this surfaces at context startup). Table names and prefixes must match `[A-Za-z_][A-Za-z0-9_]*`.

**Table groups**: `enableBaseTables` (default on) and `enableSkillTables` (default off) decide which groups `build()` creates and validates. They are independent of `autoCreateTable` and of each other — base tables on MySQL with skills on the git channel is a valid setup.

```java
AbstractJdbcDialect dialect = AbstractJdbcDialect.from(dataSource)
    .enableBaseTables(true)      // default: on — store, sessions, snapshots
    .enableSkillTables(true)     // default: off — opt in to add the skill tables
    .build();                    // creates agentscope_skills / agentscope_skill_resources
```

Tables created by default: `agentscope_store`, `agentscope_sessions`, `agentscope_snapshots`; the lock table `agentscope_distributed_locks` is created on first lock use. With the skill group enabled: additionally `agentscope_skills`, `agentscope_skill_resources`.

## Components Provided

### 1. JdbcAgentStateStore

Agent state persisted to a database table.

```java
import io.agentscope.extensions.jdbc.dialect.AbstractJdbcDialect;
import io.agentscope.extensions.jdbc.state.JdbcAgentStateStore;

AbstractJdbcDialect dialect = AbstractJdbcDialect.from(dataSource).build();  // schema creation + validation happen here

AgentStateStore store = new JdbcAgentStateStore(dataSource, dialect);
```

**Schema**: the auto-created table has columns `session_id`, `state_key`, `item_index`, `state_data` (LONGTEXT JSON), `version`, `created_at`, `updated_at`, with primary key `(session_id, state_key, item_index)`. The `version` column backs `saveIfVersion` optimistic concurrency control (CAS writes).

### 2. JdbcStore (BaseStore)

Workspace filesystem KV storage. All SQL comes from the dialect layer — the component itself is database-agnostic.

```java
import io.agentscope.extensions.jdbc.store.JdbcStore;

BaseStore store = JdbcStore.builder(dataSource)
    .dialect(dialect)
    .build();
```

**Concurrency**: `putIfVersion` uses a single-statement CAS `UPDATE ... WHERE version = ?`, supported on all databases above.
**Key length**: `item_key` holds workspace file paths and session journal paths (`agents/<name>/users/<user>/sessions/<id>.log.jsonl`), so it is `VARCHAR(2048)` on PostgreSQL and H2 (`TEXT` on SQLite). MySQL keeps `VARCHAR(255)`: next to `namespace_path VARCHAR(512)` the utf8mb4 composite primary key already sits at InnoDB's 3072-byte limit. A PostgreSQL table created before this change still has the 255-character column — startup validation compares column names only, so widen it once by hand:

```sql
ALTER TABLE agentscope_store ALTER COLUMN item_key TYPE VARCHAR(2048);
```

**PostgreSQL key listing index**: `listKeys` uses a bytewise range when the final character has an ASCII successor, or when a safe Unicode upper bound exists and both server and client encodings are UTF-8. Other prefixes use literal `LIKE` matching. Output follows the key column's sort order. Both JDBC dialects create a matching expression index when they create a new store table. For an existing table (including one with `citext` keys), add the index outside a transaction if it is missing. Replace both names for a different table; index names must be unique within the schema.

```sql
CREATE INDEX CONCURRENTLY IF NOT EXISTS agentscope_store_jdbc_key_prefix_idx
    ON agentscope_store (namespace_path, (item_key::text) COLLATE pg_catalog."C");
```

If a concurrent build fails, check whether it left an invalid index. Drop that index before
retrying; `IF NOT EXISTS` skips any index with the same name, even an invalid one.

**SQLite key listing**: UTF-8 databases use a binary range when the prefix has a safe upper bound.
The default composite primary key supports this range. If your key column uses a different
collation, such as `NOCASE`, a matching index on `(namespace_path, item_key COLLATE BINARY)`
is needed to narrow the index scan by key. Other encodings or prefixes without a safe upper bound
use the byte-comparison fallback.

**Custom search dialects**: `JdbcStore.search()` now uses the exact namespace hooks.
Move any custom predicates from `storeSearch()` to `storeSearchExact()` in the unified
dialect, or from `getSearchSql()` to `getSearchExactSql()` in the legacy dialect.
For example, change `WHERE namespace_path LIKE ? ESCAPE '!' AND version > 1` to
`WHERE namespace_path = ? AND version > 1`. Use the supplied namespace path as is,
without escaping it or appending a wildcard. Keep the projection
`item_key, value_json, version` and the binding order namespace, limit, offset.

### 3. JdbcSnapshotSpec

Sandbox snapshots stored as BLOBs (LONGBLOB on MySQL, BYTEA on PostgreSQL).

```java
import io.agentscope.extensions.jdbc.snapshot.JdbcSnapshotSpec;

SandboxSnapshotSpec spec = new JdbcSnapshotSpec(dataSource, dialect);
```

### 4. JdbcSandboxExecutionGuard

Distributed lock; the lock strategy is decided by the dialect:

- **MySQL** uses `GET_LOCK()` and `RELEASE_LOCK()`. Closing the JDBC connection releases the lock. If the full lock name including the prefix exceeds 64 characters, the guard shortens it using a SHA-256 digest.
- **PostgreSQL / H2 / SQLite**: a portable lock on the `agentscope_distributed_locks` table, with no database-specific syntax.

```java
import io.agentscope.extensions.jdbc.sandbox.JdbcSandboxExecutionGuard;

SandboxExecutionGuard guard = JdbcSandboxExecutionGuard.builder(dialect)
    .keyPrefix("myapp:lock:")
    .lockTimeout(Duration.ofMinutes(30))
    .build();
```

Both the JDBC and legacy MySQL guards require a positive `lockTimeout`. They discard fractional seconds and use a minimum of one second, so `Duration.ofMillis(500)` sets a one-second timeout.

> Note: MySQL named locks are server-level, not database-level. Use a unique `keyPrefix` when sharing a MySQL instance.

### 5. JdbcAgentSkillRepository

Skill storage on the same dialects: implements core's `AgentSkillRepository`, so every database this module supports can back the skill channel.

```java
import io.agentscope.core.skill.repository.AgentSkillRepository;
import io.agentscope.extensions.jdbc.skill.JdbcAgentSkillRepository;

AbstractJdbcDialect dialect = AbstractJdbcDialect.from(dataSource)
    .enableSkillTables(true)
    .build();

AgentSkillRepository repo = new JdbcAgentSkillRepository(dataSource, dialect);
```

Two tables are created: `agentscope_skills` and `agentscope_skill_resources` (composite PK `(id, resource_path)`, foreign key with `ON DELETE CASCADE`). Like the other components, the repository never touches the schema — enable the group at build; constructing it over a dialect without the group fails fast.

Two behaviors to note:

- `metadata_json` is a required column. A table from before the column existed fails startup validation with the reference DDL; add the column as the error suggests and restart — the framework never alters existing tables.
- `delete` removes a skill's resources explicitly before the row itself, so it behaves the same on SQLite, where the cascade only fires with `PRAGMA foreign_keys` on. Resource paths must be relative without `..` — anything escaping the skill directory is rejected on save, and rows read back from the table are validated the same way.

#### Scope isolation (namespaces)

Reusing a skill name across teams is normal; `agentscope_skills` isolates scopes with a `namespace` column whose unique key is **`UNIQUE(namespace, name)`** — unique within a namespace, free to repeat across them. `skill_resources` carries the `namespace` column too, written with the skill row in one transaction. This is the `AgentSkillRepository` scope-isolation contract realized on a relational store: **one instance binds one namespace, and every no-argument method addresses the bound value**.

```sql
namespace VARCHAR(64) NOT NULL DEFAULT 'default'   -- existing rows fall into default
CONSTRAINT uk_namespace_name UNIQUE (namespace, name)
```

```java
JdbcAgentSkillRepository teamA =
    new JdbcAgentSkillRepository(dataSource, dialect, "team-a", true);
JdbcAgentSkillRepository teamB =
    new JdbcAgentSkillRepository(dataSource, dialect, "team-b", true);

teamA.save(List.of(skill), false);                 // team A saves
teamB.save(List.of(skill), false);                 // the same name in another namespace, independent
teamA.getSkill("code-review");
teamA.delete("code-review");                       // scoped to the bound namespace

// Convenience overloads addressing another namespace on one instance
teamA.save("team-b", List.of(otherSkill), false);
```

- The constructors without a namespace bind `"default"`.
- A `force=true` overwrite stays inside one namespace; it never deletes across namespaces.
- Namespaces are validated at construction and on every convenience call: 1–64 characters from `[A-Za-z0-9._-]`, anything else throws `IllegalArgumentException`.
- Namespace comparison is case-sensitive on every database; on MySQL the `namespace` columns are pinned to `utf8mb4_bin`, while `name` keeps the case-insensitive default.
- `clearAllSkills()` clears all skills of one namespace (the no-argument form: the bound one).
- `namespace` is **write-once** — no repository statement updates it.

**Upgrading an existing table** (the framework never alters existing tables — run this once by hand):

```sql
-- 1. Add the column (instant; existing rows fall into default; both tables)
ALTER TABLE agentscope_skills
  ADD COLUMN namespace VARCHAR(64) NOT NULL DEFAULT 'default';
ALTER TABLE agentscope_skill_resources
  ADD COLUMN namespace VARCHAR(64) NOT NULL DEFAULT 'default';

-- 2. MySQL only — pin the isolation boundary to case-sensitive comparison
--    (rebuilds the table; prefer an off-peak window)
ALTER TABLE agentscope_skills
  MODIFY COLUMN namespace VARCHAR(64) COLLATE utf8mb4_bin NOT NULL DEFAULT 'default';
ALTER TABLE agentscope_skill_resources
  MODIFY COLUMN namespace VARCHAR(64) COLLATE utf8mb4_bin NOT NULL DEFAULT 'default';

-- 3. Rebuild the unique index (prefer an off-peak window: drop the old single-column
--    one, then add the composite) and index the resources' namespace
ALTER TABLE agentscope_skills DROP INDEX name;
ALTER TABLE agentscope_skills
  ADD UNIQUE KEY uk_namespace_name (namespace, name);
ALTER TABLE agentscope_skill_resources ADD INDEX idx_namespace (namespace);
```

PostgreSQL variant:

```sql
ALTER TABLE agentscope_skills ADD COLUMN namespace VARCHAR(64) NOT NULL DEFAULT 'default';
ALTER TABLE agentscope_skill_resources ADD COLUMN namespace VARCHAR(64) NOT NULL DEFAULT 'default';
ALTER TABLE agentscope_skills DROP CONSTRAINT agentscope_skills_name_key;
ALTER TABLE agentscope_skills ADD CONSTRAINT uk_namespace_name UNIQUE (namespace, name);
CREATE INDEX IF NOT EXISTS agentscope_skill_resources_namespace_idx
  ON agentscope_skill_resources (namespace);
```

H2 can drop the old constraint by name (`ALTER TABLE agentscope_skills DROP CONSTRAINT <name>`) and add the new one. SQLite differs: the implicit index behind an inline `UNIQUE` cannot be dropped, so rebuild the table instead (create both new tables with the `namespace` column and the skills table with `UNIQUE(namespace, name)`, copy the rows, drop the old tables, rename). Startup validation compares columns only, never indexes, so **steps 2 and 3 are required** (step 3 removes the global `UNIQUE(name)`; step 2 keeps MySQL namespace comparison case-sensitive). The resources index is performance-only.

## Migrating from Legacy Modules

Continued use of the legacy modules is discouraged — migrate as early as your schedule allows:

| Deprecated | Replacement |
|------------|-------------|
| `MysqlDistributedStore.create(ds)` / `PostgresDistributedStore.create(ds)` | `JdbcDistributedStore.create(ds)` |
| `new MysqlAgentStateStore(ds)` | `new JdbcAgentStateStore(ds, AbstractJdbcDialect.from(ds).build())` |
| `JdbcStore.builder(ds).dialect(mysqlDialect)` | `JdbcStore.builder(ds).dialect(AbstractJdbcDialect.from(ds).build())` |
| `MysqlSkillRepository` / `PostgresSkillRepository` (skill-mysql / skill-postgresql modules) | `new JdbcAgentSkillRepository(ds, AbstractJdbcDialect.from(ds).enableSkillTables(true).build())` |

For **MySQL sandbox locks** with names longer than 64 characters, `agentscope-extensions-mysql` now uses the same SHA-256 digest as JDBC. If you use long names, let active runs finish on older instances before starting new runs on upgraded instances. Otherwise, the two versions can acquire different locks for the same sandbox.

Migrating the skill repositories:

- Tables created by the current legacy modules already include `metadata_json` and work as-is; older tables need the column added first — the startup error carries the reference DDL.
- One caveat to "work as-is": the legacy modules never rejected absolute or `..` resource paths, and the new implementation validates rows on read — `getSkill` refuses such a row; `getAllSkills` / `getAllSkillNames` skip it with a warning. A row whose *name* fails validation cannot be deleted either — `clearAllSkills` or direct SQL is the only remedy. Audit `resource_path` and skill names before migrating; those values were never safely consumable downstream.
- The old modules implicitly created an `agentscope` database (MySQL) or schema (PostgreSQL). The new repository puts its tables wherever the connection points — aim the `DataSource` at the existing tables.
- `databaseName` / `schemaName` have no equivalent — the tables live in whatever database the DataSource points to, same as the base tables. Table names can be overridden via `skillTableName` / `skillResourcesTableName`. Correspondingly, `getSource()` changes from `mysql_<databaseName>_<table>` / `postgresql_<schemaName>_<table>` to `jdbc_<skillTableName>@<namespace>` (the namespace suffix keeps scopes of one table distinct) — consumers keying on it (e.g. the skill staging cache namespace) get a fresh subtree after migration, and the old one is reclaimed by orphan GC.

## When to Use

| Scenario | Recommendation |
|----------|----------------|
| Existing relational database, don't want Redis | **First choice**: JDBC module |
| Need SQL audit / reporting / joins | JDBC module |
| Large snapshots (>100MB) | BLOB works but consider OSS |
| Lowest latency | Redis |
