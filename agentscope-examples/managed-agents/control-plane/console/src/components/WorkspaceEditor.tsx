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

import React, { useEffect, useState } from 'react';
import { FileTextDraft } from '../lib/fileTextDraft';
import { readFile, writeFile } from '../api/workspace';

interface Props {
  agentId: string;
  canEdit?: boolean;
  path: string | null;
}

const S: Record<string, React.CSSProperties> = {
  root: { flex: 1, display: 'flex', flexDirection: 'column', minWidth: 0, minHeight: 0, background: '#ffffff' },
  bar: {
    height: 48, padding: '0 18px', display: 'flex', alignItems: 'center', gap: 12,
    borderBottom: '1px solid #e2e8f0', background: '#ffffff', flexShrink: 0,
  },
  pathTxt: { fontFamily: 'ui-monospace, SFMono-Regular, Menlo, monospace', fontSize: '0.88rem', color: '#3730a3', flex: 1, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap', fontWeight: 500 },
  readonlyBadge: {
    padding: '3px 10px', borderRadius: 999, fontSize: '0.72rem', fontWeight: 600,
    background: '#f1f5f9', color: '#64748b', border: '1px solid #e2e8f0',
    letterSpacing: '0.02em',
  },
  textarea: {
    flex: 1, padding: '20px 24px', boxSizing: 'border-box',
    background: '#fcfcfd', border: 'none', outline: 'none',
    color: '#0f172a', fontFamily: 'ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace',
    fontSize: '0.92rem', lineHeight: 1.6, resize: 'none', tabSize: 2,
  },
  empty: { padding: 60, color: '#94a3b8', fontSize: '0.95rem', textAlign: 'center' },
  status: { fontSize: '0.82rem', color: '#94a3b8' },
  err: { color: '#dc2626' },
};

const TEXT_EXT = /\.(md|txt|json|jsonl|ndjson|log|yaml|yml|toml|properties|conf|ini|csv|tsv|xml|html?|css|sql|sh|bash|zsh|java|py|ts|tsx|js|jsx|kt|go|rs|c|cpp|h|hpp)$/i;

export default function WorkspaceEditor(props: Props) {
  return <FileEditor key={JSON.stringify([props.agentId, props.path])} {...props} />;
}

function FileEditor({ agentId, path, canEdit = false }: Props) {
  const [content, setContent] = useState<FileTextDraft>();
  const [attempt, setAttempt] = useState(0);
  const [saving, setSaving] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  const viewable = !!path && (TEXT_EXT.test(path) || path.endsWith('AGENTS.md'));

  useEffect(() => {
    if (!path || !viewable) return;
    let active = true;
    readFile(agentId, path)
      .then(text => { if (active) setContent(FileTextDraft.from(text)); })
      .catch(e => { if (active) setErr(e instanceof Error ? e.message : 'Failed to read'); });
    return () => { active = false; };
  }, [agentId, path, viewable, attempt]);

  if (!path) {
    return <div style={S.root}><div style={S.empty}>Select a file from the tree to view.</div></div>;
  }

  return (
    <div style={S.root}>
      <div style={S.bar}>
        <span style={S.pathTxt}>{path}</span>
        <span style={S.readonlyBadge}>{canEdit ? 'draft' : 'read-only'}</span>
        {canEdit && viewable && <button disabled={!content || saving} onClick={async () => {
          if (!content) return;
          setSaving(true);
          setErr(null);
          try {
            await writeFile(agentId, path, content.serialize());
          } catch (e) {
            setErr(e instanceof Error ? e.message : 'Failed to write');
          } finally {
            setSaving(false);
          }
        }}>{saving ? 'Saving…' : 'Save draft'}</button>}
        {err && <span role="alert" style={{ ...S.status, ...S.err }}>{err}</span>}
      </div>
      {!viewable ? (
        <div style={S.empty}>Binary or unsupported file type. Download via API.</div>
      ) : !content ? (
        <div style={S.empty}>{err
          ? <button onClick={() => { setErr(null); setAttempt(n => n + 1); }}>Reload file</button>
          : 'Loading…'}</div>
      ) : (
        <textarea
          style={S.textarea}
          value={content.value}
          aria-label="Definition file content"
          readOnly={!canEdit || saving}
          onChange={e => {
            const { value, selectionEnd } = e.currentTarget;
            setContent(previous => previous?.edit(value, selectionEnd));
          }}
          spellCheck={false}
        />
      )}
    </div>
  );
}
