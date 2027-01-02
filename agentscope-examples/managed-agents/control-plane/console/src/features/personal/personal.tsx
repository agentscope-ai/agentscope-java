import { ModelSelect } from "@/features/models/ModelSelect";
import { useEffect, useId, useLayoutEffect, useMemo, useRef, useState, type FormEvent, type ReactNode } from "react";
import { Link, useLocation, useSearchParams } from "react-router-dom";
import { clearToken, getToken, signInPath } from "@/lib/apiClient";
import { useControlPlaneScope } from "@/app/ScopeContext";
import { agentLabel } from "@/lib/agentLabel";
import { ChatClients } from "@/features/chat/ChatClients";
import { mergeHistory } from "@/features/chat/history";
import type { Chat as ConsoleChat, ChatStatus } from "@/api/chats";
import {
  ArrowUp,
  SlidersHorizontal,
  ArrowUpRight,
  Bot,
  Check,
  ChevronDown,
  Clipboard,
  CornerDownRight,
  Download,
  Files,
  FilePlus2,
  Layers,
  LoaderCircle,
  MessageSquare,
  Plus,
  RefreshCw,
  Search,
  Square,
  Terminal,
  X,
} from "lucide-react";
import {
  ManagedAgentClient,
  PERSONAL_AGENT,
  Fault,
  type ManagedAgent,
  type ManagedSnapshot,
  type ManagedView,
  type PersonalDevice,
  type Data,
} from "@agentscope-ai/managed-agents-sdk";
import { SessionSettings } from "./personal-settings";
import { TaskCenter } from "./task-center";
import { Members, roleNames } from "./session-members";
import "./personal.css";

const labels: Record<string, string> = {
  running: "执行中",
  queued: "排队中",
  succeeded: "已完成",
  waiting: "等待中",
  canceled: "已取消",
  failed: "执行失败",
  pending: "待执行",
  cancelled: "已取消",
  denied: "已拒绝",
  dispatched: "执行中",
};
const reason = (e: unknown) => (e instanceof Error ? e.message : String(e));
const busy = (status: string) =>
  !["succeeded", "failed", "canceled"].includes(status);
function Mark() {
  return (
    <span className="mark">
      <Layers size={19} />
    </span>
  );
}
function useDevices(client: ManagedAgentClient, enabled = true) {
  const [list, set] = useState<PersonalDevice[]>(),
    [error, fail] = useState("");
  useEffect(() => {
    if (!enabled) return;
    let alive = true;
    const refresh = async () => {
      try {
        const rows = await client.devices();
        if (alive) {
          set(rows);
          fail("");
        }
      } catch (e) {
        if (alive) fail(reason(e));
      }
    };
    void refresh();
    const timer = setInterval(() => {
      if (!document.hidden) void refresh();
    }, 5000);
    return () => {
      alive = false;
      clearInterval(timer);
    };
  }, [client, enabled]);
  return { list, error };
}
const deviceTools = new Map([
  ["device_read_file", "读取文件"],
  ["device_search", "搜索文件内容"],
  ["device_list_files", "列出文件"],
  ["device_write_file", "新建文件"],
  ["device_execute", "执行本机命令"],
  ["device_mcp", "调用本机 MCP"],
]);

function DeviceSelector({ client }: { client: ManagedAgentClient }) {
  const { list, error } = useDevices(client);
  const [selected, select] = useState(""),
    [issue, fail] = useState("");
  const target = list?.find((d) => d.id === selected);
  return (
    <div className="device-picker">
      <label>
        工具执行位置
        <select
          aria-label="工具执行位置"
          name="device"
          value={selected}
          onChange={(e) => {
            select(e.target.value);
            fail("");
          }}
        >
          <option value="">仅托管环境</option>
          {list?.map((d) => (
            <option key={d.id} value={d.id}>
              托管环境 + {d.name} · {d.online ? "在线" : "离线"}
            </option>
          ))}
          {selected && !target && (
            <option value={selected}>设备已撤销，请重新选择</option>
          )}
        </select>
      </label>
      {target ? (
        <div className="row">
          <small>
            {(target.capabilities ?? ["device_read_file"])
              .map((name) => deviceTools.get(name) ?? name)
              .join("、")}。每次调用均需审批，离线时任务等待设备上线。
          </small>
          <button
            type="button"
            onClick={async () => {
              if (
                !confirm(
                  "撤销 " +
                    target.name +
                    " 的访问权限？等待该设备的调用将失败。",
                )
              )
                return;
              try {
                await client.revokeDevice(target.id);
                select("");
              } catch (e) {
                fail(reason(e));
              }
            }}
          >
            撤销配对
          </button>
        </div>
      ) : (
        <details>
          <summary>如何连接个人设备</summary>
          <small>
            在设备上登录 CLI，指定一个专用目录，配对后保持进程运行。
          </small>
          <pre>
            tools/managed-native.sh cli device pair laptop --root ./notes{"\n"}
            tools/managed-native.sh cli device run &lt;设备 ID&gt;
          </pre>
        </details>
      )}
      {(error || issue) && <p role="alert">{error || issue}</p>}
    </div>
  );
}
type ManagedChat = {
  chat: ConsoleChat;
  actions: ReactNode;
  retry?: { text: string; key?: string };
  submit: (message: string, key: string) => Promise<void>;
};

function Chat({
  client,
  id,
  expire,
  onModel,
  managed,
}: {
  onModel: (info: { id: string; model: ManagedView["model"] }) => void;
  managed?: ManagedChat;
  client: ManagedAgentClient;
  id: string;
  expire: () => void;
}) {
  const session = useMemo(() => client.open(id), [client, id]);
  const readOnly = !!managed && managed.chat.status !== "active";
  const [state, setState] = useState<ManagedSnapshot>(),
    [connection, connect] = useState("连接中"),
    [draft, edit] = useState(managed?.retry?.text ?? "");
  const [error, fail] = useState(""),
    [working, setWorking] = useState(false),
    [steering, steer] = useState("");
  const [files, setFiles] = useState<Data[]>(),
    [copied, copy] = useState(false),
    [retry, reload] = useState(0);
  const [preview, setPreview] = useState<{ turn: string; text: string }>();
  const scroller = useRef<HTMLDivElement>(null),
    bottom = useRef(true),
    request = useRef<string>(managed?.retry?.key ?? crypto.randomUUID());
  const accept = (snapshot: ManagedSnapshot) =>
    setState((old) =>
      !old || BigInt(snapshot.sequence) >= BigInt(old.sequence)
        ? snapshot
        : old,
    );
  function problem(e: unknown) {
    if (e instanceof Fault && e.status === 401) expire();
    if (e instanceof Fault && [403, 404].includes(e.status)) {
      setState(undefined);
      setFiles(undefined);
    }
    fail(reason(e));
  }
  useEffect(() => {
    // A disconnected tab may retain a half-open SSE connection indefinitely.
    const resume = () => {
      fail("");
      reload((n) => n + 1);
    };
    const offline = () => connect("离线");
    window.addEventListener("online", resume);
    window.addEventListener("offline", offline);
    return () => {
      window.removeEventListener("online", resume);
      window.removeEventListener("offline", offline);
    };
  }, []);
  useEffect(() => {
    const abort = new AbortController(),
      { signal } = abort;
    async function sync() {
      const { snapshot } = await session.bootstrap(signal);
      if (signal.aborted) return;
      accept(snapshot);
      onModel({ id, model: snapshot.model });
      let covered = BigInt(snapshot.sequence);
      for await (const event of session.watch({
        signal,
        cursor: snapshot.cursor,
        sequence: snapshot.sequence,
        preview: true,
        onConnection: (s) =>
          connect(s === "connected" ? "实时同步" : "正在重连"),
      })) {
        if (signal.aborted) return;
        if (event.type === "preview") {
          const v = event.preview;
          setPreview((old) => ({
            turn: v.turnId,
            text:
              (old && old.turn === v.turnId && v.type !== "message.started"
                ? old.text
                : "") + (v.data?.text ?? ""),
          }));
          continue;
        }
        if (
          event.type === "committed" &&
          BigInt(event.event.sequence) <= covered
        )
          continue;
        const next =
          event.type === "snapshot"
            ? event.snapshot
            : await session.snapshot(signal);
        covered = BigInt(next.sequence);
        accept(next);
        setPreview((old) =>
          next.turns.some((t) => t.turnId === old?.turn && busy(t.status))
            ? old
            : undefined,
        );
      }
    }
    void sync().catch((e) => {
      if (!signal.aborted) {
        if (e instanceof TypeError) {
          connect("正在重连");
          setTimeout(() => {
            if (!signal.aborted) reload((n) => n + 1);
          }, 1200);
        } else {
          problem(e);
          connect("已断开");
        }
      }
    });
    return () => abort.abort();
  }, [session, retry, id, onModel]);
  useEffect(() => {
    const panel = scroller.current;
    if (panel && bottom.current) panel.scrollTop = panel.scrollHeight;
  }, [state, preview]);
  const canSubmit =
    !readOnly && state &&
    (!state.collaborative ||
      state.role === "owner" ||
      state.role === "contributor");
  const canApprove =
    !readOnly && state &&
    (!state.collaborative ||
      state.role === "owner" ||
      state.role === "approver");
  const devices = useDevices(client, !!state?.deviceId);
  const device = devices.list?.find((d) => d.id === state?.deviceId);
  const active = state?.turns.find(
    (t) => busy(t.status) && t.status !== "queued",
  );
  const waitingForDevice =
    active &&
    state?.tools.some(
      (tool) =>
        tool.turnId === active.turnId &&
        deviceTools.has(tool.name) &&
        ["running", "dispatched"].includes(tool.status),
    );
  const target = active?.turnId === steering ? steering : "";
  async function act(action: () => Promise<unknown>) {
    if (working) return;
    setWorking(true);
    fail("");
    try {
      await action();
      accept(await session.snapshot());
    } catch (e) {
      problem(e);
      if (e instanceof Fault && e.status === 409) reload((n) => n + 1);
    } finally {
      setWorking(false);
    }
  }
  async function send() {
    const input = draft.trim();
    if (!input) return;
    await act(async () => {
      if (steering && !target) {
        steer("");
        request.current = crypto.randomUUID();
        throw Error("当前任务已结束。再次发送将作为新问题。");
      }
      if (target) await session.steer(target, input, request.current);
      else if (managed) await managed.submit(input, request.current);
      else await session.submit(input, { requestId: request.current });
      edit("");
      steer("");
      bottom.current = true;
      request.current = crypto.randomUUID();
    });
  }
  return (
    <>
      <div className="sessionbar">
        <span>
          <i className={connection === "实时同步" ? "online" : ""} />
          {connection}
          {state && " · v" + state.version}
        </span>
        <button
          title="重新同步"
          onClick={() => {
            fail("");
            reload((n) => n + 1);
          }}
        >
          <RefreshCw size={15} />
        </button>
        <button
          onClick={() =>
            void act(async () => {
              const link = new URL(location.href);
              if (state?.collaborative) {
                link.searchParams.delete("namespace");
                link.searchParams.delete("tenant");
              }
              await navigator.clipboard.writeText(link.href);
              copy(true);
              setTimeout(() => copy(false), 2000);
            })
          }
        >
          <Clipboard size={15} />
          {copied ? "已复制" : "复制链接"}
        </button>
        {state && !state.collaborative && (
          <button
            disabled={working}
            onClick={() =>
              void act(async () =>
                setFiles(files ? undefined : await session.allArtifacts()),
              )
            }
          >
            <Files size={16} />
            产物
          </button>
        )}
      </div>
      {state?.role && <Members session={session} role={state.role} />}
      {state?.deviceId && (
        <div className="device-status">
          <b>{device?.name ?? "个人设备"}</b> ·{" "}
          {devices.error
            ? "状态不可用"
            : !devices.list
              ? "正在连接"
              : !device
                ? "配对已撤销"
                : device.online
                  ? "在线"
                  : "离线"}
          {waitingForDevice && !!device?.pending && (
            <span>
              {" "}
              · {device.online ? "正在等待设备返回结果" : "等待设备上线"}
            </span>
          )}
        </div>
      )}
      {files && (
        <div className="tray">
          {files.length === 0
            ? "暂无已发布的产物"
            : files.map((f) => (
                <button
                  key={f.id}
                  disabled={working}
                  onClick={() =>
                    void act(async () => {
                      const file = await session.download(f.fileId);
                      const link = document.createElement("a");
                      link.href = URL.createObjectURL(
                        new Blob([
                          Uint8Array.from(atob(file.base64), (c) =>
                            c.charCodeAt(0),
                          ),
                        ]),
                      );
                      link.download = file.name;
                      link.click();
                      setTimeout(() => URL.revokeObjectURL(link.href), 5000);
                    })
                  }
                >
                  <Download size={16} />
                  {f.name || f.fileId}
                </button>
              ))}
        </div>
      )}
      <div
        className="timeline"
        ref={scroller}
        onScroll={(e) => {
          const el = e.currentTarget;
          bottom.current =
            el.scrollHeight - el.clientHeight - el.scrollTop < 100;
        }}
      >
        <div className="column">
          {state && !state.turns.length && (
            <div className="blank">
              <Mark />
              <h2>想从哪里开始？</h2>
              <p>
                {state?.role && !canSubmit
                  ? "共享成员发起任务后，进展会显示在这里。"
                  : "发起任务后，可以在其他终端继续查看和操作。"}
              </p>
            </div>
          )}
          {state?.turns.map((t) => (
            <article key={t.turnId} data-turn={t.turnId}>
              {t.author && (
                <small className="turn-author">
                  {t.author.username}
                  {t.author.channel && " · " + t.author.channel}
                </small>
              )}
              <div className="prompt">{t.input}</div>
              <div className="row">
                <Bot size={19} />
                <b>Agent</b>
                <small>
                  {state.interactions.some((i) => i.turnId === t.turnId)
                    ? "等待审批"
                    : (labels[t.status] ?? t.status)}
                </small>
                {t.threadId !== "main" && <small>{t.threadId}</small>}
                {!readOnly && !state.collaborative &&
                  t.status === "queued" &&
                  active &&
                  t.threadId === active.threadId && (
                    <button
                      disabled={working}
                      onClick={() =>
                        void act(() =>
                          session.convertQueuedToSteer(
                            t.turnId,
                            active.turnId,
                            t.inputRevision,
                          ),
                        )
                      }
                    >
                      <CornerDownRight size={14} />
                      改为补充指令
                    </button>
                  )}
                {t.waiting && t.status === "waiting" && (
                  <small>
                    {String(
                      t.waiting.reason ?? t.waiting.type ?? "等待外部结果",
                    )}
                  </small>
                )}
                {!readOnly && (!state.collaborative || state.role === "owner") &&
                  busy(t.status) && (
                    <button
                      disabled={working || t.cancellationRequested}
                      onClick={() => void act(() => session.cancel(t.turnId))}
                    >
                      <Square size={12} />
                      取消任务
                    </button>
                  )}
              </div>
              {state.notes
                .filter((n) => n.turnId === t.turnId)
                .map((n) => (
                  <div key={n.id} className="note">
                    补充指令 · {n.text}
                  </div>
                ))}
              {state.tools
                .filter((tool) => tool.turnId === t.turnId)
                .map((tool) => (
                  <details key={tool.executionId}>
                    <summary>
                      <Terminal size={15} />
                      {tool.name}
                      <small>{labels[tool.status] ?? tool.status}</small>
                      <ChevronDown size={14} />
                    </summary>
                    <pre>
                      {JSON.stringify(tool.args, null, 2)}
                      {tool.result && "\n" + tool.result}
                    </pre>
                  </details>
                ))}
              {state.interactions
                .filter((i) => i.turnId === t.turnId)
                .map((i) => (
                  <div className="approval" key={i.interactionId}>
                    <strong>允许执行 {i.name} 吗？</strong>
                    {deviceTools.has(i.name) && (
                      <p>
                        {device?.name ?? "已配对的设备"} 将执行“{deviceTools.get(i.name)}”，
                        结果会发回托管会话，供模型读取。
                        {i.name === "device_execute" &&
                          "命令以本机用户身份执行，可访问配对目录以外的内容。"}
                        {i.name !== "device_read_file" && i.name !== "device_search" &&
                          "批准后还需在设备上确认。"}
                      </p>
                    )}
                    <pre>{JSON.stringify(i.args, null, 2)}</pre>
                    {canApprove ? (
                      <div className="row">
                        <button
                          disabled={working}
                          className="primary"
                          onClick={() =>
                            void act(() =>
                              session.approve(t.turnId, i.interactionId, true),
                            )
                          }
                        >
                          <Check size={15} />
                          允许一次
                        </button>
                        <button
                          disabled={working}
                          onClick={() =>
                            void act(() =>
                              session.approve(t.turnId, i.interactionId, false),
                            )
                          }
                        >
                          拒绝
                        </button>
                      </div>
                    ) : (
                      <small>等待有权限的成员审批</small>
                    )}
                  </div>
                ))}
              <div className="answer">
                {t.output || (preview?.turn === t.turnId ? preview.text : "")}
              </div>
              {t.error != null && (
                <p role="alert">
                  {typeof t.error === "string"
                    ? t.error
                    : JSON.stringify(t.error)}
                </p>
              )}
            </article>
          ))}
        </div>
      </div>
      <div className="bottom column">
        {error && <p role="alert">{error}</p>}
        {canSubmit && active && (
          <button
            className="steer"
            aria-pressed={!!target}
            onClick={() => {
              steer(target ? "" : active.turnId);
              request.current = crypto.randomUUID();
            }}
          >
            <CornerDownRight size={16} />
            {target ? "已切换到补充指令，点击改为排队" : "给当前任务补充指令"}
          </button>
        )}
        {canSubmit && (
          <form
            className="composer"
            onSubmit={(e) => {
              e.preventDefault();
              void send();
            }}
          >
            <textarea
              rows={2}
              aria-label="消息"
              value={draft}
              disabled={working || state?.lifecycle !== "active"}
              onChange={(e) => {
                edit(e.target.value);
                request.current = crypto.randomUUID();
              }}
              placeholder={
                target
                  ? "补充当前任务的要求…"
                  : active
                    ? "发送新问题，排在当前任务之后…"
                    : "给 Agent 发消息…"
              }
              onKeyDown={(e) => {
                if (
                  !e.nativeEvent.isComposing &&
                  e.key === "Enter" &&
                  !e.shiftKey
                ) {
                  e.preventDefault();
                  void send();
                }
              }}
            />
            <button
              className="primary"
              aria-label="发送"
              disabled={
                working || !draft.trim() || state?.lifecycle !== "active"
              }
            >
              {working ? <LoaderCircle size={18} /> : <ArrowUp size={18} />}
            </button>
          </form>
        )}
        <small>
          {readOnly ? "当前会话只读，恢复后可继续对话" : state?.role && !canSubmit
            ? roleNames[state.role] +
              " · " +
              (canApprove ? "可以查看对话并处理审批" : "可以查看对话和任务进展")
            : state?.lifecycle === "archived"
              ? "已归档 · 在会话管理中恢复后可继续"
              : "Enter 发送 · Shift + Enter 换行"}
        </small>
      </div>
    </>
  );
}
type Entry = Awaited<ReturnType<ManagedAgentClient["recent"]>>["items"][number];
function sessionDefinition(form: HTMLFormElement) {
  const data = new FormData(form);
  const shared = data.has("collaborative");
  return {
    agentId: String(data.get("agent")),
    title: String(data.get("title")).trim() || "新对话",
    model: String(data.get("model") || "") || undefined,
    version: Number(data.get("version")) || undefined,
    collaborative: shared || undefined,
    teamwork: (shared && data.has("teamwork")) || undefined,
    deviceId: String(data.get("device") || "") || undefined,
    environmentId: String(data.get("environment") || "") || undefined,
  };
}
export default function ChatSessions({
  view, chats, loadingChats, renderChat, hasChatAgents, managed, error: chatError, children,
  agents, onCatalog, onAgentCreated, refreshChats,
}: {
  agents: ManagedAgent[];
  onCatalog: (catalog: ManagedAgent[]) => void;
  view: ChatStatus;
  managed?: ManagedChat;
  chats: ConsoleChat[];
  loadingChats: boolean;
  renderChat: (chat: ConsoleChat) => ReactNode;
  hasChatAgents: boolean;
  onAgentCreated: () => void;
  refreshChats: () => void;
  error: string;
  children: ReactNode;
}) {
  const { tenant, namespace, namespaces, scopedPath, setScope } = useControlPlaneScope();
  const space = namespaces.find((n) => n.tenant === tenant && n.name === namespace);
  const personalSpace = namespaces.find((n) => n.kind === "personal");
  const token = getToken();
  const client = useMemo(
    () => new ManagedAgentClient("", token ?? "", { tenant, name: namespace }),
    [token, tenant, namespace],
  );
  const [params, setParams] = useSearchParams();
  const location = useLocation();
  const id = managed?.chat.runtimeSessionId || (children ? "" : params.get("session") || "");
  const archived = view === "archived";
  const deleted = view === "deleted";
  const leave = () => {
    if (getToken() !== token) return;
    clearToken();
    window.location.replace(signInPath());
  };
  useEffect(() => {
    const syncAccount = () => {
      if (getToken() !== token) window.location.reload();
    };
    window.addEventListener("storage", syncAccount);
    return () => window.removeEventListener("storage", syncAccount);
  }, [token]);
  const [sessions, setSessions] = useState<Entry[]>([]);
  const [agent, pick] = useState(""),
    [search, filter] = useState(""),
    [loading, setLoading] = useState(true),
    [menu, open] = useState(false);
  const [error, fail] = useState(""),
    [initializing, setInitializing] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [createError, setCreateError] = useState("");
  const creating = initializing || submitting;
  const lastCreate = useRef<{ signature: string; requestId: string }>();
  const createVersion = useRef(0);
  const [panel, show] = useState<"session">();
  const [info, setInfo] = useState<{ id: string; model: ManagedView["model"] }>();
  const [revision, bump] = useState(0);
  const personal = agents.find((a) => a.agentKey === PERSONAL_AGENT);
  const selected =
    agents.find((a) => a.id === agent)?.id || personal?.id || agents[0]?.id;
  function invalidateReply() {
    createVersion.current++;
    setSubmitting(false);
    setCreateError("");
  }
  function discardCreate() {
    lastCreate.current = undefined;
    invalidateReply();
  }
  useLayoutEffect(() => discardCreate, [client, location.key]);
  useLayoutEffect(() => invalidateReply, [selected]);
  const [shared, setShared] = useState(false);
  const [inbound, setInbound] = useState(false);
  const [onlyUnread, setUnread] = useState(false);
  const [pages, setPages] = useState<string[]>([]);
  const [next, setNext] = useState<string>();
  const queryKey = JSON.stringify([search, view, inbound, onlyUnread]);
  const seq = useRef(0);
  const [pinned, pin] = useState<Entry>();
  const current =
    sessions.find((s) => s.sessionId === id) ??
    (pinned?.sessionId === id ? pinned : undefined);
  const agentName = (value: string) => {
    const item = agents.find((a) => a.id === value);
    return item ? agentLabel(item.displayName, item.agentKey) : "Agent";
  };
  const refresh = async () => {
    const request = ++seq.current;
    const [catalog, page] = await Promise.all([
      client.agents(),
      deleted ? { items: [], nextCursor: undefined } : client.recent({
        q: search,
        lifecycle: archived ? "archived" : "active",
        sharedOnly: inbound,
        filter: onlyUnread ? "unread" : "all",
        after: pages.at(-1),
        limit: 30,
      }),
    ]);
    // A deep link may point outside the current page. Always check access
    // directly, without scanning pages to find the selected session.
    const v =
      id && !page.items.some((s) => s.sessionId === id)
        ? await client
            .open(id)
            .view()
            .catch(() => undefined)
        : undefined;
    if (request !== seq.current) return;
    pin(
      v
        ? {
            sessionId: v.id,
            agentId: v.agentId,
            title: v.metadata.title || v.id,
            version: v.resource.agentVersion ?? 0,
            createdAt: v.createdAt,
            updatedAt: v.createdAt,
            role: v.role,
            collaborative: v.collaborative,
            teamwork: v.teamwork,
            lifecycle: v.lifecycle,
            unread: false,
            unreadCount: 0,
          }
        : undefined,
    );
    onCatalog(catalog);
    setNext(page.nextCursor);
    setSessions(page.items);
    fail("");
  };
  useEffect(() => {
    setPages((p) => (p.length ? [] : p));
    setNext(undefined);
  }, [queryKey]);
  useEffect(() => {
    const sync = () =>
      void refresh()
        .catch((e) => {
          if (e.status === 401) leave();
          else fail(reason(e));
        })
        .finally(() => setLoading(false));
    const start = window.setTimeout(sync, search ? 220 : 0);
    const timer = setInterval(() => {
      if (!document.hidden) sync();
    }, 15000);
    window.addEventListener("focus", sync);
    return () => {
      seq.current++;
      clearTimeout(start);
      clearInterval(timer);
      window.removeEventListener("focus", sync);
    };
  }, [client, queryKey, pages, id]);
  useEffect(() => {
    open(false);
    show(undefined);
  }, [params]);
  function choose(value: string, status: ChatStatus = view) {
    const next = new URLSearchParams(params);
    for (const key of ["chat", "new", "agent", "session", "run", "view"]) next.delete(key);
    if (value) next.set("session", value);
    if (status !== "active") next.set("view", status);
    setParams(next);
  }
  const rows = mergeHistory(chats, sessions, {
    view, search, inbound, onlyUnread, firstPage: !pages.length, loadingChats,
  });
  async function init() {
    discardCreate();
    setInitializing(true);
    try {
      const { agent } = await client.ensurePersonalAgent();
      pick(agent.id);
      onAgentCreated();
      await refresh();
    } catch (e) {
      fail(reason(e));
    } finally {
      setInitializing(false);
    }
  }
  async function start(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    if (creating) return;
    const form = e.currentTarget;
    const definition = sessionDefinition(form);
    const signature = JSON.stringify(definition);
    const version = ++createVersion.current;
    let intent = lastCreate.current;
    setSubmitting(true);
    setCreateError("");
    try {
      if (intent?.signature !== signature) {
        intent = { signature, requestId: crypto.randomUUID() };
        lastCreate.current = intent;
      }
      const session = await client.createSession({ ...definition, requestId: intent.requestId });
      if (version !== createVersion.current) return;
      // Client guides keep the form mounted, and device revocation can change it without a DOM change event.
      if (form.closest("[hidden]") || signature !== JSON.stringify(sessionDefinition(form))) return;
      discardCreate();
      setShared(false);
      choose(session.sessionId, "active");
    } catch (e) {
      if (version === createVersion.current && signature === JSON.stringify(sessionDefinition(form))) {
        setCreateError(reason(e));
      }
    } finally {
      if (version === createVersion.current) setSubmitting(false);
    }
  }
  return (
    <div lang="zh-CN" className={"session-ui chat-shell" + (menu ? " open" : "")}>
      {menu && (
        <button
          className="shade"
          aria-label="关闭侧栏"
          onClick={() => open(false)}
        />
      )}
      <aside aria-label="会话">
        <div className="brand">
          <button className="primary" onClick={() => choose("", "active")}>
            <Plus size={17} />
            新建会话
          </button>
          <button className="mobile" aria-label="关闭会话列表" onClick={() => open(false)}>
            <X size={16} />
          </button>
        </div>
        {space?.kind !== "personal" && personalSpace && (id || agents.length > 0 || children) && (
          <button onClick={() => setScope(personalSpace.tenant, personalSpace.name)}>
            <Bot size={16} /> 切换到个人空间
          </button>
        )}
        <TaskCenter
          client={client}
          sessions={
            current && !sessions.includes(current)
              ? [current, ...sessions]
              : sessions
          }
          id={id}
          choose={(sessionId) => choose(sessionId, "active")}
        />
        <label className="search">
          <Search size={16} />
          <input
            placeholder="搜索会话"
            value={search}
            onChange={(e) => filter(e.target.value)}
          />
        </label>
        <div className="views" role="group" aria-label="会话状态">
          {(["active", "archived", "deleted"] as const).map((status) => (
            <button key={status} aria-pressed={view === status} onClick={() => {
              setInbound(false);
              setUnread(false);
              choose("", status);
            }}>
              {{ active: "最近", archived: "归档", deleted: "回收站" }[status]}
            </button>
          ))}
        </div>
        {!deleted && <div className="row">
          <button aria-pressed={inbound} onClick={() => setInbound(!inbound)}>
            {inbound ? "显示全部" : "与我共享"}
          </button>
          <button
            aria-pressed={onlyUnread}
            onClick={() => setUnread(!onlyUnread)}
          >
            {onlyUnread ? "全部消息" : "未读"}
          </button>
          <button
            title="刷新会话"
            onClick={() => {
              refreshChats();
              void refresh().catch((e) => fail(reason(e)));
            }}
          >
            <RefreshCw size={14} />
          </button>
        </div>}
        <nav aria-label="会话记录">
          {rows.map((s) => "runtimeKind" in s ? (
            <div key={s.id} className="console-chat">{renderChat(s)}</div>
          ) : (
            <button
              key={s.sessionId}
              aria-current={id === s.sessionId}
              onClick={() => choose(s.sessionId)}
            >
              <MessageSquare size={16} />
              <span>
                {s.title}
                <small>
                  {s.unread && <b>{s.unreadCount} 未读 · </b>}
                  {s.role
                    ? "共享 · " + roleNames[s.role]
                    : agentName(s.agentId) + " · v" + s.version}
                </small>
              </span>
            </button>
          ))}
          {!loading && !loadingChats && !rows.length && (
            <p>{deleted ? "回收站是空的" : search || onlyUnread || inbound ? "没有匹配的会话" : archived ? "还没有已归档的会话" : "这个空间还没有会话"}</p>
          )}
        </nav>
        {(pages.length > 0 || next) && (
          <div className="row">
            {pages.length > 0 && (
              <button onClick={() => setPages((p) => p.slice(0, -1))}>
                上一页
              </button>
            )}
            {next && (
              <button onClick={() => setPages((p) => [...p, next])}>
                下一页
              </button>
            )}
          </div>
        )}
      </aside>
      <ChatClients
        external={params.has("chat") && !managed}
        session={current || managed ? {
          id,
          title: managed?.chat.title ?? current?.title ?? "会话",
          chatId: managed?.chat.id,
          agent: managed?.chat.agentName ?? (current && agentName(current.agentId)),
          shared: current?.collaborative,
          readOnly: view !== "active" || current?.lifecycle === "archived" ||
            current?.role === "viewer" || current?.role === "approver",
        } : undefined}
      >
      <section className="work">
        {chatError && <p role="alert">{chatError}</p>}
        {children ? (
          <>
            <button className="mobile" aria-label="会话列表" onClick={() => open(true)}>
              <MessageSquare size={18} /> 会话列表
            </button>
            <div className="console-chat flex min-h-0 flex-1 flex-col overflow-auto p-4 sm:p-6" lang="en">
              {children}
            </div>
          </>
        ) : <>
        <header>
          <button
            aria-label="会话列表"
            className="mobile"
            onClick={() => open(true)}
          >
            <MessageSquare size={18} />
          </button>
          <b>{managed?.chat.title ?? (id ? current?.title ?? "会话" : "新建会话")}</b>
          {(current || (!id && selected)) && (
            <small className="session-agent">
              {current?.collaborative && !agents.some(a => a.id === current.agentId) ?
                agentName(current.agentId) :
                <Link title="查看 Agent 定义" to={scopedPath(`/agent-center/agents/${encodeURIComponent(current?.agentId || selected!)}/definition/behavior`)}>
                  {managed?.chat.agentName ?? agentName(current?.agentId || selected!)}
                </Link>}
              {current?.version ? ` · v${current.version}` : ""}
              {info?.id === id && info.model && <span title={info.model.provider + " / " + info.model.alias}> · {info.model.id}</span>}
            </small>
          )}
          <div className="actions">
            {id && current && !current.collaborative && current.lifecycle === "active" && !managed && view === "active" && (
              <Link
                className="issue-link"
                title="将目标交给 Agent、团队或工作流跟进。会话消息不会自动复制。"
                aria-label="创建 Issue"
                target="_blank"
                rel="noreferrer"
                to={scopedPath(`/work/issues?new=1&fromSession=${encodeURIComponent(id)}`)}
              >
                <FilePlus2 size={16} />
                <span>创建 Issue</span>
              </Link>
            )}
            {id && current && !current.collaborative && !managed && (
              <button
                title="会话管理"
                aria-label="会话管理"
                onClick={() => show("session")}
              >
                <SlidersHorizontal size={17} />
                <span>会话管理</span>
              </button>
            )}
          </div>
        </header>
        {managed && <div className="console-chat overflow-auto px-4 pb-2 sm:px-6">{managed.actions}</div>}
        {error && <p role="alert">{error}</p>}
        {id ? (
          <Chat
            key={id + ":" + revision}
            id={id}
            client={client}
            onModel={setInfo}
            expire={leave}
            managed={managed}
          />
        ) : (
          <div className="new">
            <form onSubmit={start} onChange={e => {
              const intent = lastCreate.current;
              if (intent && intent.signature !== JSON.stringify(sessionDefinition(e.currentTarget))) invalidateReply();
            }}>
              <h1>开始一段对话</h1>
              <p className="text-sm">与同一个 Agent 跨端协作，在网页、终端、编辑器或手机上接着处理任务。</p>
              {loading ? (
                <p>正在获取 Agent…</p>
              ) : agents.length ? (
                <>
                  <label>
                    Agent
                    <select
                      aria-label="Agent"
                      name="agent"
                      value={selected}
                      onChange={(e) => pick(e.target.value)}
                    >
                      {agents.map((a) => (
                        <option value={a.id} key={a.id}>
                          {agentLabel(a.displayName, a.agentKey)}
                        </option>
                      ))}
                    </select>
                  </label>
                  <ModelSelect key={selected} session />
                  <label>
                    会话标题
                    <input name="title" placeholder="新对话" maxLength={160} />
                  </label>
                  {space?.kind === "personal" && (
                    <>
                      <label className="shared-choice">
                        <input
                          type="checkbox"
                          name="collaborative"
                          checked={shared}
                          onChange={(e) => setShared(e.target.checked)}
                        />
                        创建共享会话
                      </label>
                      {shared ? (
                        <>
                          <small>
                            默认仅共享讨论和确认。个人记忆、工具、凭据和设备保持私有。
                          </small>
                          <label className="shared-choice">
                            <input type="checkbox" name="teamwork" />
                            启用已发布的团队任务
                          </label>
                          <small>
                            仅加载 team.json
                            声明的知识和角色。经审批后可在所有者的空间创建工单。
                          </small>
                        </>
                      ) : (
                        <DeviceSelector client={client} />
                      )}
                    </>
                  )}
                  {!shared && (
                    <SessionOptions
                      key={selected}
                      client={client}
                      agent={selected}
                    />
                  )}
                  {createError && <p role="alert">{createError}</p>}
                  <button className="primary" disabled={creating}>
                    创建会话
                    <ArrowUpRight size={16} />
                  </button>
                </>
              ) : space?.kind === "personal" ? (
                <p>创建 Agent 后即可开始对话。平台会自动配置记忆库、工作区和执行环境。</p>
              ) : (
                <>
                  <p>当前空间还没有可用的 Agent。</p>
                  {personalSpace && (
                    <button type="button" className="primary" onClick={() => setScope(personalSpace.tenant, personalSpace.name)}>
                      在个人空间开始对话
                    </button>
                  )}
                </>
              )}
              {!loading && !personal && space?.kind === "personal" && (
                <button
                  type="button"
                  disabled={creating}
                  className={agents.length ? "" : "primary"}
                  onClick={init}
                >
                  <Plus size={16} />
                  创建 Agent
                </button>
              )}
              <div className="new-links">
                {hasChatAgents && (
                  <Link to={scopedPath("/work/chat?new=1")}>
                    快速对话 <ArrowUpRight size={14} />
                  </Link>
                )}
                <Link to={scopedPath("/agent-center/agents")}>
                  管理 Agent <ArrowUpRight size={14} />
                </Link>
              </div>
            </form>
          </div>
        )}
        </>}
      </section>
      </ChatClients>
      {panel === "session" && id && (
        <SessionSettings
          session={client.open(id)}
          open={async (next) => {
            await refresh();
            choose(next, "active");
            bump((n) => n + 1);
            show(undefined);
          }}
          close={() => show(undefined)}
        />
      )}
    </div>
  );
}
function SessionOptions({
  client,
  agent,
}: {
  client: ManagedAgentClient;
  agent: string;
}) {
  const [versions, set] = useState<number[]>(),
    [env, load] = useState<{ id: string; name: string; type: string }[]>([]),
    [environmentId, setEnvironmentId] = useState(""),
    [error, fail] = useState("");
  const selfHosted = environmentId !== "" && env.some((e) => e.id === environmentId && e.type === "self_hosted");
  const hintId = useId();
  return (
    <details
      onToggle={(e) => {
        if (e.currentTarget.open && !versions)
          void Promise.all([client.agentVersions(agent), client.environments()])
            .then(([v, items]) => {
              set(v.versions.map((r) => r.version));
              load(items);
            })
            .catch((e) => fail(reason(e)));
      }}
    >
      <summary>版本与执行环境</summary>
      {error && <p role="alert">{error}</p>}
      <label>
        Agent 版本
        <select name="version">
          <option value="">当前版本</option>
          {versions?.map((v) => (
            <option key={v} value={v}>
              v{v}
            </option>
          ))}
        </select>
      </label>
      <label>
        执行环境
        <select
          name="environment"
          value={environmentId}
          onChange={(e) => setEnvironmentId(e.target.value)}
          aria-describedby={selfHosted ? hintId : undefined}
        >
          <option value="">Agent 默认环境</option>
          {env.map((e) => (
            <option key={e.id} value={e.id}>
              {e.name}
            </option>
          ))}
        </select>
      </label>
      <div id={hintId} role="status">
        {selfHosted && (
          <p className="px-3 py-2 text-sm">
            已选择自托管环境。Managed Durable 支持 cloud 和 local，自托管环境需要服务端支持。
          </p>
        )}
      </div>
    </details>
  );
}
