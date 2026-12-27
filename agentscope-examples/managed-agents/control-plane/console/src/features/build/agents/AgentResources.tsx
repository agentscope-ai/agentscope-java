// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { useState } from "react";
import { Plus } from "lucide-react";
import type { ManagedAgentClient, ManagedDefinition, ManagedMemoryStore, ManagedWorkspace, Data } from "@agentscope-ai/managed-agents-sdk";
import { submit, str } from "@/lib/formFields";
import { Window, Load, type Action } from "@/features/personal/personal-settings";
import "@/features/personal/personal.css";

function Select({
  label,
  value,
  change,
  rows,
  empty,
}: {
  label: string;
  value: string;
  change: (id: string) => void;
  rows: { name: string; id: string }[];
  empty?: string;
}) {
  return (
    <label>
      {label}
      <select
        aria-label={label}
        value={value}
        onChange={(e) => change(e.target.value)}
      >
        {empty && <option value="">{empty}</option>}
        {rows.map((r) => (
          <option key={r.id} value={r.id}>
            {r.name}
          </option>
        ))}
      </select>
    </label>
  );
}
function MemoryEditor({
  store,
  act,
}: {
  store: ManagedMemoryStore;
  act: Action;
}) {
  const [path, choose] = useState("");
  const personal = store.id.startsWith("ms_personal_");
  return (
    <Load read={() => store.list()}>
      {(items) => (
        <>
          <Select
            label="记忆文档"
            value={path}
            empty="新增文档"
            rows={items.map((m) => ({
              name: m.path + " · v" + m.headVersion,
              id: m.path,
            }))}
            change={choose}
          />
          {personal && (
            <p>
              新会话会自动读取 profile.md 中的偏好，其他文档由 Agent
              按需查阅。修改或删除不会更改已有对话。
            </p>
          )}
          <Load
            key={path}
            read={() =>
              path
                ? store.get(path)
                : Promise.resolve({ path: "", content: "", headVersion: 0 })
            }
          >
            {(doc) => (
              <>
                <form
                  onSubmit={submit((f) =>
                    act(
                      () =>
                        store.put(
                          str(f, "path").trim(),
                          str(f, "text"),
                          doc.headVersion,
                        ),
                      "记忆已保存",
                    ),
                  )}
                >
                  <label>
                    记忆路径
                    <input
                      required
                      name="path"
                      readOnly={!!path}
                      defaultValue={
                        path ||
                        (personal && !items.some((i) => i.path === "profile.md")
                          ? "profile.md"
                          : "")
                      }
                      placeholder="notes/preferences.md"
                    />
                  </label>
                  <label>
                    记忆内容
                    <textarea
                      required
                      name="text"
                      rows={5}
                      defaultValue={doc.content}
                    />
                  </label>
                  <div className="row">
                    <button className="primary">保存记忆</button>
                    {path && (
                      <button
                        type="button"
                        className="danger"
                        onClick={() => {
                          if (confirm("永久删除这份记忆和历史版本？"))
                            act(
                              () => store.delete(path, doc.headVersion),
                              "已删除记忆",
                            );
                        }}
                      >
                        忘记
                      </button>
                    )}
                  </div>
                </form>
                {path && (
                  <details>
                    <summary>版本记录</summary>
                    <Load read={() => store.versions(path)}>
                      {(versions) =>
                        versions.map((v) => (
                          <p key={v.version}>
                            v{v.version} · {v.content}
                          </p>
                        ))
                      }
                    </Load>
                  </details>
                )}
              </>
            )}
          </Load>
        </>
      )}
    </Load>
  );
}
function SubagentEditor({ w, act }: { w: ManagedWorkspace; act: Action }) {
  const [name, select] = useState("");
  return (
    <Load read={() => w.subagents()}>
      {(names) => (
        <>
          <Select
            label="子 Agent"
            rows={names.map((id) => ({ id, name: id }))}
            empty="新建子 Agent"
            value={name}
            change={select}
          />
          <Load
            key={name}
            read={async () =>
              name
                ? (await w.subagent(name)).content
                : "---\ndescription: 检查任务结果并请求确认\ntools: [request_review]\n---\n核对任务结果，必要时调用 request_review 请用户确认。"
            }
          >
            {(definition) => (
              <form
                onSubmit={(e) => {
                  e.preventDefault();
                  const data = new FormData(e.currentTarget);
                  act(
                    () =>
                      w.putSubagent(
                        String(data.get("name")),
                        String(data.get("definition")),
                      ),
                    "子 Agent 已保存，请发布并应用",
                  );
                }}
              >
                <input
                  name="name"
                  aria-label="子 Agent 名称"
                  readOnly={!!name}
                  defaultValue={name}
                  required
                  placeholder="例如 review"
                />
                <textarea
                  aria-label="子 Agent 定义"
                  name="definition"
                  defaultValue={definition}
                  rows={8}
                  required
                />
                <p>
                  工具权限按 tools
                  列表限制，空列表表示不授予业务工具。省略此字段会继承主 Agent
                  的工具配置。
                </p>
                <div className="row">
                  <button className="primary">保存子 Agent</button>
                  {name && (
                    <button
                      type="button"
                      className="danger"
                      onClick={() => {
                        if (confirm("从草稿删除 " + name + "？"))
                          act(() => w.removeSubagent(name), "已删除");
                      }}
                    >
                      删除子 Agent
                    </button>
                  )}
                </div>
              </form>
            )}
          </Load>
        </>
      )}
    </Load>
  );
}
function DraftEditor({
  w,
  skill,
  act,
}: {
  w: ManagedWorkspace;
  skill: boolean;
  act: Action;
}) {
  const [path, choose] = useState("");
  return (
    <Load
      read={async () =>
        skill
          ? (await w.skills()).map((s) => s.dirName)
          : (await w.files()).files
      }
    >
      {(paths) => (
        <>
          <Select
            label={skill ? "Skill" : "工作区文件"}
            rows={paths.map((id) => ({ id, name: id }))}
            empty={skill ? "新增 Skill" : "新增文件"}
            value={path}
            change={choose}
          />
          <Load
            key={path}
            read={async () => {
              const s = path && skill ? await w.skill(path) : undefined;
              return {
                text: path
                  ? skill
                    ? s?.markdown
                    : (await w.read(path)).content
                  : "",
                resources: s?.resources,
              };
            }}
          >
            {(doc) => (
              <form
                onSubmit={submit((f) =>
                  act(async () => {
                    const key = str(f, "key").trim();
                    if (!path && paths.includes(key))
                      throw Error("已有同名内容，请选择后再编辑");
                    if (skill)
                      await w.putSkill(key, str(f, "text"), doc.resources);
                    else await w.write(key, str(f, "text"));
                  }, "已保存到工作区草稿，请发布并应用到 Agent"),
                )}
              >
                <label>
                  {skill ? "Skill 目录" : "文件路径"}
                  <input
                    required
                    name="key"
                    defaultValue={path}
                    readOnly={!!path}
                    placeholder={skill ? "weekly-review" : "AGENTS.md"}
                  />
                </label>
                <label>
                  {skill ? "SKILL.md" : "文件内容"}
                  <textarea
                    rows={6}
                    required
                    name="text"
                    defaultValue={doc.text}
                    placeholder={
                      skill
                        ? "---\nname: weekly-review\ndescription: 总结周报\n---\n整理一周的进展。"
                        : "填写工作区指令或文件内容"
                    }
                  />
                </label>
                <div className="row">
                  <button className="primary">保存草稿</button>
                  {path && (
                    <button
                      type="button"
                      className="danger"
                      onClick={() => {
                        if (confirm("从工作区草稿移除 " + path + "？"))
                          act(async () => {
                            if (skill) await w.removeSkill(path);
                            else await w.remove(path);
                          }, "已从草稿移除");
                      }}
                    >
                      移除
                    </button>
                  )}
                </div>
              </form>
            )}
          </Load>
        </>
      )}
    </Load>
  );
}
function McpEditor({ w, act }: { w: ManagedWorkspace; act: Action }) {
  const [name, choose] = useState("");
  return (
    <Load read={() => w.tools()}>
      {({ tools, mcpServers }) => {
        const server = mcpServers.find((m) => m.name === name);
        const policy = tools.find(
          (t) => t.type === "mcp_toolset" && t.mcpServerName === name,
        )?.defaultConfig;
        return (
          <>
            <Select
              label="MCP 服务"
              rows={mcpServers.map((m) => ({ id: m.name, name: m.name }))}
              empty="添加服务"
              value={name}
              change={choose}
            />
            <form
              key={name}
              onSubmit={submit((f) =>
                act(async () => {
                  const id = str(f, "name").trim();
                  if (!name && mcpServers.some((m) => m.name === id))
                    throw Error("已有同名服务，请选择后再编辑");
                  await w.setMcp(
                    {
                      name: id,
                      url: str(f, "url").trim(),
                      transport: server?.transport || "http",
                    },
                    str(f, "policy") as "always_ask" | "always_allow" | "deny",
                  );
                }, "MCP 配置已保存，请发布并应用到 Agent"),
              )}
            >
              <label>
                服务名称
                <input
                  name="name"
                  required
                  defaultValue={name}
                  readOnly={!!name}
                />
              </label>
              <label>
                服务地址
                <input
                  name="url"
                  required
                  type="url"
                  defaultValue={server?.url}
                  placeholder="https://example.org/mcp"
                />
              </label>
              <label>
                工具权限
                <select
                  name="policy"
                  defaultValue={
                    policy?.enabled === false
                      ? "deny"
                      : (policy?.permissionPolicy?.type ?? "always_ask")
                  }
                >
                  <option value="always_ask">每次询问</option>
                  <option value="always_allow">允许调用</option>
                  <option value="deny">禁用</option>
                </select>
              </label>
              <div className="row">
                <button className="primary">保存草稿</button>
                {name && (
                  <button
                    className="danger"
                    type="button"
                    onClick={() => {
                      if (confirm("从草稿移除服务及关联工具？"))
                        act(() => w.removeMcp(name), "已从草稿移除");
                    }}
                  >
                    移除服务
                  </button>
                )}
              </div>
            </form>
          </>
        );
      }}
    </Load>
  );
}

function SandboxTools({ w, act }: { w: ManagedWorkspace; act: Action }) {
  return (
    <Load read={() => w.tools()}>
      {({ tools, mcpServers }) => {
        const entry = tools.find((t) => t.type === "agent_toolset");
        const keys = ["execute", "read_file", "write_file"];
        const configs: Data[] = entry?.configs ?? [];
        return (
          <form
            onSubmit={submit((f) =>
              act(async () => {
                const next = keys.map((name) => {
                  const policy = str(f, name);
                  return {
                    ...configs.find((x) => x.name === name),
                    name,
                    enabled: policy !== "deny",
                    permissionPolicy: { type: policy },
                  };
                });
                await w.setTools({
                  mcpServers,
                  tools: [
                    ...tools.filter((t) => t !== entry),
                    {
                      ...entry,
                      type: "agent_toolset",
                      defaultConfig: entry?.defaultConfig ?? { enabled: false },
                      configs: [
                        ...configs.filter((x) => !keys.includes(x.name)),
                        ...next,
                      ],
                    },
                  ],
                });
              }, "沙箱权限已保存到草稿"),
            )}
          >
            <small>权限只作用于托管环境中的工具。</small>
            {keys.map((name, i) => {
              const config = configs.find((x) => x.name === name);
              const enabled =
                config?.enabled ?? entry?.defaultConfig?.enabled ?? true;
              const policy = enabled
                ? (config?.permissionPolicy?.type ??
                  entry?.defaultConfig?.permissionPolicy?.type ??
                  "always_allow")
                : "deny";
              return (
                <label key={name}>
                  {["执行命令", "读取文件", "写入文件"][i]}
                  <select name={name} defaultValue={policy}>
                    <option value="deny">禁用</option>
                    <option value="always_ask">每次询问</option>
                    <option value="always_allow">允许调用</option>
                  </select>
                </label>
              );
            })}
            <button>保存沙箱权限</button>
          </form>
        );
      }}
    </Load>
  );
}
export function AgentResources({
  client: c,
  id,
  close,
  refresh,
}: {
  client: ManagedAgentClient;
  id: string;
  close: () => void;
  refresh: () => Promise<void>;
}) {
  const [workspace, select] = useState(""),
    [memory, choose] = useState("");
  return (
    <Window
      title="工作区与记忆"
      tabs={["工作区", "子 Agent", "Skill", "MCP", "记忆"]}
      close={close}
    >
      {(tab, act) => (
        <Load read={() => c.definition(id)}>
          {(d) => {
            const stores = d.defaultMemoryStoreIds ?? [];
            const save = (patch: Partial<ManagedDefinition>) =>
              act(async () => {
                await c.updateDefinition(id, { ...d, ...patch });
                await refresh();
              }, "Agent 已更新，新会话将使用新版本");
            if (tab === "记忆")
              return (
                <Load read={() => c.stores()}>
                  {(items) => {
                    const selected = memory || stores[0] || items[0]?.id;
                    return (
                      <>
                        <Select
                          label="记忆库"
                          value={selected || ""}
                          rows={items.map((i) => ({
                            ...i,
                            name:
                              i.name +
                              (stores.includes(i.id) ? " · 已绑定" : ""),
                          }))}
                          change={choose}
                        />
                        <div className="row">
                          <button
                            onClick={() => {
                              const name = prompt("记忆库名称")?.trim();
                              if (name)
                                act(
                                  async () =>
                                    choose((await c.createStore(name)).id),
                                  "已创建，可绑定到新会话",
                                );
                            }}
                          >
                            <Plus size={15} />
                            新建记忆库
                          </button>
                          {selected &&
                            (stores.includes(selected) ? (
                              <button
                                onClick={() => {
                                  if (
                                    confirm(
                                      "新会话将无法访问此记忆库。确认解绑？",
                                    )
                                  )
                                    save({
                                      defaultMemoryStoreIds: stores.filter(
                                        (i) => i !== selected,
                                      ),
                                    });
                                }}
                              >
                                解除绑定
                              </button>
                            ) : (
                              <button
                                onClick={() =>
                                  save({
                                    defaultMemoryStoreIds: [
                                      ...stores,
                                      selected,
                                    ],
                                  })
                                }
                              >
                                绑定到 Agent
                              </button>
                            ))}
                        </div>
                        {selected && (
                          <MemoryEditor
                            key={selected}
                            store={c.memory(selected)}
                            act={act}
                          />
                        )}
                      </>
                    );
                  }}
                </Load>
              );
            return (
              <Load read={() => c.workspaces()}>
                {(items) => {
                  const selected = workspace || d.workspaceId || items[0]?.id,
                    w = selected && c.workspace(selected);
                  const apply = async (version?: number) => {
                    if (w) {
                      await c.adoptWorkspace(
                        id,
                        w.id,
                        version ?? (await w.publish()).version,
                        d.version,
                      );
                      await refresh();
                    }
                  };
                  return (
                    <>
                      <Select
                        label="Workspace"
                        rows={items.map((i) => ({
                          ...i,
                          name:
                            i.name +
                            (i.id === d.workspaceId
                              ? " · 已绑定 v" + d.workspaceBinding?.version
                              : ""),
                        }))}
                        value={selected || ""}
                        change={select}
                      />
                      <div className="row">
                        {tab === "工作区" && (
                          <button
                            onClick={() => {
                              const name = prompt("工作区名称")?.trim();
                              if (name)
                                act(
                                  async () =>
                                    select((await c.createWorkspace(name)).id),
                                  "工作区已创建",
                                );
                            }}
                          >
                            <Plus size={15} />
                            新建工作区
                          </button>
                        )}
                        {w && (
                          <button
                            className="primary"
                            onClick={() =>
                              act(
                                () => apply(),
                                "工作区已应用，新会话将使用新版本",
                              )
                            }
                          >
                            发布并应用
                          </button>
                        )}
                      </div>
                      <p>
                        保存只更新草稿。发布并应用后，新版 Agent 会使用整个工作区。
                      </p>
                      {!!d.workspaceBinding?.overrides?.length && (
                        <p>
                          保留 Agent 自定义项 ·{" "}
                          {d.workspaceBinding.overrides.join("、")}
                        </p>
                      )}
                      {w && (
                        <div key={w.id} className="stack">
                          {tab === "子 Agent" ? (
                            <SubagentEditor w={w} act={act} />
                          ) : tab === "MCP" ? (
                            <McpEditor w={w} act={act} />
                          ) : (
                            <DraftEditor
                              w={w}
                              skill={tab === "Skill"}
                              act={act}
                            />
                          )}
                          {tab === "工作区" && (
                            <details>
                              <summary>沙箱工具权限</summary>
                              <SandboxTools w={w} act={act} />
                            </details>
                          )}
                          {tab === "工作区" && (
                            <details>
                              <summary>已发布版本</summary>
                              <Load read={() => w.revisions()}>
                                {(rows) =>
                                  rows.map((r) => (
                                    <div className="row" key={r.version}>
                                      v{r.version} ·{" "}
                                      {new Date(r.createdAt).toLocaleString()}
                                      <button
                                        onClick={() =>
                                          act(
                                            () => apply(r.version),
                                            "已切换工作区版本",
                                          )
                                        }
                                      >
                                        应用此版本
                                      </button>
                                    </div>
                                  ))
                                }
                              </Load>
                            </details>
                          )}
                        </div>
                      )}
                    </>
                  );
                }}
              </Load>
            );
          }}
        </Load>
      )}
    </Window>
  );
}
