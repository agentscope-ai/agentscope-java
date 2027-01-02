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

import { useEffect, useId, useRef, useState, type FormEvent } from 'react';
import { getAgent } from '../api/agents';
import { listEnvironments, ensureDefaultEnvironment, type Environment } from '../api/environments';
import { createManagedSession, managedSessionCreateBody, type CreateManagedSessionRequest, type ManagedSession } from '../api/managedSessions';

export interface NewManagedSessionFormProps {
  agentId: string;
  /** When true, render as a modal overlay; otherwise as an inline panel. */
  modal?: boolean;
  initialFileIds?: string[];
  onCreated: (session: ManagedSession) => void;
  onCancel?: () => void;
}

export default function NewManagedSessionForm({ agentId, modal = true, initialFileIds = [], onCreated, onCancel }: NewManagedSessionFormProps) {
  const [selection, setSelection] = useState<{ agentId: string; environments: Environment[]; defaultId: string; id: string }>();
  const [loadAttempt, setLoadAttempt] = useState(0);
  const current = selection?.agentId === agentId ? selection : undefined;
  const environments = current?.environments ?? [];
  const environmentId = current?.id ?? '';
  const effectiveId = environmentId || current?.defaultId;
  const selectedEnvironment = effectiveId ? environments.find(env => env.id === effectiveId) : environments.find(env => !env.archivedAt);
  const missingDefault = !!effectiveId && !selectedEnvironment;
  const selfHosted = selectedEnvironment?.type === 'self_hosted';
  const hintId = useId();
  const selectionVersion = useRef(0);
  const [title, setTitle] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const sent = useRef<{ draft: string; body: CreateManagedSessionRequest; payload: string; key: ReturnType<typeof crypto.randomUUID> }>();
  useEffect(() => {
    let active = true;
    setSelection(undefined);
    setError('');
    Promise.all([listEnvironments(), getAgent(agentId)]).then(([values, agent]) => {
      const id = agent.defaultEnvironmentId ?? '';
      if (active) setSelection({ agentId, environments: values, defaultId: id, id: values.some(env => env.id === id) ? id : '' });
    }).catch(reason => {
      if (!active) return;
      setError(String(reason));
    });
    return () => { active = false; selectionVersion.current++; };
  }, [agentId, loadAttempt]);
  function draftChanged() {
    selectionVersion.current++;
    if (current) setError('');
  }
  async function submit(event: FormEvent) {
    event.preventDefault();
    if (!current || missingDefault || busy) return;
    const submittedVersion = selectionVersion.current;
    setBusy(true); setError('');
    try {
      if (initialFileIds.length) throw new Error('File input is unavailable in this release. Create a text Session without attachments.');
      const draft = JSON.stringify([agentId, effectiveId, title]);
      let request = sent.current;
      if (!request || request.draft !== draft) {
        let environment = effectiveId;
        if (!environment) {
          const values = (await listEnvironments()).filter(env => !env.archivedAt);
          if (submittedVersion !== selectionVersion.current) return;
          const fallback = await ensureDefaultEnvironment(values);
          if (submittedVersion !== selectionVersion.current) return;
          environment = fallback.id;
          setSelection({ ...current, environments: values.length ? values : [fallback] });
          if (fallback.type === 'self_hosted' && (!selfHosted || selectedEnvironment?.id !== fallback.id)) return;
        }
        const body = { agent: agentId, environmentId: environment, title: title || undefined };
        const payload = JSON.stringify(managedSessionCreateBody(body));
        const key = request?.payload === payload ? request.key : crypto.randomUUID();
        request = { draft, body, payload, key };
        sent.current = request;
      }
      const session = await createManagedSession(request.body, request.key);
      if (submittedVersion === selectionVersion.current) onCreated(session);
    } catch (reason) {
      if (submittedVersion === selectionVersion.current) setError(reason instanceof Error ? reason.message : String(reason));
    } finally { setBusy(false); }
  }
  const body = <form onSubmit={submit} style={{ padding: 24, background: 'white', borderRadius: 12, minWidth: 320 }}>
    <h3>New session</h3>
    <p>Use the selected Agent configuration and send a message to begin.</p>
    <label>Title <input aria-label="Session title" value={title} onChange={event => { draftChanged(); setTitle(event.target.value); }} /></label>
    <p><label>Environment <select aria-label="Session environment" aria-describedby={selfHosted ? hintId : undefined}
      disabled={!current} value={environmentId} onChange={event => {
        if (!current) return;
        draftChanged();
        setSelection({ ...current, id: event.target.value });
      }}>
      <option value="">{current ? current.defaultId ? 'Agent default environment' : 'Automatic (first active environment)' : error ? 'Environments unavailable' : 'Loading environments…'}</option>
      {environments.map(value => <option key={value.id} value={value.id}>{value.name}</option>)}
    </select></label></p>
    <div id={hintId} role="status">{selfHosted && <p>Choose a cloud or local environment for Managed Durable. If your service supports self-hosted environments, click Create session to use {selectedEnvironment.name}.</p>}</div>
    {error && <p role="alert">{error}</p>}
    {missingDefault && <p role="alert">The Agent default environment is unavailable. Choose another environment.</p>}
    {!current && error && <button type="button" onClick={() => setLoadAttempt(attempt => attempt + 1)}>Retry loading</button>}
    <button type="submit" disabled={busy || !current || missingDefault}>{busy ? 'Creating…' : 'Create session'}</button>{' '}
    <button type="button" onClick={onCancel} disabled={busy}>Cancel</button>
  </form>;
  return modal ? <div role="dialog" aria-modal="true" style={{ position: 'fixed', inset: 0, display: 'grid', placeItems: 'center', background: '#0006', zIndex: 100 }}>{body}</div> : body;
}
