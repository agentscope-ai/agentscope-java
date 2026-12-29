// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { useState, type FormEvent } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Cpu, Plus, Plug, RefreshCw, Server, Trash2 } from "lucide-react";
import { Page, PageHeader } from "@/components/Page";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Badge } from "@/components/ui/badge";
import {
  Dialog,
  DialogContent,
  DialogTitle,
  DialogHeader,
  DialogDescription,
  DialogBody,
} from "@/components/ui/dialog";
import { api } from "@/lib/apiClient";
import { isAdmin } from "@/lib/auth";
import { useControlPlaneScope } from "@/app/ScopeContext";
import { useModelOptions } from "./modelOptions";

type Provider = {
  id: string;
  api: string;
  baseUrl: string;
  configured?: boolean;
  apiKey?: string;
};
type Entry = {
  alias: string;
  id: string;
  provider: string;
  contextWindow?: number;
  outputLimit?: number;
  scopes: string[];
  parameters: { temperature?: number; topP?: number; maxTokens?: number };
};
type Preset = Provider & { name: string; models: string[] };
type Sync = {
  source: "preset" | "provider" | "unavailable";
  added: number;
  limited: boolean;
};
type Catalog = {
  presets: Preset[];
  revision: number;
  defaultAlias: string;
  providers: Provider[];
  models: Entry[];
};
type Editor = { kind: "provider" | "model"; key?: string; catalog: Catalog };
const path = "/api/admin/model-catalog";
const select =
  "h-10 rounded-lg border border-border bg-background px-3 text-sm";
const label = "grid min-w-0 gap-1.5 text-sm font-medium";

function modelCount(count: number) {
  return `${count} ${count === 1 ? "model" : "models"}`;
}

export default function ModelsPage() {
  const admin = isAdmin();
  const cache = useQueryClient();
  const scope = useControlPlaneScope();
  const available = useModelOptions();
  const query = useQuery({
    queryKey: ["model-catalog"],
    queryFn: () => api.get<Catalog>(path),
    enabled: admin,
  });
  const catalog = admin ? query.data : undefined;
  const [tab, setTab] = useState<"models" | "providers">("models");
  const [editor, edit] = useState<Editor>();
  const [presetId, setPresetId] = useState("");
  const preset = editor?.catalog.presets?.find((p) => p.id === presetId);
  const [search, setSearch] = useState("");
  const [busy, wait] = useState("");
  const [notice, report] = useState("");
  const [error, fail] = useState("");
  const providers = catalog?.providers ?? [];
  const custom = catalog?.models ?? [];
  const deployed = available.data?.items.filter((i) => i.deployed) ?? [];
  const rows = catalog
    ? [...deployed, ...custom.map((m) => ({ ...m, deployed: false }))]
    : (available.data?.items ?? []);
  const filtered = rows.filter((m) =>
    [m.alias, m.id, m.provider].some((value) =>
      value.toLowerCase().includes(search.trim().toLowerCase()),
    ),
  );
  const selected = catalog?.defaultAlias ?? available.data?.defaultAlias;
  const provider = editor?.catalog.providers.find((p) => p.id === editor.key);
  const entry = editor?.catalog.models.find((m) => m.alias === editor.key);
  const pending =
    !!catalog && catalog.revision !== (available.data?.revision ?? 0);
  const working = !!busy;
  function open(kind: Editor["kind"], key?: string) {
    if (!catalog) return;
    report("");
    fail("");
    setPresetId(
      kind === "provider" && !key
        ? (catalog.presets?.find(
            (p) => !providers.some((item) => item.id === p.id),
          )?.id ?? "")
        : "",
    );
    edit({ kind, key, catalog });
  }
  async function save(next: Catalog, syncProvider?: string) {
    wait("save");
    fail("");
    report("");
    try {
      const result = await api.put<{
        catalog: Catalog;
        pending: boolean;
        sync?: Sync;
      }>(path, { ...next, presets: undefined, syncProvider });
      cache.setQueryData(["model-catalog"], result.catalog);
      edit(undefined);
      setSearch("");
      let message = "Saved. Existing sessions keep their bound model.";
      if (result.sync) {
        const { source, added, limited } = result.sync;
        if (source === "unavailable") {
          message =
            "Provider saved. No model list returned. Check the key and endpoint, retry Sync models or add a model manually.";
          setTab("providers");
        } else {
          message = added
            ? `Added ${modelCount(added)} from ${syncProvider}. Select one in Agents or Chat.`
            : "No new chat models found. Existing model settings were preserved.";
          if (limited) message += " The catalog limit has been reached.";
          setTab("models");
          if (added && result.catalog.models.length > 8)
            setSearch(syncProvider ?? "");
        }
      }
      report(
        result.pending
          ? "Saved. Waiting for Agent Service to synchronize."
          : message,
      );
      await cache.invalidateQueries({ queryKey: ["model-options"] });
    } catch (e) {
      fail(e instanceof Error ? e.message : "Unable to save models");
    } finally {
      wait("");
    }
  }
  function submit(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    if (!editor) return;
    const form = new FormData(e.currentTarget);
    const text = (k: string) => String(form.get(k) ?? "").trim();
    const number = (k: string) => (text(k) ? Number(text(k)) : undefined);
    const source = editor.catalog;
    if (editor.kind === "provider") {
      const next = {
        id: text("provider"),
        baseUrl: text("baseUrl"),
        api: preset?.api ?? text("api"),
        apiKey: text("apiKey") || undefined,
      };
      const populate =
        !provider ||
        provider.baseUrl !== next.baseUrl.replace(/\/+$/, "") ||
        provider.api !== next.api;
      void save(
        {
          ...source,
          providers: [
            ...source.providers.filter((p) => p.id !== editor.key),
            next,
          ],
        },
        populate ? next.id : undefined,
      );
    } else {
      const next: Entry = {
        alias: text("alias"),
        provider: text("provider"),
        id: text("id"),
        scopes: text("scopes")
          .split(",")
          .map((s) => s.trim())
          .filter(Boolean),
        contextWindow: number("contextWindow"),
        outputLimit: number("outputLimit"),
        parameters: {
          maxTokens: number("maxTokens"),
          temperature: number("temperature"),
          topP: number("topP"),
        },
      };
      void save({
        ...source,
        models: [...source.models.filter((m) => m.alias !== editor.key), next],
      });
    }
  }
  async function test(alias: string) {
    if (
      !confirm(
        `Send one short test request to ${alias}? Provider charges may apply.`,
      )
    )
      return;
    wait(alias);
    report("");
    fail("");
    try {
      await api.post(path + "/test", { alias });
      report(`${alias} responded successfully.`);
    } catch (e) {
      fail(e instanceof Error ? e.message : "Connection failed");
    } finally {
      wait("");
    }
  }
  function remove(kind: Editor["kind"], key: string) {
    if (!catalog || working) return;
    const removed = custom.filter((m) =>
      kind === "model" ? m.alias === key : m.provider === key,
    );
    const reset = removed.some((m) => m.alias === selected);
    const title =
      kind === "model"
        ? `Delete model “${key}”?`
        : removed.length
          ? `Delete provider “${key}” and its ${modelCount(removed.length)}?`
          : `Delete provider “${key}”?`;
    const impact = removed.length
      ? " Existing sessions keep their bindings. Agents using a deleted alias must select another model for new sessions."
      : "";
    if (
      !confirm(
        title +
          (reset
            ? " The platform default will revert to the deployment default."
            : "") +
          impact,
      )
    )
      return;
    void save({
      ...catalog,
      providers:
        kind === "provider" ? providers.filter((p) => p.id !== key) : providers,
      models: custom.filter((m) => !removed.includes(m)),
      defaultAlias: reset ? "default" : catalog.defaultAlias,
    });
  }
  return (
    <Page className="max-w-[1200px]">
      <PageHeader
        title="Models"
        description={
          admin
            ? "Manage platform providers and choose which models are available to new sessions."
            : "Models available to Agents in this namespace."
        }
        actions={
          catalog ? (
            <div className="flex gap-2">
              {providers.length > 0 && tab === "models" && (
                <Button
                  variant="secondary"
                  disabled={working}
                  onClick={() => open("model")}
                >
                  <Plus size={16} />
                  Add model
                </Button>
              )}
              <Button disabled={working} onClick={() => open("provider")}>
                <Plus size={16} />
                Add provider
              </Button>
            </div>
          ) : undefined
        }
      />
      {catalog && (
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div className="inline-flex rounded-xl bg-muted p-1">
            {(["models", "providers"] as const).map((t) => (
              <Button
                key={t}
                variant="ghost"
                aria-pressed={tab === t}
                className={
                  tab === t
                    ? "bg-background shadow-sm"
                    : "text-muted-foreground"
                }
                size="sm"
                onClick={() => setTab(t)}
              >
                {t === "models" ? <Cpu size={15} /> : <Server size={15} />}
                {t === "models" ? "Models" : "Providers"}
              </Button>
            ))}
          </div>
          <span className="text-sm text-muted-foreground">
            Platform default ·{" "}
            <strong className="text-foreground">{selected}</strong>
          </span>
        </div>
      )}
      {tab === "models" && (rows.length > 8 || search) && (
        <Input
          type="search"
          placeholder="Search by provider, model or alias"
          aria-label="Search models"
          value={search}
          onChange={(e) => setSearch(e.target.value)}
        />
      )}
      {available.isLoading && <p>Loading models…</p>}
      {(available.isError || query.isError) && (
        <p role="alert">
          Could not load the catalog. Check your permissions and Agent Service.
        </p>
      )}
      {pending && (
        <button
          className="text-sm text-amber-700"
          onClick={() => void available.refetch()}
        >
          Waiting for catalog revision {catalog?.revision} · Refresh
        </button>
      )}
      {notice && (
        <p role="status" className="text-sm text-emerald-700">
          {notice}
        </p>
      )}
      {error && !editor && (
        <p role="alert" className="text-sm text-red-600">
          {error}
        </p>
      )}
      {tab === "models" ? (
        <div className="divide-y divide-border overflow-hidden rounded-xl border border-border bg-card">
          {filtered.map((m) => {
            const resource = custom.find((c) => c.alias === m.alias);
            const restricted = resource?.scopes?.length;
            return (
              <div
                key={m.alias}
                className="flex flex-wrap items-center gap-4 p-5"
              >
                <span className="rounded-xl bg-indigo-50 p-3 text-indigo-600">
                  <Cpu size={20} />
                </span>
                <div className="min-w-0 flex-1 basis-52 space-y-1">
                  <div className="flex flex-wrap items-center gap-2">
                    <strong className="break-all">{m.alias}</strong>
                    {selected === m.alias && <Badge>Default</Badge>}
                    {m.deployed && <Badge>Deployment</Badge>}
                  </div>
                  <p className="break-all text-sm text-muted-foreground">
                    {m.provider} / {m.id}
                    {resource?.contextWindow
                      ? ` · ${resource.contextWindow.toLocaleString()} tokens`
                      : ""}
                  </p>
                  {catalog && (
                    <p className="text-xs text-muted-foreground">
                      {restricted
                        ? resource.scopes.join(", ")
                        : "All namespaces"}
                    </p>
                  )}
                </div>
                {catalog && (
                  <div className="flex flex-wrap gap-2">
                    {selected !== m.alias && !restricted && (
                      <Button
                        size="sm"
                        variant="ghost"
                        disabled={working}
                        onClick={() => {
                          if (
                            confirm(
                              "Change the default model for new sessions across all namespaces?",
                            )
                          )
                            void save({ ...catalog, defaultAlias: m.alias });
                        }}
                      >
                        Set default
                      </Button>
                    )}
                    <Button
                      size="sm"
                      variant="secondary"
                      disabled={working || pending}
                      onClick={() => void test(m.alias)}
                    >
                      <Plug size={14} />
                      {busy === m.alias ? "Testing…" : "Test connection"}
                    </Button>
                    {resource && (
                      <Button
                        variant="secondary"
                        size="sm"
                        disabled={working}
                        onClick={() => open("model", m.alias)}
                      >
                        Edit model
                      </Button>
                    )}
                    {resource && (
                      <Button
                        variant="ghost"
                        size="sm"
                        className="text-red-600"
                        disabled={working}
                        aria-label={`Delete model ${m.alias}`}
                        onClick={() => remove("model", m.alias)}
                      >
                        <Trash2 size={14} />
                        Delete
                      </Button>
                    )}
                  </div>
                )}
              </div>
            );
          })}
          {!filtered.length && !available.isLoading && (
            <p className="p-5">
              {search ? "No matching models." : "No models available."}
            </p>
          )}
        </div>
      ) : (
        <div className="divide-y divide-border rounded-xl border border-border bg-card">
          {providers.map((p) => (
            <div key={p.id} className="flex flex-wrap items-center gap-4 p-5">
              <Server className="text-muted-foreground" />
              <div className="min-w-0 flex-1 basis-52">
                <strong className="break-all">{p.id}</strong>
                <p className="break-all text-sm text-muted-foreground">
                  {p.api} · {p.baseUrl}
                </p>
              </div>
              <Badge>
                {modelCount(custom.filter((m) => m.provider === p.id).length)}
              </Badge>
              <Badge>{p.configured ? "Key configured" : "Missing key"}</Badge>
              <Button
                variant="secondary"
                disabled={working}
                onClick={() => catalog && void save(catalog, p.id)}
              >
                <RefreshCw size={14} />
                Sync models
              </Button>
              <Button
                variant="secondary"
                disabled={working}
                onClick={() => open("provider", p.id)}
              >
                Edit provider
              </Button>
              <Button
                variant="ghost"
                className="text-red-600"
                disabled={working}
                aria-label={`Delete provider ${p.id}`}
                onClick={() => remove("provider", p.id)}
              >
                <Trash2 size={14} />
                Delete
              </Button>
            </div>
          ))}
          {!providers.length && (
            <p className="p-6 text-sm text-muted-foreground">
              Add a provider to connect your first model. Deployment credentials
              remain in Agent Service.
            </p>
          )}
        </div>
      )}
      {catalog && (
        <p className="text-sm text-muted-foreground">
          {tab === "models"
            ? "Deployment models are managed in deployment settings. Test access before setting a default."
            : "Sync adds missing models, including previously deleted ones. Existing aliases, limits and namespaces stay unchanged."}
        </p>
      )}
      <Dialog
        open={!!editor}
        onOpenChange={(v) => {
          if (!v && !working) edit(undefined);
        }}
      >
        <DialogContent className="max-h-[90vh] overflow-y-auto">
          <DialogHeader>
            <DialogTitle>
              {editor?.key ? "Edit" : "Add"} {editor?.kind}
            </DialogTitle>
            <DialogDescription>
              {editor?.kind === "provider"
                ? "Credentials are encrypted and never displayed again."
                : "Agents select the alias. The provider receives the model ID."}
            </DialogDescription>
          </DialogHeader>
          {editor && (
            <DialogBody>
              <form onSubmit={submit} className="grid gap-4">
                {editor.kind === "provider" ? (
                  <>
                    {!provider && (
                      <label className={label}>
                        Provider preset
                        <select
                          aria-label="Provider preset"
                          className={select}
                          value={presetId}
                          onChange={(e) => setPresetId(e.target.value)}
                        >
                          {editor.catalog.presets?.map((p) => (
                            <option key={p.id} value={p.id}>
                              {p.name}
                            </option>
                          ))}
                          <option value="">Custom endpoint</option>
                        </select>
                      </label>
                    )}
                    <div className="grid gap-4" key={presetId}>
                      <label className={label}>
                        Provider name
                        <Input
                          name="provider"
                          required
                          readOnly={!!provider}
                          defaultValue={provider?.id ?? preset?.id}
                          placeholder="dashscope"
                        />
                      </label>
                      <label className={label}>
                        API
                        <select
                          className={select}
                          name="api"
                          defaultValue={provider?.api ?? preset?.api}
                          disabled={!!preset}
                        >
                          <option value="openai-completions">
                            OpenAI compatible · Chat Completions
                          </option>
                          <option value="openai-responses">
                            OpenAI Responses
                          </option>
                          <option value="anthropic-messages">
                            Anthropic Messages
                          </option>
                        </select>
                      </label>
                      <label className={label}>
                        Base URL
                        <Input
                          name="baseUrl"
                          required
                          type="url"
                          defaultValue={provider?.baseUrl ?? preset?.baseUrl}
                          readOnly={!!preset}
                          placeholder="https://api.openai.com/v1"
                        />
                      </label>
                      <label className={label}>
                        API key
                        <Input
                          autoComplete="new-password"
                          type="password"
                          required={!provider}
                          name="apiKey"
                          placeholder={
                            provider
                              ? "Leave blank to keep the current key"
                              : ""
                          }
                        />
                      </label>
                    </div>
                    <p className="text-xs leading-relaxed text-muted-foreground">
                      {preset
                        ? `Included models · ${preset.models.join(", ")}. Access depends on your provider account.`
                        : provider
                          ? "Enter a new key when changing the endpoint or API."
                          : "We’ll request the model list when you save. Use HTTPS or a configured deployment endpoint."}
                    </p>
                    {!provider && (
                      <p className="text-xs text-muted-foreground">
                        New models are available in all namespaces. The platform
                        default stays unchanged.
                      </p>
                    )}
                  </>
                ) : (
                  <>
                    <label className={label}>
                      Alias
                      <Input
                        name="alias"
                        required
                        readOnly={!!entry}
                        defaultValue={entry?.alias}
                        placeholder="fast"
                      />
                    </label>
                    <label className={label}>
                      Provider
                      <select
                        className={select}
                        name="provider"
                        required
                        defaultValue={entry?.provider}
                      >
                        {providers.map((p) => (
                          <option key={p.id}>{p.id}</option>
                        ))}
                      </select>
                    </label>
                    <label className={label}>
                      Model ID
                      <Input name="id" required defaultValue={entry?.id} />
                    </label>
                    <label className={label}>
                      Namespaces
                      <Input
                        name="scopes"
                        defaultValue={entry?.scopes?.join(", ")}
                        placeholder={scope.tenant + "/" + scope.namespace}
                      />
                    </label>
                    <p className="text-xs text-muted-foreground">
                      Comma-separated tenant/namespace pairs. Leave blank for
                      all namespaces.
                    </p>
                    <div className="grid grid-cols-2 gap-3">
                      <label className={label}>
                        Context window
                        <Input
                          type="number"
                          min="1"
                          name="contextWindow"
                          defaultValue={entry?.contextWindow}
                        />
                      </label>
                      <label className={label}>
                        Output limit
                        <Input
                          type="number"
                          min="1"
                          name="outputLimit"
                          defaultValue={entry?.outputLimit}
                        />
                      </label>
                      <label className={label}>
                        Temperature
                        <Input
                          type="number"
                          step="any"
                          min="0"
                          max="2"
                          name="temperature"
                          defaultValue={entry?.parameters.temperature}
                        />
                      </label>
                      <label className={label}>
                        Top P
                        <Input
                          type="number"
                          step="any"
                          min="0"
                          max="1"
                          name="topP"
                          defaultValue={entry?.parameters.topP}
                        />
                      </label>
                      <label className={label}>
                        Max tokens
                        <Input
                          type="number"
                          min="1"
                          name="maxTokens"
                          defaultValue={entry?.parameters.maxTokens}
                        />
                      </label>
                    </div>
                  </>
                )}
                {error && (
                  <p role="alert" className="text-sm text-red-600">
                    {error}
                  </p>
                )}
                <div className="flex flex-wrap justify-end gap-2">
                  <Button
                    type="button"
                    variant="secondary"
                    disabled={working}
                    onClick={() => edit(undefined)}
                  >
                    Cancel
                  </Button>
                  <Button disabled={working} type="submit">
                    {working ? "Saving…" : `Save ${editor.kind}`}
                  </Button>
                </div>
              </form>
            </DialogBody>
          )}
        </DialogContent>
      </Dialog>
    </Page>
  );
}
