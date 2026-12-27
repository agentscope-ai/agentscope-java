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

import React, { useCallback, useEffect, useState } from 'react';
import {
  SubagentInfo,
  SubagentUpsertRequest,
  listSubagents,
  upsertSubagent,
  createFromAgent,
  deleteSubagent,
} from '../api/subagents';
import { AgentDefinition, listAgents } from '../api/agents';
import { useControlPlaneScope } from '../app/ScopeContext';
import {
  listWorkspaceResourceSubagents,
  upsertWorkspaceResourceSubagent,
  deleteWorkspaceResourceSubagent,
} from '../api/workspaces';

type Target = { agentId: string; workspaceId?: never } | { workspaceId: string; agentId?: never };

type Props = Target & {
  onChanged?: () => void;
  readOnly?: boolean;
}

const S: Record<string, React.CSSProperties> = {
  root: {
    flex: 1, display: 'flex', flexDirection: 'column', minWidth: 0, minHeight: 0,
    background: '#ffffff',
  },
  header: {
    padding: '14px 20px', borderBottom: '1px solid #e2e8f0',
    display: 'flex', alignItems: 'center', gap: 10, flexShrink: 0,
  },
  title: {
    flex: 1, fontSize: '0.78rem', color: '#94a3b8', fontWeight: 700,
    textTransform: 'uppercase' as const, letterSpacing: '0.1em',
  },
  btn: {
    padding: '7px 14px', background: '#f8fafc', border: '1px solid #e2e8f0',
    color: '#475569', borderRadius: 8, cursor: 'pointer', fontSize: '0.82rem', fontWeight: 500,
  },
  primaryBtn: {
    padding: '7px 14px',
    background: 'linear-gradient(135deg,#6366f1 0%,#8b5cf6 100%)',
    color: '#ffffff', border: 'none', borderRadius: 8, cursor: 'pointer',
    fontSize: '0.82rem', fontWeight: 600,
    boxShadow: '0 1px 3px rgba(99,102,241,0.3)',
  },
  dangerBtn: {
    padding: '7px 14px', background: '#ffffff', color: '#dc2626',
    border: '1px solid #fca5a5', borderRadius: 8, cursor: 'pointer',
    fontSize: '0.82rem', fontWeight: 500,
  },
  scroll: { flex: 1, overflowY: 'auto' as const, padding: '12px 16px' },
  card: {
    background: '#ffffff', border: '1px solid #e2e8f0', borderRadius: 12,
    padding: '16px 20px', marginBottom: 10, cursor: 'pointer',
    boxShadow: '0 1px 2px rgba(15,23,42,0.04)',
  },
  cardActive: { borderColor: '#818cf8', background: '#eef2ff' },
  cardName: { fontWeight: 600, fontSize: '0.95rem', color: '#1e293b' },
  cardDesc: { fontSize: '0.85rem', color: '#64748b', marginTop: 4 },
  badge: {
    display: 'inline-block', padding: '2px 8px', borderRadius: 6,
    fontSize: '0.75rem', fontWeight: 600, marginLeft: 8,
  },
  badgeShared: { background: '#dbeafe', color: '#2563eb' },
  badgeIsolated: { background: '#f1f5f9', color: '#64748b' },
  badgeModel: { background: '#fef3c7', color: '#92400e' },
  empty: { padding: 40, textAlign: 'center' as const, color: '#94a3b8', fontSize: '0.92rem' },
  err: { padding: 14, color: '#dc2626', fontSize: '0.88rem' },
  fieldLabel: {
    display: 'block', fontSize: '0.85rem', fontWeight: 500,
    color: '#475569', marginBottom: 6,
  },
  input: {
    width: '100%', boxSizing: 'border-box' as const, padding: '10px 12px',
    background: '#ffffff', border: '1px solid #cbd5e1', borderRadius: 8,
    color: '#0f172a', fontSize: '0.92rem',
  },
  textarea: {
    width: '100%', boxSizing: 'border-box' as const, padding: '10px 12px',
    background: '#ffffff', border: '1px solid #cbd5e1', borderRadius: 8,
    color: '#0f172a', fontSize: '0.92rem', lineHeight: 1.55,
    minHeight: 100, resize: 'vertical' as const,
  },
  row: { marginBottom: 14 },
  formActions: { display: 'flex', gap: 10, marginTop: 18 },
  overlay: {
    position: 'fixed' as const, inset: 0, background: 'rgba(15,23,42,0.4)',
    display: 'flex', alignItems: 'center', justifyContent: 'center', zIndex: 1000,
  },
  dialog: {
    background: '#ffffff', borderRadius: 14, padding: '24px 28px',
    width: 480, maxHeight: '80vh', display: 'flex', flexDirection: 'column' as const,
    boxShadow: '0 10px 40px rgba(15,23,42,0.2)',
  },
  dialogTitle: { fontSize: '1.05rem', fontWeight: 700, color: '#1e293b', marginBottom: 16 },
  searchInput: {
    width: '100%', boxSizing: 'border-box' as const, padding: '10px 14px',
    background: '#f8fafc', border: '1px solid #e2e8f0', borderRadius: 9,
    fontSize: '0.92rem', marginBottom: 12,
  },
  dialogList: { flex: 1, overflowY: 'auto' as const, maxHeight: 320 },
  agentRow: {
    padding: '12px 14px', borderRadius: 9, cursor: 'pointer',
    border: '1px solid transparent', marginBottom: 4,
  },
  agentRowHover: { background: '#f8fafc', borderColor: '#e2e8f0' },
  agentName: { fontWeight: 600, fontSize: '0.92rem', color: '#1e293b' },
  agentDesc: { fontSize: '0.82rem', color: '#64748b', marginTop: 2 },
  status: { fontSize: '0.82rem', marginTop: 6 },
  ok: { color: '#059669' },
  errText: { color: '#dc2626' },
  inlineRow: { display: 'flex', gap: 12 },
  inlineField: { flex: 1 },
  radio: { display: 'flex', gap: 16, alignItems: 'center' },
  radioLabel: { display: 'flex', alignItems: 'center', gap: 4, fontSize: '0.9rem', color: '#334155', cursor: 'pointer' },
};

type View = 'list' | 'edit' | 'picker';

interface FormState {
  name: string;
  description: string;
  model: string;
  maxIters: string;
  tools: string;
  workspaceMode: 'isolated' | 'shared';
  workspacePath: string;
  inlineBody: string;
}

function emptyForm(): FormState {
  return { name: '', description: '', model: '', maxIters: '', tools: '', workspaceMode: 'isolated', workspacePath: '', inlineBody: '' };
}

function grantText(tools?: string[]): string {
  return tools?.length === 0 ? '[]' : tools?.join(', ') ?? '';
}

function formFromInfo(info: SubagentInfo): FormState {
  return {
    name: info.name,
    description: info.description,
    model: info.model ?? '',
    maxIters: info.maxIters != null ? String(info.maxIters) : '',
    tools: grantText(info.tools),
    workspaceMode: info.workspaceMode,
    workspacePath: info.workspacePath ?? '',
    inlineBody: info.inlineBody ?? '',
  };
}

export default function SubagentPanel(props: Props) {
  return <SubagentEditor key={props.workspaceId ?? props.agentId} {...props} />;
}

function SubagentEditor({ agentId, workspaceId, onChanged, readOnly = false }: Props) {
  const { tenant, namespace } = useControlPlaneScope();
  const [view, setView] = useState<View>('list');
  const [items, setItems] = useState<SubagentInfo[]>([]);
  const [err, setErr] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);

  const [form, setForm] = useState<FormState>(emptyForm());
  const [editing, setEditing] = useState<SubagentInfo>();
  const isNew = editing === undefined;
  const [saving, setSaving] = useState(false);
  const [formErr, setFormErr] = useState<string | null>(null);
  const [formOk, setFormOk] = useState(false);

  const [agents, setAgents] = useState<AgentDefinition[]>([]);
  const [search, setSearch] = useState('');
  const [pickerLoading, setPickerLoading] = useState(false);

  const reload = useCallback(async () => {
    setLoading(true);
    setItems([]);
    setErr(null);
    try {
      const list = workspaceId !== undefined ? await listWorkspaceResourceSubagents(workspaceId) : await listSubagents(agentId);
      setItems(list);
    } catch (e: unknown) {
      setErr(e instanceof Error ? e.message : 'Failed to load subagents');
    } finally {
      setLoading(false);
    }
  }, [agentId, workspaceId]);

  useEffect(() => { reload(); }, [reload]);

  function handleNew() {
    setForm(emptyForm());
    setEditing(undefined);
    setFormErr(null);
    setFormOk(false);
    setView('edit');
  }

  function handleEdit(info: SubagentInfo) {
    if (info.parseError || !info.revision) {
      setErr(info.parseError || 'Missing subagent revision. Reload before editing.');
      return;
    }
    setForm(formFromInfo(info));
    setEditing(info);
    setFormErr(null);
    setFormOk(false);
    setView('edit');
  }

  async function handleSave() {
    if (!form.description.trim()) {
      setFormErr('Description is required');
      return;
    }
    const nameVal = form.name.trim();
    if (!nameVal) {
      setFormErr('Name is required');
      return;
    }
    if (isNew && items.some(item => item.name === nameVal)) {
      setFormErr('A subagent with this name already exists. Open it to edit or choose another name.');
      return;
    }
    setSaving(true);
    setFormErr(null);
    setFormOk(false);
    try {
      const text = form.tools.trim();
      let grants = editing?.tools;
      if (text !== grantText(grants)) {
        if (!text) grants = undefined;
        else if (text === '[]') grants = [];
        else grants = text.split(',').map(tool => tool.trim()).filter(Boolean);
      }
      const maxIters = form.maxIters.trim() ? Number(form.maxIters) : undefined;
      if (maxIters !== undefined && !Number.isSafeInteger(maxIters))
        throw new Error('Max iterations must be an integer. Use raw Markdown to save an unfinished value.');
      const req: SubagentUpsertRequest = {
        createOnly: isNew,
        expectedRevision: editing?.revision,
        description: form.description.trim(),
        model: form.model.trim() || undefined,
        maxIters,
        tools: grants,
        workspaceMode: form.workspaceMode,
        workspacePath: form.workspaceMode === 'isolated' ? form.workspacePath.trim()
          : editing?.workspaceMode === 'shared' ? editing.workspacePath ?? '' : '',
        inlineBody: isNew && !form.inlineBody ? undefined : form.inlineBody,
      };
      const saved: SubagentInfo = workspaceId !== undefined
        ? await upsertWorkspaceResourceSubagent(workspaceId, nameVal, req)
        : await upsertSubagent(agentId, nameVal, req);
      if (!saved.revision) throw new Error('Missing saved subagent revision. Go back and reopen it.');
      setEditing(saved);
      setForm(formFromInfo(saved));
      setFormOk(true);
      await onChanged?.();
    } catch (e: unknown) {
      setFormErr(e instanceof Error ? e.message : 'Save failed');
    } finally {
      setSaving(false);
    }
  }

  async function handleDelete() {
    if (!editing?.revision || !window.confirm(`Delete subagent "${form.name}"?`)) return;
    setSaving(true);
    setFormOk(false);
    setFormErr(null);
    try {
      if (workspaceId !== undefined) await deleteWorkspaceResourceSubagent(workspaceId, editing.name, editing.revision);
      else await deleteSubagent(agentId, editing.name, editing.revision);
      setView('list');
      await reload();
      await onChanged?.();
    } catch (e: unknown) {
      setFormErr(e instanceof Error ? e.message : 'Delete failed');
    } finally {
      setSaving(false);
    }
  }

  useEffect(() => {
    if (view !== 'picker') return;
    let active = true;
    listAgents(tenant, namespace).then(all => {
      if (active) setAgents(all.filter(a => a.id !== agentId));
    }).catch(e => {
      if (active) {
        setErr(e instanceof Error ? e.message : 'Failed to list agents');
        setView('list');
      }
    }).finally(() => {
      if (active) setPickerLoading(false);
    });
    return () => { active = false; };
  }, [agentId, tenant, namespace, view]);

  function openPicker() {
    setAgents([]);
    setPickerLoading(true);
    setSearch('');
    setView('picker');
  }

  async function pickAgent(agent: AgentDefinition) {
    if (agentId === undefined) return;
    setView('list');
    try {
      await createFromAgent(agentId, agent.id);
      await reload();
      await onChanged?.();
    } catch (e: unknown) {
      setErr(e instanceof Error ? e.message : 'Failed to add subagent');
    }
  }

  const filteredAgents = agents.filter(a => {
    const q = search.toLowerCase();
    return !q || a.name.toLowerCase().includes(q) || (a.description ?? '').toLowerCase().includes(q);
  });

  if (view === 'picker') {
    return (
      <div style={S.root}>
        <div style={S.overlay} onClick={() => setView('list')}>
          <div style={S.dialog} onClick={e => e.stopPropagation()}>
            <div style={S.dialogTitle}>Add subagent from existing agent</div>
            <input
              style={S.searchInput}
              placeholder="Search agents..."
              value={search}
              onChange={e => setSearch(e.target.value)}
              autoFocus
            />
            <div style={S.dialogList}>
              {pickerLoading && <div style={S.empty}>Loading…</div>}
              {!pickerLoading && filteredAgents.length === 0 && (
                <div style={S.empty}>No agents found</div>
              )}
              {filteredAgents.map(a => (
                <AgentPickerRow key={a.id} agent={a} onPick={pickAgent} />
              ))}
            </div>
            <div style={{ marginTop: 12, textAlign: 'right' }}>
              <button style={S.btn} onClick={() => setView('list')}>Cancel</button>
            </div>
          </div>
        </div>
      </div>
    );
  }

  if (view === 'edit') {
    return (
      <div style={S.root}>
        <div style={S.header}>
          <button style={S.btn} disabled={saving} onClick={() => { setView('list'); void reload(); }}>← Back</button>
          <span style={S.title}>{isNew ? 'New subagent' : `Edit: ${form.name}`}</span>
        </div>
        <fieldset disabled={readOnly || saving} style={{ ...S.scroll, border: 0, margin: 0 }}>
          <div style={S.row}>
            <label style={S.fieldLabel}>Name *</label>
            <input
              style={S.input}
              value={form.name}
              onChange={e => setForm({ ...form, name: e.target.value })}
              disabled={!isNew}
              placeholder="e.g. code-reviewer"
            />
          </div>
          <div style={S.row}>
            <label style={S.fieldLabel}>Description *</label>
            <input
              style={S.input}
              value={form.description}
              onChange={e => setForm({ ...form, description: e.target.value })}
              placeholder="What this subagent does — used by the orchestrator to decide when to delegate"
            />
          </div>
          <div style={{ ...S.row, ...S.inlineRow }}>
            <div style={S.inlineField}>
              <label style={S.fieldLabel}>Model</label>
              <input
                style={S.input}
                value={form.model}
                onChange={e => setForm({ ...form, model: e.target.value })}
                placeholder="e.g. qwen3-max (inherit if blank)"
              />
            </div>
            <div style={S.inlineField}>
              <label style={S.fieldLabel}>Max iterations</label>
              <input
                style={S.input}
                type="number"
                value={form.maxIters}
                onChange={e => setForm({ ...form, maxIters: e.target.value })}
                placeholder="10"
              />
            </div>
          </div>
          <div style={S.row}>
            <label style={S.fieldLabel}>Tools (comma-separated)</label>
            <input
              style={S.input}
              value={form.tools}
              onChange={e => setForm({ ...form, tools: e.target.value })}
              aria-label="Tools (comma-separated)"
              placeholder="e.g. read_file, grep"
            />
          </div>
          <div style={S.row}>
            <label style={S.fieldLabel}>Workspace mode</label>
            <div style={S.radio}>
              <label style={S.radioLabel}>
                <input
                  type="radio"
                  checked={form.workspaceMode === 'isolated'}
                  onChange={() => setForm({ ...form, workspaceMode: 'isolated' })}
                /> Isolated
              </label>
              <label style={S.radioLabel}>
                <input
                  type="radio"
                  checked={form.workspaceMode === 'shared'}
                  onChange={() => setForm({ ...form, workspaceMode: 'shared' })}
                /> Shared (with parent)
              </label>
            </div>
          </div>
          <p style={{ fontSize: 12, color: '#64748b' }}>Managed subagents inherit ordinary tools when Tools is blank. Enter [] to grant no business tools. Workspace file tools require an explicit grant from both parent and child.</p>
          <p style={{ fontSize: 12, color: '#64748b' }}>Hosted Codex and Qoder require Shared workspace mode. Codex inherits the parent permissions and does not accept per-subagent tool or iteration limits. Qoder uses the parent tool policy for an empty list. It accepts native tool names and maps max iterations to max turns. Managed runtimes also support isolated workspaces.</p>
          {form.workspaceMode === 'isolated' && (workspaceId === undefined || editing?.workspacePath) && (
            <div style={S.row}>
              <label style={S.fieldLabel}>Workspace path (optional)</label>
              <input
                style={S.input}
                value={form.workspacePath}
                onChange={e => setForm({ ...form, workspacePath: e.target.value })}
                placeholder="Leave blank to create a separate workspace automatically"
              />
            </div>
          )}
          <div style={S.row}>
            <label style={S.fieldLabel}>Subagent instructions</label>
            <textarea
              style={S.textarea}
              value={form.inlineBody}
              onChange={e => setForm({ ...form, inlineBody: e.target.value })}
              placeholder="Optional system prompt for this subagent. Not used when workspace path is set."
            />
          </div>
          {editing?.diagnostics?.map(d => <p role="alert" key={d.field}>Managed · {d.path} ({d.field}) · {d.message}</p>)}
          {formErr && <div style={{ ...S.status, ...S.errText }}>{formErr}</div>}
          {formOk && <div style={{ ...S.status, ...S.ok }}>Saved</div>}
          {!readOnly && (
            <div style={S.formActions}>
              <button style={S.primaryBtn} onClick={handleSave} disabled={saving}>
                {saving ? 'Saving…' : 'Save'}
              </button>
              {!isNew && (
                <button style={S.dangerBtn} onClick={handleDelete}>Delete</button>
              )}
            </div>
          )}
        </fieldset>
      </div>
    );
  }

  // list view
  return (
    <div style={S.root}>
      <div style={S.header}>
        <span style={S.title}>Subagents</span>
        {!readOnly && (
          <>
            {agentId !== undefined && <button style={S.btn} disabled={loading || !!err} onClick={openPicker}>+ From agent</button>}
            <button style={S.primaryBtn} disabled={loading || !!err} onClick={handleNew}>+ New</button>
          </>
        )}
      </div>
      <div style={S.scroll}>
        {err && <div role="alert" style={S.err}>{err} <button style={S.btn} onClick={reload}>Reload subagents</button></div>}
        {loading && <div style={S.empty}>Loading…</div>}
        {!loading && !err && items.length === 0 && (
          <div style={S.empty}>
            No subagents configured yet.<br />
            Create one or add from an existing agent.
          </div>
        )}
        {items.map(item => (
          <div
            key={item.name}
            style={S.card}
            onClick={() => handleEdit(item)}
          >
            <div>
              <span style={S.cardName}>{item.name}</span>
              <span style={{ ...S.badge, ...(item.workspaceMode === 'shared' ? S.badgeShared : S.badgeIsolated) }}>
                {item.workspaceMode}
              </span>
              {item.model && (
                <span style={{ ...S.badge, ...S.badgeModel }}>{item.model}</span>
              )}
            </div>
            <div style={S.cardDesc}>{item.description}</div>
            {item.diagnostics?.map(d => <p role="alert" key={d.field}>Managed · {d.path} ({d.field}) · {d.message}</p>)}
            {item.tools && item.tools.length > 0 && (
              <div style={{ ...S.cardDesc, fontSize: '0.8rem', marginTop: 6, fontFamily: 'monospace' }}>
                tools: {item.tools.join(', ')}
              </div>
            )}
          </div>
        ))}
      </div>
    </div>
  );
}

function AgentPickerRow({ agent, onPick }: { agent: AgentDefinition; onPick: (a: AgentDefinition) => void }) {
  const [hover, setHover] = useState(false);
  return (
    <div
      style={{ ...S.agentRow, ...(hover ? S.agentRowHover : {}) }}
      onClick={() => onPick(agent)}
      onMouseEnter={() => setHover(true)}
      onMouseLeave={() => setHover(false)}
    >
      <div style={S.agentName}>{agent.name}</div>
      {agent.description && <div style={S.agentDesc}>{agent.description}</div>}
    </div>
  );
}
