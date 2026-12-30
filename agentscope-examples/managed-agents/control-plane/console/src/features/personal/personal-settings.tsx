import {
  useEffect,
  useRef,
  useState,
  type ReactNode,
} from "react";
import { submit, str } from "@/lib/formFields";
import { X, Check, RotateCw, GitBranch } from "lucide-react";
import {
  Fault,
  type ManagedSession,
  type ManagedCheckpoint,
  type Data,
} from "@agentscope-ai/managed-agents-sdk";

export type Action = (task: () => Promise<unknown>, note?: string) => void;
export function Window({
  initialTab,
  title,
  tabs,
  close,
  onConflictRefresh,
  children,
}: {
  title: string;
  initialTab?: string;
  tabs: string[];
  close: () => void;
  onConflictRefresh?: (tab: string) => void;
  children: (tab: string, act: Action, refresh: number) => ReactNode;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  const [tab, select] = useState(initialTab ?? tabs[0]),
    [busy, setBusy] = useState(false),
    [note, notify] = useState(""),
    [error, fail] = useState<Error>(),
    [rev, bump] = useState(0);
  useEffect(() => {
    const dialog = ref.current!;
    dialog.showModal();
    return () => dialog.close();
  }, []);
  const act: Action = async (task, note) => {
    if (busy) return;
    setBusy(true);
    fail(undefined);
    notify("");
    try {
      await task();
      if (note) {
        notify(note);
        bump((n) => n + 1);
      }
    } catch (err) {
      fail(err instanceof Error ? err : new Error(String(err)));
    } finally {
      setBusy(false);
    }
  };
  const conflict = error instanceof Fault && error.status === 409;
  return (
    <dialog ref={ref} className="settings" aria-label={title} onCancel={close}>
      <div className="row">
        <h2>{title}</h2>
        <button
          aria-label="刷新设置"
          disabled={busy}
          onClick={() => {
            if (conflict) onConflictRefresh?.(tab);
            bump((n) => n + 1);
            fail(undefined);
            notify("");
          }}
        >
          <RotateCw size={16} />
        </button>
        <button aria-label="关闭设置" onClick={close}>
          <X size={18} />
        </button>
      </div>
      <div className="tabs">
        {tabs.map((t) => (
          <button
            disabled={busy}
            key={t}
            aria-pressed={tab === t}
            onClick={() => {
              notify("");
              fail(undefined);
              select(t);
            }}
          >
            {t}
          </button>
        ))}
      </div>
      {error && <p role="alert">{conflict && "操作冲突，请刷新后核对。"}{error.message}</p>}
      {note && (
        <div className="row success" role="status">
          <Check size={16} />
          {note}
        </div>
      )}
      <fieldset disabled={busy} key={tab + rev}>
        {children(tab, act, rev)}
      </fieldset>
    </dialog>
  );
}

// A tab owns its requests. A late response from the previous selection cannot edit the new one.
export function Load<T>({
  read,
  children,
}: {
  read: () => Promise<T>;
  children: (data: T) => ReactNode;
}) {
  const [row, put] = useState<{ value: T }>(),
    [error, fail] = useState("");
  const pending = useRef<Promise<T>>();
  useEffect(() => {
    let alive = true;
    // StrictMode replays the effect on the same instance while its read is in flight.
    pending.current ??= read().finally(() => { pending.current = undefined; });
    pending.current.then(
      (value) => {
        if (alive) put({ value });
      },
      (err) => {
        if (alive) fail(err.message);
      },
    );
    return () => {
      alive = false;
    };
  }, []);
  if (error) return <p role="alert">{error}</p>;
  return row ? <>{children(row.value)}</> : <p>正在读取…</p>;
}
function Records({
  session: s,
  act,
}: {
  session: ManagedSession;
  act: Action;
}) {
  const [id, inspect] = useState(""),
    [kind, choose] = useState("消息"),
    [cursors, page] = useState<string[]>([]);
  const read = async () => {
    const at = cursors.at(-1);
    if (kind === "事件") {
      const r = await s.listEvents(at, 25);
      return {
        items: r.events,
        cursor: r.events.length === 25 ? r.cursor : null,
      };
    }
    return kind === "消息" ? s.listMessages(at, 25) : s.listRuns(at, 25);
  };
  return (
    <>
      <form
        className="row"
        onSubmit={submit((f) => inspect(str(f, "request")))}
      >
        <input
          placeholder="请求 ID"
          aria-label="请求 ID"
          name="request"
          required
        />
        <button>查询回执</button>
      </form>
      {id && (
        <Load key={id} read={() => s.receipt(id)}>
          {(data) => <pre>{JSON.stringify(data, null, 2)}</pre>}
        </Load>
      )}
      <div className="row">
        {["消息", "任务", "事件"].map((v) => (
          <button
            key={v}
            aria-pressed={kind === v}
            onClick={() => {
              choose(v);
              page([]);
            }}
          >
            {v}
          </button>
        ))}
      </div>
      <Load key={kind + cursors.length} read={read}>
        {({ items, cursor }) => (
          <>
            {!items.length && <p>暂无记录</p>}
            {items.map((v: Data, i) => (
              <details key={i}>
                <summary>
                  {v.type || v.status || v.text || v.message?.name || "消息"} ·{" "}
                  {v.sequence || v.runId}
                </summary>
                <pre>{JSON.stringify(v, null, 2)}</pre>
                {kind === "任务" && (
                  <>
                    <Load read={() => s.usage(v.runId)}>
                      {(u) => <small>调用模型 {u.modelCalls} 次</small>}
                    </Load>
                    {["RUNNING", "WAITING", "SUSPENDED"].includes(v.status) && (
                      <div className="row">
                        <button
                          onClick={() => {
                            const input = prompt("补充上下文");
                            if (input)
                              act(() => s.inject(v.runId, input), "已注入");
                          }}
                        >
                          补充上下文
                        </button>
                        <button
                          onClick={() => {
                            const key = prompt("信号名称");
                            if (key) {
                              const value = prompt("信号值");
                              if (value !== null)
                                act(
                                  () => s.signal(v.runId, key, value),
                                  "已发送",
                                );
                            }
                          }}
                        >
                          发送信号
                        </button>
                        <button
                          onClick={() => {
                            const key = prompt("待撤回的信号 ID");
                            if (key)
                              act(() => s.withdraw(v.runId, key), "已撤回");
                          }}
                        >
                          撤回信号
                        </button>
                        <button
                          onClick={() =>
                            act(
                              () => s.resume(v.runId, v.revision),
                              "已请求恢复",
                            )
                          }
                        >
                          恢复任务
                        </button>
                      </div>
                    )}
                  </>
                )}
              </details>
            ))}
            <div className="row">
              <button
                disabled={!cursors.length}
                onClick={() => page(cursors.slice(0, -1))}
              >
                上一页
              </button>
              <button
                disabled={!cursor}
                onClick={() => cursor && page([...cursors, cursor])}
              >
                下一页
              </button>
            </div>
          </>
        )}
      </Load>
    </>
  );
}

async function points(s: ManagedSession) {
  const rows: ManagedCheckpoint[] = [];
  for (;;) {
    const last = Number(rows.at(-1)?.position || 0);
    const result = await s.checkpoints(last);
    if (!result.length) break;
    if (Number(result.at(-1)?.position) <= last)
      throw Error("检查点游标未前进");
    rows.push(...result);
    if (result.length < 100) break;
  }
  return rows.reverse();
}
function SessionFiles({ s, act }: { s: ManagedSession; act: Action }) {
  return (
    <>
      <form
        onSubmit={submit((f) =>
          act(async () => {
            const file = f.get("file") as File;
            const base64 = await new Promise<string>((resolve, reject) => {
              const r = new FileReader();
              r.onload = () => resolve(String(r.result).split(",")[1]);
              r.onerror = () => reject(r.error);
              r.readAsDataURL(file);
            });
            await s.upload(file.name, base64, file.type || undefined);
          }, "文件已上传"),
        )}
      >
        <label>
          上传会话文件
          <input type="file" name="file" required />
        </label>
        <button className="primary">上传</button>
      </form>
      <Load read={() => Promise.all([s.allFiles(), s.allArtifacts()])}>
        {([files, artifacts]) =>
          files.map((f) => {
            const a = artifacts.find((v) => v.fileId === f.id);
            return (
              <div key={f.id} className="row">
                <span>{f.name}</span>
                <small>{f.size} B</small>
                {a ? (
                  <button
                    onClick={() => {
                      if (confirm("撤下该产物？"))
                        act(() => s.deleteArtifact(a.id), "已撤下");
                    }}
                  >
                    撤下产物
                  </button>
                ) : (
                  <button onClick={() => act(() => s.publish(f.id), "已发布")}>
                    发布为产物
                  </button>
                )}
              </div>
            );
          })
        }
      </Load>
    </>
  );
}
export function SessionSettings({
  session: s,
  close,
  open,
}: {
  session: ManagedSession;
  close: () => void;
  open: (id: string) => Promise<void>;
}) {
  return (
    <Window
      title="会话管理"
      tabs={["会话", "记录", "检查点", "文件", "用量"]}
      close={close}
    >
      {(tab, act) => (
        <Load read={() => s.bootstrap()}>
          {({ snapshot: v, capabilities: c }) => {
            if (tab === "记录") return <Records session={s} act={act} />;
            if (tab === "用量")
              return (
                <Load read={() => Promise.all([s.budget(), s.usage()])}>
                  {([b, u]) => (
                    <form
                      onSubmit={submit((f) =>
                        act(
                          () => s.setBudget(Number(f.get("limit")), b.revision),
                          "已更新用量上限",
                        ),
                      )}
                    >
                      <p>此会话已调用模型 {u.modelCalls} 次</p>
                      <label>
                        模型调用上限
                        <input
                          required
                          name="limit"
                          type="number"
                          min={1}
                          defaultValue={b.maxModelCalls}
                        />
                      </label>
                      <button className="primary">保存上限</button>
                    </form>
                  )}
                </Load>
              );
            if (tab === "文件")
              return c.files ? (
                <SessionFiles s={s} act={act} />
              ) : (
                <p>当前环境不支持会话文件。</p>
              );
            if (tab === "检查点")
              return c.checkpoints ? (
                <Load read={() => points(s)}>
                  {(items) => (
                    <>
                      <p>
                        分支从当前选定的上下文开始独立对话。只能选择没有未完成操作的检查点。回退不会撤销已经执行的外部操作。
                      </p>
                      {!items.length && <p>还没有检查点</p>}
                      {items.map((p) => (
                        <div className="row" key={p.position}>
                          <b>位置 {p.position}</b>
                          {c.fork && (
                            <button
                              onClick={() =>
                                act(async () => {
                                  const b = await s.fork(Number(p.position));
                                  await open(b.sessionId);
                                })
                              }
                            >
                              <GitBranch size={15} />
                              创建分支
                            </button>
                          )}
                          {c.restore && p !== items[0] && (
                            <button
                              className="danger"
                              onClick={() => {
                                if (
                                  confirm(
                                    "确认将当前会话恢复到位置 " +
                                      p.position +
                                      "？",
                                  )
                                )
                                  act(async () => {
                                    await s.restore(
                                      Number(p.position),
                                      Number(items[0].position),
                                    );
                                    await open(v.sessionId);
                                  });
                              }}
                            >
                              回退
                            </button>
                          )}
                        </div>
                      ))}
                    </>
                  )}
                </Load>
              ) : (
                <p>当前环境不支持检查点。</p>
              );
            const archived = v.lifecycle === "archived";
            return (
              <>
                <small>
                  会话 ID · {v.sessionId} · Agent v{v.version}
                </small>
                <form
                  onSubmit={submit((f) =>
                    act(async () => {
                      await s.rename(str(f, "title"));
                      await open(v.sessionId);
                    }),
                  )}
                >
                  <label>
                    会话名称
                    <input
                      required
                      name="title"
                      maxLength={160}
                      defaultValue={v.title}
                    />
                  </label>
                  <button className="primary">重命名</button>
                </form>
                <div className="row">
                  <button
                    onClick={() => {
                      if (
                        archived ||
                        confirm("归档将取消未完成的任务，确定归档？")
                      )
                        act(async () => {
                          await s.lifecycle(archived ? "active" : "archived");
                          await open(archived ? v.sessionId : "");
                        });
                    }}
                  >
                    {archived ? "恢复会话" : "归档会话"}
                  </button>
                  {archived && (
                    <button
                      className="danger"
                      onClick={() => {
                        if (confirm("永久删除已归档会话？"))
                          act(async () => {
                            await s.lifecycle("deleted");
                            await open("");
                          });
                      }}
                    >
                      删除会话
                    </button>
                  )}
                </div>
              </>
            );
          }}
        </Load>
      )}
    </Window>
  );
}
