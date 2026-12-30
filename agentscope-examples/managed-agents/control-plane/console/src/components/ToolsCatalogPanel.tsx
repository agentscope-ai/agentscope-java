/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import React, { useEffect, useId, useMemo, useState } from 'react';
import { builtinToolsetIssue, getAgent, type AgentDefinition, type AgentToolset } from '../api/agents';
import {
  BuiltinToolInfo,
  type BuiltinConfigChange,
  McpCatalogEntry,
  McpServerConfig,
  ToolPermissionType,
  builtinConfigChanges,
  managedFileStatus,
  computeEnabledBuiltins,
  computeToolPolicies,
  fetchBuiltinCatalog,
  fetchMcpCatalog,
  installMcpServer,
  saveBuiltinChanges,
} from '../api/tools';

interface Props {
  agentId: string;
  onSaved: () => void;
  allowMcp?: boolean;
}

type Tab = 'builtin' | 'mcp';

function tabStyle(active: boolean): React.CSSProperties {
  return {
    background: 'transparent', border: 'none',
    borderBottom: `2px solid ${active ? '#6366f1' : 'transparent'}`,
    padding: '10px 16px', cursor: 'pointer',
    fontSize: '0.88rem', color: active ? '#0f172a' : '#64748b',
    fontWeight: active ? 600 : 500, marginBottom: -1,
  };
}

const S: Record<string, React.CSSProperties> = {
  root: { display: 'flex', flexDirection: 'column', height: '100%', minHeight: 0 },
  tabs: {
    display: 'flex', gap: 4, padding: '12px 20px 0', borderBottom: '1px solid #e2e8f0',
    background: '#ffffff',
  },
  body: { flex: 1, overflow: 'auto', padding: 20, background: '#f8fafc' },
  groupHeader: {
    fontSize: '0.74rem', fontWeight: 700, color: '#94a3b8',
    textTransform: 'uppercase', letterSpacing: '0.1em',
    marginTop: 8, marginBottom: 6,
  },
  row: {
    display: 'flex', alignItems: 'flex-start', gap: 12,
    background: '#ffffff', border: '1px solid #e2e8f0', borderRadius: 10,
    padding: '12px 14px', marginBottom: 8,
  },
  cb: { marginTop: 4, width: 'auto', flexShrink: 0, alignSelf: 'flex-start' },
  rowName: { fontWeight: 600, color: '#0f172a', fontSize: '0.9rem' },
  rowDesc: { color: '#64748b', fontSize: '0.82rem', marginTop: 2, lineHeight: 1.45 },
  addBtn: {
    marginLeft: 'auto', flexShrink: 0,
    padding: '6px 14px', borderRadius: 7, border: '1px solid #c7d2fe',
    background: '#eef2ff', color: '#4338ca',
    fontSize: '0.78rem', fontWeight: 600, cursor: 'pointer',
  },
  installedTag: {
    marginLeft: 'auto', flexShrink: 0,
    padding: '4px 10px', borderRadius: 999, fontSize: '0.7rem', fontWeight: 600,
    background: '#dcfce7', color: '#166534', border: '1px solid #bbf7d0',
    textTransform: 'uppercase', letterSpacing: '0.04em',
  },
  footer: {
    padding: '12px 20px', borderTop: '1px solid #e2e8f0',
    background: '#ffffff', display: 'flex', alignItems: 'center', gap: 12,
  },
  status: { fontSize: '0.82rem', color: '#64748b', flex: 1 },
  saveBtn: {
    padding: '8px 18px', background: 'linear-gradient(135deg,#6366f1 0%,#8b5cf6 100%)',
    color: '#ffffff', border: 'none', borderRadius: 8, cursor: 'pointer',
    fontSize: '0.86rem', fontWeight: 600,
  },
  saveBtnDisabled: { background: '#e2e8f0', color: '#94a3b8', cursor: 'not-allowed' },
  err: { color: '#dc2626', fontSize: '0.82rem' },
  formOverlay: {
    position: 'absolute', inset: 0, background: 'rgba(15,23,42,0.45)',
    display: 'flex', alignItems: 'center', justifyContent: 'center', zIndex: 90,
  },
  formCard: {
    background: '#ffffff', borderRadius: 12, width: 'min(520px, 92vw)',
    maxHeight: '85vh', overflow: 'auto', padding: '20px 22px',
    boxShadow: '0 24px 60px rgba(15,23,42,0.3)',
  },
  formLabel: {
    display: 'block', fontSize: '0.78rem', fontWeight: 600, color: '#334155',
    marginTop: 12, marginBottom: 4,
  },
  formInput: {
    width: '100%', boxSizing: 'border-box',
    padding: '8px 11px', border: '1px solid #cbd5e1', borderRadius: 7,
    fontSize: '0.86rem', outline: 'none',
    fontFamily: 'ui-monospace, SFMono-Regular, Menlo, monospace',
  },
};

export default function ToolsCatalogPanel({ agentId, onSaved, allowMcp = true }: Props) {
  const [tab, setTab] = useState<Tab>('builtin');
  const activeTab = allowMcp ? tab : 'builtin';
  return (
    <div style={S.root}>
      <div style={S.tabs}>
        <button style={tabStyle(tab === 'builtin')} onClick={() => setTab('builtin')}>
          Built-in tools
        </button>
        {allowMcp && <button style={tabStyle(activeTab === 'mcp')} onClick={() => setTab('mcp')}>
          MCP servers
        </button>}
      </div>
      {activeTab === 'builtin' ? (
        <BuiltinTab agentId={agentId} onSaved={onSaved} />
      ) : (
        <McpTab agentId={agentId} onSaved={onSaved} />
      )}
    </div>
  );
}

function BuiltinTab({ agentId, onSaved }: { agentId: string; onSaved: () => void }) {
  const [catalog, setCatalog] = useState<BuiltinToolInfo[]>([]);
  const [snapshot, setSnapshot] = useState<AgentDefinition>();
  const [loading, setLoading] = useState(true);
  const [err, setErr] = useState<string | null>(null);
  useEffect(() => {
    let cancelled = false;
    setLoading(true); setErr(null);
    Promise.all([fetchBuiltinCatalog(agentId), getAgent(agentId)])
      .then(([cat, agent]) => {
        if (cancelled) return;
        setCatalog(cat);
        setSnapshot(agent);
      })
      .catch(e => { if (!cancelled) setErr(e instanceof Error ? e.message : 'Failed'); })
      .finally(() => { if (!cancelled) setLoading(false); });
    return () => { cancelled = true; };
  }, [agentId]);

  if (err) return <div role="alert" style={S.err}>{err}</div>;
  if (loading || snapshot?.id !== agentId) return <div style={S.body}>Loading…</div>;
  return <BuiltinToolForm key={snapshot.version} catalog={catalog} tools={snapshot.tools}
    onSave={async updates => {
      setSnapshot(await saveBuiltinChanges(snapshot, updates));
      onSaved();
    }} />;
}

export function BuiltinToolForm({ catalog, tools, onSave, workspaceDraft = false }: {
  catalog: BuiltinToolInfo[];
  tools?: AgentToolset[];
  onSave: (updates: BuiltinConfigChange[]) => void | Promise<void>;
  workspaceDraft?: boolean;
}) {
  const descriptionPrefix = useId();
  const [enabled, setEnabled] = useState(() => computeEnabledBuiltins(catalog, tools));
  const [policies, setPolicies] = useState(() => computeToolPolicies(catalog, tools));
  const [saving, setSaving] = useState(false);
  const [err, setErr] = useState('');
  const updates = builtinConfigChanges(catalog, tools, enabled, policies);
  const dirty = updates.length > 0;

  function toggle(id: string) {
    const next = new Set(enabled);
    if (next.has(id)) next.delete(id);
    else next.add(id);
    setEnabled(next);
  }

  async function save() {
    if (!dirty || saving) return;
    setSaving(true);
    setErr('');
    try {
      await onSave(updates);
    } catch (e: unknown) {
      setErr(e instanceof Error ? e.message : 'Save failed');
    } finally {
      setSaving(false);
    }
  }

  const groups = useMemo(() => {
    const out = new Map<string, BuiltinToolInfo[]>();
    for (const b of catalog) {
      const g = b.group ?? 'other';
      if (!out.has(g)) out.set(g, []);
      out.get(g)!.push(b);
    }
    return out;
  }, [catalog]);

  const policySelectStyle: React.CSSProperties = {
    fontSize: '0.74rem',
    border: '1px solid #cbd5e1',
    borderRadius: 6,
    padding: '4px 8px',
    color: '#475569',
    background: '#ffffff',
    width: 'auto',
    flexShrink: 0,
  };

  const issue = builtinToolsetIssue(tools);
  if (issue) return <p role="alert">{workspaceDraft ? '检测到重复的 agent_toolset。请修复重复组后再编辑工具。' : issue}</p>;

  return (
    <>
      <div style={S.body}>
        {err && <div style={S.err}>{err}</div>}
        {Array.from(groups.entries()).map(([group, items]) => (
          <div key={group}>
            <div style={S.groupHeader}>{group}</div>
            {items.map(b => (
              <div key={b.id} style={S.row}>
                <label style={{ display: 'flex', gap: 12, flex: 1, minWidth: 0 }}>
                  <input
                    type="checkbox"
                    aria-label={b.requiresExplicitEnable ? b.id : undefined}
                    aria-describedby={b.requiresExplicitEnable ? `${descriptionPrefix}-${b.id}` : undefined}
                    disabled={saving}
                    checked={enabled.has(b.id)}
                    onChange={() => toggle(b.id)}
                    style={S.cb}
                  />
                  <div style={{ flex: 1, minWidth: 0 }}>
                    <div style={S.rowName}>{b.id}</div>
                    <div id={b.requiresExplicitEnable ? `${descriptionPrefix}-${b.id}` : undefined}>
                      {b.requiresExplicitEnable && <div style={S.rowDesc}>{workspaceDraft ? 'Managed（已保存）' : 'Managed (saved)'} · {managedFileStatus(b, tools, workspaceDraft ? 'zh' : 'en')}</div>}
                      {b.description && <div style={S.rowDesc}>{b.description}</div>}
                    </div>
                  </div>
                </label>
                <select
                  aria-label={workspaceDraft ? b.id + ' 权限' : `Permission for ${b.id}`}
                  style={policySelectStyle}
                  value={policies.get(b.id) ?? 'always_allow'}
                  disabled={saving || !enabled.has(b.id)}
                  onChange={e => setPolicies(new Map(policies).set(b.id, e.target.value as ToolPermissionType))}
                  title={workspaceDraft ? '拒绝会阻止工具执行' : 'Auto runs immediately. Ask requires approval. Deny blocks execution.'}
                >
                  <option value="always_allow">{workspaceDraft ? '允许调用' : 'Auto'}</option>
                  <option value="always_ask">{workspaceDraft ? '每次询问' : 'Ask'}</option>
                  <option value="deny">{workspaceDraft ? '拒绝调用' : 'Deny'}</option>
                </select>
              </div>
            ))}
          </div>
        ))}
      </div>
      <div style={S.footer}>
        <span style={S.status}>
          {workspaceDraft ? `已配置启用 ${enabled.size} / ${catalog.length}` : `${enabled.size} of ${catalog.length} configured on`}
          {dirty && (workspaceDraft ? ' · 待保存' : ' — unsaved')}
        </span>
        <button
          style={{ ...S.saveBtn, ...((!dirty || saving) ? S.saveBtnDisabled : {}) }}
          type="button"
          onClick={save}
          disabled={!dirty || saving}
        >
          {workspaceDraft ? '保存工具权限' : saving ? 'Saving…' : 'Save'}
        </button>
      </div>
    </>
  );
}

function McpTab({ agentId, onSaved }: { agentId: string; onSaved: () => void }) {
  const [catalog, setCatalog] = useState<McpCatalogEntry[]>([]);
  const [snapshot, setSnapshot] = useState<AgentDefinition>();
  const [loading, setLoading] = useState(true);
  const [err, setErr] = useState<string | null>(null);
  const [adding, setAdding] = useState<McpCatalogEntry | null>(null);

  useEffect(() => {
    let cancelled = false;
    setLoading(true); setErr(null);
    Promise.all([fetchMcpCatalog(agentId), getAgent(agentId)])
      .then(([cat, agent]) => {
        if (cancelled) return;
        setCatalog(cat);
        setSnapshot(agent);
      })
      .catch(e => { if (!cancelled) setErr(e instanceof Error ? e.message : 'Failed'); })
      .finally(() => { if (!cancelled) setLoading(false); });
    return () => { cancelled = true; };
  }, [agentId]);

  async function install(name: string, server: McpServerConfig) {
    if (!snapshot) throw new Error('Reload the Agent definition before adding a server.');
    setSnapshot(await installMcpServer(agentId, name, server, snapshot));
    setAdding(null);
    onSaved();
  }

  const installed = new Set(snapshot?.mcpServers?.map(s => s.name));
  return (
    <>
      <div style={S.body}>
        {loading && <div style={{ color: '#64748b' }}>Loading…</div>}
        {err && <div style={S.err}>{err}</div>}
        {!loading && catalog.length === 0 && (
          <div style={{ color: '#94a3b8', padding: 24, textAlign: 'center' }}>
            No MCP servers in the catalog. Add servers via Agent body <code>mcpServers</code>.
          </div>
        )}
        {catalog.map(entry => {
          const isInstalled = installed.has(entry.id);
          return (
            <div key={entry.id} style={S.row}>
              <div style={{ flex: 1, minWidth: 0 }}>
                <div style={S.rowName}>{entry.name}</div>
                {entry.description && <div style={S.rowDesc}>{entry.description}</div>}
                {entry.docsUrl && (
                  <a
                    href={entry.docsUrl}
                    target="_blank"
                    rel="noreferrer"
                    style={{ fontSize: '0.78rem', color: '#4338ca', marginTop: 4, display: 'inline-block' }}
                  >
                    docs ↗
                  </a>
                )}
              </div>
              {isInstalled ? (
                <span style={S.installedTag}>installed</span>
              ) : (
                <button style={S.addBtn} onClick={() => setAdding(entry)}>+ Add</button>
              )}
            </div>
          );
        })}
      </div>
      {adding && (
        <McpAddForm
          entry={adding}
          existingNames={installed}
          onCancel={() => setAdding(null)}
          onSubmit={install}
        />
      )}
    </>
  );
}

interface AddFormProps {
  entry: McpCatalogEntry;
  existingNames: Set<string>;
  onCancel: () => void;
  onSubmit: (name: string, server: McpServerConfig) => Promise<void>;
}

function McpAddForm({ entry, existingNames, onCancel, onSubmit }: AddFormProps) {
  const [name, setName] = useState(entry.id);
  const [envValues, setEnvValues] = useState<Record<string, string>>(() => {
    const out: Record<string, string> = {};
    for (const k of entry.requiredEnv ?? []) out[k] = '';
    return out;
  });
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  async function submit() {
    if (!name.trim()) { setErr('Name is required'); return; }
    if (existingNames.has(name.trim())) { setErr('That name is already in use'); return; }
    setBusy(true); setErr(null);
    try {
      const server: McpServerConfig = {
        transport: entry.transport,
      };
      if (entry.url) server.url = entry.url;
      if (entry.command) server.command = entry.command;
      if (entry.args && entry.args.length > 0) server.args = entry.args;
      if (entry.headers) server.headers = { ...entry.headers };
      if (entry.queryParams) server.queryParams = { ...entry.queryParams };
      if (entry.env) server.env = { ...entry.env };
      if (Object.keys(envValues).length > 0) {
        server.env = { ...(server.env ?? {}), ...envValues };
      }
      await onSubmit(name.trim(), server);
    } catch (e: unknown) {
      setErr(e instanceof Error ? e.message : 'Add failed');
    } finally {
      setBusy(false);
    }
  }

  return (
    <div style={S.formOverlay} onClick={onCancel}>
      <div style={S.formCard} onClick={e => e.stopPropagation()}>
        <div style={{ fontSize: '1.02rem', fontWeight: 600, color: '#0f172a' }}>
          Add MCP server: {entry.name}
        </div>
        <div style={{ fontSize: '0.82rem', color: '#64748b', marginTop: 4 }}>
          Transport: <b>{entry.transport}</b>
          {entry.url && <> &middot; URL: <code>{entry.url}</code></>}
        </div>

        <label style={S.formLabel}>Server name (key in Agent mcpServers)</label>
        <input
          style={S.formInput}
          value={name}
          onChange={e => setName(e.target.value)}
          disabled={busy}
          placeholder="e.g. amap"
        />

        {(entry.requiredEnv ?? []).length > 0 && (
          <>
            <div style={{ ...S.formLabel, marginTop: 18 }}>Environment variables</div>
            <div style={{ fontSize: '0.78rem', color: '#64748b', marginBottom: 6 }}>
              Leave blank to use the process environment (recommended for secrets).
            </div>
            {(entry.requiredEnv ?? []).map(envKey => (
              <div key={envKey} style={{ marginBottom: 8 }}>
                <label style={{ fontSize: '0.78rem', color: '#475569', fontFamily: 'ui-monospace, monospace' }}>
                  {envKey}
                </label>
                <input
                  style={S.formInput}
                  type="text"
                  value={envValues[envKey] ?? ''}
                  onChange={e => setEnvValues(prev => ({ ...prev, [envKey]: e.target.value }))}
                  placeholder={`$${envKey}`}
                  disabled={busy}
                />
              </div>
            ))}
          </>
        )}

        {err && <div style={{ marginTop: 12, ...S.err }}>{err}</div>}

        <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8, marginTop: 18 }}>
          <button
            onClick={onCancel}
            disabled={busy}
            style={{
              padding: '7px 14px', border: '1px solid #cbd5e1', background: '#ffffff',
              color: '#475569', borderRadius: 7, cursor: busy ? 'not-allowed' : 'pointer',
              fontSize: '0.86rem', fontWeight: 500,
            }}
          >
            Cancel
          </button>
          <button
            onClick={submit}
            disabled={busy || !name.trim()}
            style={{
              padding: '7px 18px', border: 'none', borderRadius: 7,
              background: 'linear-gradient(135deg,#6366f1 0%,#8b5cf6 100%)',
              color: '#ffffff', cursor: busy ? 'not-allowed' : 'pointer',
              fontSize: '0.86rem', fontWeight: 600,
              opacity: busy || !name.trim() ? 0.6 : 1,
            }}
          >
            {busy ? 'Adding…' : 'Add server'}
          </button>
        </div>
      </div>
    </div>
  );
}
