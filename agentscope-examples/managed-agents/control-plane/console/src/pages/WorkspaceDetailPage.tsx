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

import WorkspacePublications from '../components/WorkspacePublications';
import React, { useEffect, useRef, useState } from 'react';
import { useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import { FileTextDraft } from '@/lib/fileTextDraft';
import { ApiError } from '@/lib/apiClient';
import { getResourceAccess } from '../api/resourceAccess';
import SubagentPanel from '../components/SubagentPanel';
import { useControlPlaneScope } from '../app/ScopeContext';
import {
  browseMarketplaceSkills,
  createMarketplace,
  deleteMarketplace,
  installMarketplaceSkill,
  listMarketplaces,
  Marketplace,
  MarketplaceSkill,
} from '../api/marketplaces';
import {
  deleteWorkspaceResourceSkill,
  fetchBuiltinToolCatalog,
  fetchMcpCatalog,
  getWorkspace,
  getWorkspaceResourceSkill,
  getWorkspaceTools,
  listWorkspaceResourceSkills,
  putWorkspaceResourceSkill,
  putWorkspaceTools,
  readWorkspaceFile,
  writeWorkspaceFile,
  WorkspaceSummary,
  WorkspaceTools,
  BuiltinToolCatalogEntry,
} from '../api/workspaces';
import { builtinConfigChanges, builtinSetting, managedFileStatus, patchBuiltinConfigs } from '../api/tools';
import McpConnectionsEditor from '../components/McpConnectionsEditor';
import { AgentToolset, McpServerSpec } from '../api/agents';
import type { WorkspaceSkillInfo } from '../api/skills';

type Tab = 'agentsmd' | 'skills' | 'tools' | 'subagents';

const card: React.CSSProperties = {
  background: '#fff',
  border: '1px solid #e2e8f0',
  borderRadius: 12,
  padding: 16,
};

export default function WorkspaceDetailPage() {
  const { id = '' } = useParams<{ id: string }>();
  return <WorkspaceDetail key={id} id={id} />;
}

function WorkspaceDetail({ id }: { id: string }) {
  const navigate = useNavigate();
  const scope = useControlPlaneScope();
  const [searchParams, setSearchParams] = useSearchParams();
  const [ws, setWs] = useState<WorkspaceSummary | null>(null);
  const tabParam = searchParams.get('tab');
  const initialTab: Tab =
    tabParam === 'skills' ||
    tabParam === 'tools' ||
    tabParam === 'subagents' ||
    tabParam === 'agentsmd'
      ? tabParam
      : tabParam === 'marketplace' ? 'skills' : 'agentsmd';
  const [tab, setTab] = useState<Tab>(initialTab);
  const [skillView, setSkillView] = useState<'installed' | 'browse' | 'sources'>(tabParam === 'marketplace' ? 'browse' : 'installed');
  const access = useQuery({
    queryKey: ['resource-access', scope.tenant, scope.namespace, 'workspace', id],
    queryFn: () => getResourceAccess(scope.namespace, 'workspace', id),
  });
  const canEdit = access.data?.decisions?.some(d => d.action === 'edit' && d.allowed) === true;
  const [draft, setDraft] = useState<WorkspaceTools>();
  const [toolsLoad, setToolsLoad] = useState(0);
  const [toolsProblem, setToolsProblem] = useState('');
  const tools = draft?.tools ?? [];
  const mcpServers = draft?.mcpServers ?? [];
  const [catalogDraft, setCatalogDraft] = useState<McpServerSpec>();
  const [agentsMd, setAgentsMd] = useState<{ text: FileTextDraft; revision: string | null }>();
  const [agentsBackups, setAgentsBackups] = useState<string[]>([]);
  const [agentsProblem, setAgentsProblem] = useState('');
  const [agentsLoad, setAgentsLoad] = useState(0);
  const [err, setErr] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const [catalog, setCatalog] = useState<BuiltinToolCatalogEntry[]>([]);
  const [mcpCatalog, setMcpCatalog] = useState<Record<string, unknown>[]>([]);
  const [markets, setMarkets] = useState<Marketplace[]>([]);
  const [browse, setBrowse] = useState<MarketplaceSkill[]>([]);
  const [selectedMarket, setSelectedMarket] = useState('');
  const [gitUrl, setGitUrl] = useState('');
  const [mktName, setMktName] = useState('');
  const [nacosAddr, setNacosAddr] = useState('');
  const [nacosSkills, setNacosSkills] = useState('');
  const [skillList, setSkills] = useState<WorkspaceSkillInfo[]>();
  const skills = skillList ?? [];
  const [selectedSkill, setSelectedSkill] = useState<string | null>(null);
  const [skillMd, setSkillMd] = useState<FileTextDraft>();
  const skillRequest = useRef(0);
  const [newSkillName, setNewSkillName] = useState('');
  async function reloadMeta() {
    const w = await getWorkspace(id);
    setWs(w);
  }

  async function reloadSkills() {
    setSkills(await listWorkspaceResourceSkills(id));
  }

  useEffect(() => {
    if (tabParam === 'marketplace') {
      setTab('skills');
      setSkillView('browse');
      setSearchParams(previous => { const next = new URLSearchParams(previous); next.set('tab', 'skills'); return next; }, { replace: true });
      return;
    }
    if (
      tabParam === 'skills' ||
      tabParam === 'tools' ||
      tabParam === 'subagents' ||
        tabParam === 'agentsmd'
    ) {
      setTab(tabParam);
    }
  }, [tabParam]);

  useEffect(() => {
    if (!id) return;
    reloadMeta().catch(e => setErr(e.message));
    fetchBuiltinToolCatalog().then(setCatalog).catch(() => undefined);
    fetchMcpCatalog().then(setMcpCatalog).catch(() => undefined);
    listMarketplaces().then(setMarkets).catch(() => undefined);
    reloadSkills().catch(e => setErr(e.message));
  }, [id]);

  useEffect(() => {
    let active = true;
    readWorkspaceFile(id, 'AGENTS.md')
      .then(file => { if (active) setAgentsMd({ text: FileTextDraft.from(file.content), revision: file.revision }); })
      .catch(e => { if (active) setAgentsProblem(e.message); });
    return () => { active = false; };
  }, [id, agentsLoad]);

  useEffect(() => {
    let active = true;
    getWorkspaceTools(id).then(next => {
      if (active) setDraft(next);
    }).catch(e => { if (active) setToolsProblem(e.message); });
    return () => { active = false; };
  }, [id, toolsLoad]);

  function reloadTools() {
    setDraft(undefined);
    setCatalogDraft(undefined);
    setToolsProblem('');
    setToolsLoad(n => n + 1);
  }

  function reloadAgentsMd() {
    if (agentsMd) {
      const backup = agentsMd.text.serialize();
      setAgentsBackups(previous => previous.includes(backup) ? previous : [...previous, backup]);
    }
    setAgentsMd(undefined);
    setAgentsProblem('');
    setAgentsLoad(n => n + 1);
  }

  async function saveAgentsMd() {
    if (!canEdit || !agentsMd || agentsProblem || saving) return;
    setSaving(true);
    try {
      const content = agentsMd.text.serialize();
      const revision = await writeWorkspaceFile(id, 'AGENTS.md', content, agentsMd.revision);
      setAgentsMd({ text: FileTextDraft.from(content), revision });
      reloadTools();
      setErr(null);
      await reloadMeta().catch(e => setErr(e.message));
    } catch (e: unknown) {
      if (e instanceof ApiError && e.status !== 409) setErr(e.message);
      else setAgentsProblem(e instanceof Error ? e.message : 'Save failed');
    } finally {
      setSaving(false);
    }
  }

  async function saveTools(servers: McpServerSpec[], nextTools: AgentToolset[]) {
    if (!canEdit || !draft || toolsProblem || saving) throw new Error('Workspace tools are not ready to save.');
    setSaving(true);
    setErr(null);
    try {
      const saved = await putWorkspaceTools(id, nextTools, servers, draft.version);
      setDraft(saved);
      setWs(current => current && { ...current, version: saved.version });
    } catch (e) {
      if (e instanceof ApiError && e.status === 409) setToolsProblem(e.message);
      throw e;
    } finally {
      setSaving(false);
    }
  }

  async function toggleTool(tool: BuiltinToolCatalogEntry) {
    const { enabled } = builtinSetting(tool, tools);
    try {
      const changes = builtinConfigChanges([tool], tools, new Set(enabled ? [] : [tool.id]), new Map());
      await saveTools(mcpServers, patchBuiltinConfigs(tools, changes));
    } catch (e) {
      if (!(e instanceof ApiError && e.status === 409)) setErr(e instanceof Error ? e.message : 'Failed to save workspace tools');
    }
  }

  function addMcpFromCatalog(entry: Record<string, unknown>) {
    const name = String(entry.id || entry.name || 'mcp');
    if (mcpServers.some(server => server.name === name)) return;
    setCatalogDraft({ name, transport: String(entry.transport || 'http'),
      url: entry.url ? String(entry.url) : undefined,
      command: entry.command ? String(entry.command) : undefined,
      args: Array.isArray(entry.args) ? entry.args as string[] : undefined,
      env: entry.env as Record<string, string> | undefined,
      headers: entry.headers as Record<string, string> | undefined,
      required: true, timeout: 'PT30S' });
  }

  async function openSkill(name: string) {
    const request = ++skillRequest.current;
    setSelectedSkill(name);
    setSkillMd(undefined);
    setErr(null);
    try {
      const detail = await getWorkspaceResourceSkill(id, name);
      if (request === skillRequest.current) setSkillMd(FileTextDraft.from(detail.markdown));
    } catch (e) {
      if (request === skillRequest.current) setErr(e instanceof Error ? e.message : 'Failed to load skill');
    }
  }

  async function changeSkill(action: () => Promise<unknown>) {
    setSaving(true);
    setErr(null);
    try {
      await action();
      await reloadSkills();
      await reloadMeta();
    } catch (e) {
      setErr(e instanceof Error ? e.message : 'Failed to update skill');
    } finally {
      setSaving(false);
    }
  }

  useEffect(() => {
    if (!selectedMarket) return;
    let active = true;
    browseMarketplaceSkills(selectedMarket).then(items => {
      if (active) setBrowse(items);
    }).catch(e => { if (active) setErr(e.message); });
    return () => { active = false; };
  }, [selectedMarket]);

  return (
    <div className="console-page-legacy" style={{ padding: '36px 40px', maxWidth: 1040 }}>
      <button
        onClick={() => navigate(scope.scopedPath('/agent-center/workspaces'))}
        style={{
          background: 'transparent',
          border: 'none',
          color: '#6366f1',
          cursor: 'pointer',
          marginBottom: 12,
          padding: 0,
          fontWeight: 600,
        }}
      >
        ← Workspaces
      </button>
      <h1 style={{ margin: '0 0 6px', fontSize: '1.5rem', fontWeight: 700 }}>
        {ws?.name || id}
      </h1>
      <p style={{ margin: '0 0 8px', color: '#64748b' }}>
        {ws?.description || 'Share instructions, skills, tools and subagents with the Agents linked to this Workspace.'}
      </p>
      <div style={{ color: '#94a3b8', fontSize: '0.82rem', marginBottom: 18 }}>
        v{ws?.version ?? '?'} · skills {ws?.skillCount ?? skills.length} · subagents{' '}
        {ws?.subagentCount ?? '…'}
        {ws?.agentsMdExists ? ' · AGENTS.md' : ''}
      </div>
      <WorkspacePublications id={id} />
      {access.isError && <p role="alert">Could not load workspace permissions. <button onClick={() => void access.refetch()}>Retry</button></p>}
      {err && <div style={{ color: '#dc2626', marginBottom: 12 }}>{err}</div>}

      <div style={{ display: 'flex', gap: 8, marginBottom: 18, flexWrap: 'wrap' }}>
        {(
          [
            ['agentsmd', 'AGENTS.md'],
            ['skills', 'Skills'],
            ['tools', 'Tools'],
            ['subagents', 'Subagents'],
          ] as const
        ).map(([k, label]) => (
          <button
            key={k}
            onClick={() => {
              setTab(k);
              setSearchParams(previous => { const next = new URLSearchParams(previous); next.set('tab', k); return next; }, { replace: true });
            }}
            style={{
              padding: '8px 14px',
              borderRadius: 8,
              cursor: 'pointer',
              border: tab === k ? '1px solid #c7d2fe' : '1px solid #e2e8f0',
              background: tab === k ? '#eef2ff' : '#fff',
              fontWeight: 600,
              color: '#0f172a',
            }}
          >
            {label}
          </button>
        ))}
      </div>

      {tab === 'agentsmd' && (
        <div>
          {agentsProblem && <p role="alert">{agentsProblem} <button onClick={reloadAgentsMd}>Reload AGENTS.md</button></p>}
          <textarea
            aria-label="AGENTS.md content"
            readOnly={!canEdit || !agentsMd || saving}
            value={agentsMd?.text.value ?? ''}
            onChange={e => agentsMd && setAgentsMd({ ...agentsMd, text: agentsMd.text.edit(e.currentTarget.value, e.currentTarget.selectionEnd) })}
            style={{
              width: '100%',
              minHeight: 320,
              boxSizing: 'border-box',
              padding: 14,
              borderRadius: 10,
              border: '1px solid #cbd5e1',
              fontFamily: 'ui-monospace, SFMono-Regular, Menlo, monospace',
              fontSize: '0.9rem',
            }}
          />
          <button
            onClick={saveAgentsMd}
            disabled={!canEdit || !agentsMd || !!agentsProblem || saving}
            style={{
              marginTop: 12,
              padding: '10px 16px',
              border: 'none',
              borderRadius: 8,
              background: '#6366f1',
              color: '#fff',
              fontWeight: 600,
              cursor: 'pointer',
            }}
          >
            Save AGENTS.md
          </button>
          {agentsBackups.map((backup, i) => (
            <div key={i}>
              <label>Draft before reload <textarea readOnly rows={6} value={backup} /></label>
              <button onClick={() => setAgentsBackups(previous => previous.filter(item => item !== backup))}>Discard draft copy</button>
            </div>
          ))}
        </div>
      )}

      {tab === 'skills' && <div className="mb-4 flex flex-wrap items-center gap-2" aria-label="Skills navigation">
        {([['installed', 'Installed skills'], ['browse', 'Install from marketplace'], ['sources', 'Manage sources']] as const).map(([key, label]) => <button key={key} className={`rounded-lg border border-border px-3 py-2 text-sm ${skillView === key ? 'bg-indigo-50 border-indigo-200' : 'bg-white'}`} onClick={() => setSkillView(key)}>{label}</button>)}
        <p className="w-full text-sm text-muted-foreground">Create or install skills in this draft, then publish a revision and update the Agent binding to use them.</p>
      </div>}
      {tab === 'skills' && skillView === 'installed' && (
        <div className="grid gap-4 lg:grid-cols-[280px_minmax(0,1fr)]" style={{ minHeight: 420 }}>
          <div style={{ ...card, padding: 0, overflow: 'hidden' }}>
            <div style={{ padding: 12, borderBottom: '1px solid #e2e8f0', display: 'flex', gap: 8 }}>
              <input
                disabled={!canEdit || saving}
                value={newSkillName}
                onChange={e => setNewSkillName(e.target.value)}
                placeholder="skill-name"
                style={{ flex: 1, padding: 8, borderRadius: 8, border: '1px solid #cbd5e1' }}
              />
              <button
                disabled={!canEdit || !skillList || saving}
                onClick={() => {
                  const name = newSkillName.trim();
                  if (!name) return;
                  if (skills.some(skill => skill.dirName === name)) { setErr('A skill with this name already exists. Open it to edit, or choose another name.'); return; }
                  const md = `---\nname: ${name}\ndescription: \n---\n\n# ${name}\n\n`;
                  void changeSkill(async () => {
                    await putWorkspaceResourceSkill(id, name, md);
                    setNewSkillName('');
                    await openSkill(name);
                  });
                }}
                style={{
                  padding: '8px 10px',
                  borderRadius: 8,
                  border: 'none',
                  background: '#6366f1',
                  color: '#fff',
                  fontWeight: 600,
                  cursor: 'pointer',
                }}
              >
                New skill
              </button>
            </div>
            {skills.map(sk => (
              <button
                key={sk.dirName}
                disabled={saving}
                onClick={() => openSkill(sk.dirName)}
                style={{
                  display: 'block',
                  width: '100%',
                  textAlign: 'left',
                  padding: '12px 14px',
                  border: 'none',
                  borderBottom: '1px solid #f1f5f9',
                  background: selectedSkill === sk.dirName ? '#eef2ff' : '#fff',
                  cursor: 'pointer',
                }}
              >
                <div style={{ fontWeight: 650 }}>{sk.name}</div>
                <div className="mt-1 text-xs text-indigo-700">{sk.origin === 'marketplace' ? 'Marketplace' : 'Custom'}{sk.marketplace?.repoLocation ? ` · ${sk.marketplace.repoLocation}` : ''}{sk.marketplace?.version ? ` · ${sk.marketplace.version.slice(0, 12)}` : ''}{sk.modified ? ' · Locally modified' : ''}</div>
                <div style={{ color: '#94a3b8', fontSize: '0.78rem' }}>{sk.description || sk.dirName}</div>
              </button>
            ))}
            {skills.length === 0 && (
              <div style={{ padding: 16, color: '#94a3b8', fontSize: '0.85rem' }}>No skills yet.</div>
            )}
          </div>
          <div style={card}>
            {selectedSkill ? (
              <>
                <div style={{ display: 'flex', gap: 8, marginBottom: 10 }}>
                  <strong style={{ flex: 1 }}>{selectedSkill}</strong>
                  <button
                    disabled={!canEdit || !skillMd || saving}
                    onClick={() => skillMd && changeSkill(() =>
                      putWorkspaceResourceSkill(id, selectedSkill, skillMd.serialize()))}
                    style={{
                      padding: '6px 12px',
                      borderRadius: 8,
                      border: '1px solid #c7d2fe',
                      background: '#eef2ff',
                      fontWeight: 600,
                      cursor: 'pointer',
                    }}
                  >
                    Save
                  </button>
                  <button
                    disabled={!canEdit || !skillMd || saving}
                    onClick={() => {
                      if (!confirm(`Delete skill ${selectedSkill}?`)) return;
                      void changeSkill(async () => {
                        await deleteWorkspaceResourceSkill(id, selectedSkill);
                        setSelectedSkill(null);
                        setSkillMd(undefined);
                      });
                    }}
                    style={{
                      padding: '6px 12px',
                      borderRadius: 8,
                      border: '1px solid #fecaca',
                      background: '#fef2f2',
                      color: '#dc2626',
                      fontWeight: 600,
                      cursor: 'pointer',
                    }}
                  >
                    Delete
                  </button>
                </div>
                <textarea
                  readOnly={!canEdit || !skillMd || saving}
                  value={skillMd?.value ?? ''}
                  onChange={e => setSkillMd(skillMd?.edit(e.currentTarget.value, e.currentTarget.selectionEnd))}
                  style={{
                    width: '100%',
                    minHeight: 340,
                    boxSizing: 'border-box',
                    border: '1px solid #e2e8f0',
                    borderRadius: 8,
                    padding: 12,
                    fontFamily: 'ui-monospace, Menlo, monospace',
                    fontSize: '0.85rem',
                  }}
                />
              </>
            ) : (
              <div style={{ color: '#94a3b8' }}>Select or create a skill.</div>
            )}
          </div>
        </div>
      )}

      {tab === 'tools' && (<>
        {toolsProblem && <p role="alert">{toolsProblem} <button onClick={reloadTools}>Reload tools</button></p>}
        <fieldset disabled={!draft || !!toolsProblem || saving} style={{ display: 'grid', gap: 16, border: 0, padding: 0, margin: 0, minWidth: 0 }}>
          <section style={card}>
            <h3 style={{ margin: '0 0 12px' }}>MCP catalog</h3>
            <div style={{ display: 'grid', gap: 10 }}>
              {mcpCatalog.map(entry => (
                <div key={String(entry.id)} style={{ display: 'flex', gap: 12, alignItems: 'center' }}>
                  <div style={{ flex: 1 }}>
                    <div style={{ fontWeight: 600 }}>{String(entry.name)}</div>
                    <div style={{ color: '#64748b', fontSize: '0.85rem' }}>
                      {String(entry.description || '')}
                    </div>
                    {Array.isArray(entry.requiredEnv) && entry.requiredEnv.length > 0 && (
                      <div style={{ color: '#b45309', fontSize: '0.8rem', marginTop: 4 }}>
                        Vault env: {(entry.requiredEnv as string[]).join(', ')}
                      </div>
                    )}
                  </div>
                  <button
                    disabled={!canEdit || !draft || mcpServers.some(server => server.name === String(entry.id || entry.name))}
                    onClick={() => addMcpFromCatalog(entry)}
                    style={{
                      padding: '8px 12px',
                      borderRadius: 8,
                      border: '1px solid #c7d2fe',
                      background: '#eef2ff',
                      cursor: 'pointer',
                      fontWeight: 600,
                    }}
                  >
                    {mcpServers.some(server => server.name === String(entry.id || entry.name)) ? 'Configured' : 'Configure connection'}
                  </button>
                </div>
              ))}
            </div>
            {mcpServers.length > 0 && (
              <div style={{ marginTop: 14, color: '#64748b', fontSize: '0.85rem' }}>
                Active MCP: {mcpServers.map(s => s.name).join(', ')}
              </div>
            )}
          </section>
          <McpConnectionsEditor key={toolsLoad} version={draft?.version} readOnly={!canEdit || !draft} catalogDraft={catalogDraft}
            onDraftConsumed={() => setCatalogDraft(undefined)} servers={mcpServers} tools={tools} onSave={saveTools} />
          <section style={card}>
            <h3 style={{ margin: '0 0 12px' }}>Builtin toolset</h3>
            <div style={{ display: 'grid', gap: 8 }}>
              {catalog.map(t => {
                const on = builtinSetting(t, tools).enabled;
                return (
                  <label key={t.id} style={{ display: 'flex', gap: 10, alignItems: 'flex-start' }}>
                    <input type="checkbox" checked={on} disabled={!canEdit || !draft} onChange={() => toggleTool(t)} />
                    <span>
                      <strong>{t.id}</strong>
                      {t.requiresExplicitEnable && <span> · Managed (saved) · {managedFileStatus(t, tools)}</span>}
                      <span style={{ color: '#94a3b8', marginLeft: 8 }}>{t.group}</span>
                      <div style={{ color: '#64748b', fontSize: '0.85rem' }}>{t.description}</div>
                    </span>
                  </label>
                );
              })}
            </div>
          </section>
        </fieldset>
      </>)}

      {tab === 'subagents' && (
        <SubagentPanel workspaceId={id} readOnly={!canEdit} onChanged={reloadMeta} />
      )}

      {tab === 'skills' && skillView !== 'installed' && (
        <div style={{ display: 'grid', gap: 16 }}>
          {skillView === 'sources' && <>
          <section style={card}>
            <h3 style={{ margin: '0 0 12px' }}>Register marketplace</h3>
            <div style={{ display: 'grid', gap: 10 }}>
              <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
                <input
                  placeholder="Name"
                  value={mktName}
                  onChange={e => setMktName(e.target.value)}
                  style={{ padding: 10, border: '1px solid #cbd5e1', borderRadius: 8, minWidth: 160 }}
                />
                <input
                  placeholder="git remote URL"
                  value={gitUrl}
                  onChange={e => setGitUrl(e.target.value)}
                  style={{
                    padding: 10,
                    border: '1px solid #cbd5e1',
                    borderRadius: 8,
                    flex: 1,
                    minWidth: 240,
                  }}
                />
                <button
                  onClick={async () => {
                    try {
                      await createMarketplace({
                        name: mktName || 'Git skills',
                        type: 'git',
                        config: { remoteUrl: gitUrl, branch: 'main', skillsRoot: 'skills' },
                      });
                      setMarkets(await listMarketplaces());
                      setGitUrl('');
                      setMktName('');
                      setErr(null);
                    } catch (e: unknown) {
                      setErr(e instanceof Error ? e.message : 'Failed');
                    }
                  }}
                  style={{
                    padding: '10px 14px',
                    border: 'none',
                    borderRadius: 8,
                    background: '#6366f1',
                    color: '#fff',
                    fontWeight: 600,
                    cursor: 'pointer',
                  }}
                >
                  Add git
                </button>
              </div>
              <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
                <input
                  placeholder="nacos serverAddr"
                  value={nacosAddr}
                  onChange={e => setNacosAddr(e.target.value)}
                  style={{ padding: 10, border: '1px solid #cbd5e1', borderRadius: 8, minWidth: 200 }}
                />
                <input
                  placeholder="skillNames comma-separated"
                  value={nacosSkills}
                  onChange={e => setNacosSkills(e.target.value)}
                  style={{
                    padding: 10,
                    border: '1px solid #cbd5e1',
                    borderRadius: 8,
                    flex: 1,
                    minWidth: 220,
                  }}
                />
                <button
                  onClick={async () => {
                    try {
                      await createMarketplace({
                        name: mktName || 'Nacos skills',
                        type: 'nacos',
                        config: {
                          serverAddr: nacosAddr,
                          skillNames: nacosSkills
                            .split(',')
                            .map(s => s.trim())
                            .filter(Boolean),
                        },
                      });
                      setMarkets(await listMarketplaces());
                      setNacosAddr('');
                      setNacosSkills('');
                      setErr(null);
                    } catch (e: unknown) {
                      setErr(e instanceof Error ? e.message : 'Failed');
                    }
                  }}
                  style={{
                    padding: '10px 14px',
                    border: '1px solid #c7d2fe',
                    borderRadius: 8,
                    background: '#eef2ff',
                    fontWeight: 600,
                    cursor: 'pointer',
                  }}
                >
                  Add nacos
                </button>
              </div>
            </div>
          </section>

          <section style={card}>
            <h3 style={{ margin: '0 0 12px' }}>Installed registries</h3>
            {markets.map(m => (
              <div
                key={m.id}
                style={{
                  display: 'flex',
                  gap: 10,
                  alignItems: 'center',
                  padding: '8px 0',
                  borderBottom: '1px solid #f1f5f9',
                }}
              >
                <div style={{ flex: 1 }}>
                  <strong>{m.name}</strong>{' '}
                  <span style={{ color: '#94a3b8', fontSize: '0.8rem' }}>({m.type})</span>
                </div>
                <button
                  onClick={async () => {
                    await deleteMarketplace(m.id);
                    setMarkets(await listMarketplaces());
                    if (selectedMarket === m.id) {
                      setSelectedMarket('');
                      setBrowse([]);
                    }
                  }}
                  style={{
                    padding: '6px 10px',
                    borderRadius: 8,
                    border: '1px solid #fecaca',
                    background: '#fff',
                    color: '#dc2626',
                    cursor: 'pointer',
                  }}
                >
                  Delete
                </button>
              </div>
            ))}
          </section>

          </>}
          {skillView === 'browse' && <>
          <section style={card}>
            <h3 style={{ margin: '0 0 12px' }}>Browse & install into this workspace</h3>
            <select
              aria-label="Marketplace source"
              value={selectedMarket}
              onChange={e => {
                setBrowse([]);
                setSelectedMarket(e.target.value);
              }}
              style={{
                padding: 10,
                borderRadius: 8,
                border: '1px solid #cbd5e1',
                marginBottom: 12,
              }}
            >
              <option value="">Select marketplace</option>
              {markets.map(m => (
                <option key={m.id} value={m.id}>
                  {m.name} ({m.type})
                </option>
              ))}
            </select>
            <div style={{ display: 'grid', gap: 8 }}>
              {browse.map(sk => (
                <div
                  key={sk.dirName || sk.name}
                  style={{ display: 'flex', gap: 12, alignItems: 'center' }}
                >
                  <div style={{ flex: 1 }}>
                    <strong>{sk.name}</strong>
                    <div style={{ color: '#64748b', fontSize: '0.85rem' }}>{sk.description}</div>
                  </div>
                  <button
                    disabled={!canEdit || skills.some(installed => installed.dirName === (sk.dirName || sk.name))}
                    onClick={async () => {
                      try {
                        await installMarketplaceSkill(id, selectedMarket, sk.dirName || sk.name);
                        await reloadSkills();
                        await reloadMeta();
                        setErr(null);
                      } catch (e: unknown) {
                        setErr(e instanceof Error ? e.message : 'Install failed');
                      }
                    }}
                    style={{
                      padding: '8px 12px',
                      borderRadius: 8,
                      border: '1px solid #bbf7d0',
                      background: '#dcfce7',
                      cursor: 'pointer',
                      fontWeight: 600,
                    }}
                  >
                    {skills.some(installed => installed.dirName === (sk.dirName || sk.name)) ? 'Already installed' : 'Install'}
                  </button>
                </div>
              ))}
            </div>
          </section>
          </>}
        </div>
      )}
    </div>
  );
}
