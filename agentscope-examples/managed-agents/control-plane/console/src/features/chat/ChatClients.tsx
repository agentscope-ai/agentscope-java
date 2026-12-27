// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
import { useEffect, useId, useState, type ReactNode } from 'react';
import { Link, useLocation } from 'react-router-dom';
import {
  ArrowLeft,
  ArrowUpRight,
  Check,
  Code2,
  Copy,
  MessageSquare,
  Monitor,
  Smartphone,
  Terminal,
} from 'lucide-react';
import { useControlPlaneScope } from '@/app/ScopeContext';
import { Button } from '@/components/ui/button';
import { getUsername } from '@/lib/auth';

const clients = [
  { label: 'Web Chat', icon: MessageSquare },
  { label: 'CLI', icon: Terminal },
  { label: 'Agent SDK', icon: Code2 },
  { label: 'ACP', icon: Monitor },
  { label: 'App', icon: Smartphone },
] as const;

type Client = (typeof clients)[number]['label'];
type Session = {
  id: string;
  title: string;
  agent?: string;
  chatId?: string;
  shared?: boolean;
  readOnly?: boolean;
};
const quote = (value: string) => "'" + value.replaceAll("'", "'\\''") + "'";

function CopyButton({ label, value }: { label: string; value: string }) {
  const [message, show] = useState('');
  useEffect(() => {
    if (!message) return;
    const timer = setTimeout(() => show(''), 2000);
    return () => clearTimeout(timer);
  }, [message]);
  return (
    <Button
      type="button"
      variant="ghost"
      size="sm"
      className="shrink-0 text-primary"
      onClick={async () => {
        try {
          await navigator.clipboard.writeText(value);
          show('已复制');
        } catch {
          show('请手动复制');
        }
      }}
    >
      {message === '已复制' ? <Check size={14} /> : <Copy size={14} />}
      <span aria-live="polite">{message || label}</span>
    </Button>
  );
}

function Snippet({ title, text }: { title: string; text: string }) {
  return (
    <div className="overflow-hidden rounded-xl border border-border">
      <div className="flex flex-wrap items-center justify-between gap-2 border-b border-border bg-muted px-4 py-1.5">
        <span className="text-xs font-medium text-foreground">{title}</span>
        <CopyButton label="复制" value={text} />
      </div>
      <pre className="overflow-x-auto whitespace-pre-wrap break-all p-4 text-[13px] leading-6 text-foreground">
        <code>{text}</code>
      </pre>
    </div>
  );
}

function Guide({
  surface,
  session,
  external,
  back,
}: {
  surface: Client;
  session?: Session;
  external?: boolean;
  back: () => void;
}) {
  const { tenant, namespace, scopedPath } = useControlPlaneScope();
  const endpoint = window.location.origin;
  const local = ['localhost', '127.0.0.1', '[::1]'].includes(window.location.hostname);
  const [source, setSource] = useState(window.location.port !== '18081');
  const [java, setJava] = useState(false);
  const cli = source ? 'tools/managed-native.sh cli' : './run.py cli';
  const env = { AGENTSCOPE_URL: endpoint, AGENTSCOPE_TENANT: tenant, AGENTSCOPE_NAMESPACE: namespace };
  const exports = Object.entries(env)
    .map(([k, v]) => `export ${k}=${quote(v)}`)
    .join('\n');
  const id = session?.id;
  const cmd = id ? `${cli} open ${quote(id)}\n${cli} watch` : `${cli} recent`;
  const url = session?.chatId
    ? '/work/chat?chat=' + encodeURIComponent(session.chatId)
    : id
      ? '/work/chat?session=' + encodeURIComponent(id)
      : '/work/chat';
  const link = new URL(session?.shared ? url : scopedPath(url), endpoint).href;
  const ts = `import { ManagedAgentClient } from "@agentscope-ai/managed-agents-sdk";

const token = process.env.AGENTSCOPE_TOKEN;
if (!token) throw new Error("请设置 AGENTSCOPE_TOKEN");
const client = await ManagedAgentClient.connect(
  ${JSON.stringify(endpoint)}, token,
  ${JSON.stringify({ tenant, namespace })},
);
${
  id
    ? `const session = client.open(${JSON.stringify(id)});
for await (const event of session.watch({ fromSnapshot: true })) {
  console.log(event);
}`
    : 'console.log(await client.recent());'
}`;
  const jvm = `var sessions = ServiceClient.builder(${JSON.stringify(endpoint)})
    .apiToken(System.getenv("AGENTSCOPE_TOKEN"))
    .tenant(${JSON.stringify(tenant)})
    .namespace(${JSON.stringify(namespace)})
    .build().managedSessions();
${
  id
    ? `var id = ${JSON.stringify(id)};
var snapshot = sessions.session(id).required("snapshot");
System.out.println(snapshot);
try (var stream = sessions.stream(id, snapshot.required("cursor").asText())) {
    for (var event = stream.nextEvent(); event != null; event = stream.nextEvent()) {
        System.out.println(event);
    }
}`
    : 'System.out.println(sessions.recent(new ObjectMapper().createObjectNode()));'
}`;
  return (
    <div className="mx-auto max-w-3xl space-y-5 px-4 py-5 text-sm leading-6 text-muted-foreground sm:px-8 sm:py-7">
      <div>
        <h2 className="text-xl font-semibold tracking-tight text-foreground">
          {surface === 'CLI'
            ? '在终端里继续工作'
            : surface === 'Agent SDK'
              ? '从应用接入会话'
              : surface === 'ACP'
                ? '在编辑器中接续'
                : '从手机查看进度'}
        </h2>
        <p className="mt-2">
          {external
            ? '当前对话由外部运行环境提供。以下指引适用于托管会话，请从会话列表中选择一个。'
            : id
              ? '用有权访问的账号打开同一会话，就能接着查看消息、工具调用和任务进度。切换终端不会重启任务。'
              : '先在 Web Chat 创建或选择一个会话。这里会自动填入会话 ID，方便你在不同终端接续同一项工作。'}
        </p>
      </div>
      {session && (
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-border px-4 py-3">
          <div className="min-w-0">
            <div className="truncate font-medium text-foreground">
              {session.agent && <span className="text-primary">{session.agent} · </span>}
              {session.title}
            </div>
            <code className="break-all text-xs">{id}</code>
          </div>
          <CopyButton label="复制会话 ID" value={session.id} />
        </div>
      )}
      {(surface === 'CLI' || surface === 'ACP') && (
        <>
          <label className="flex flex-wrap items-center gap-3 font-medium text-foreground">
            启动方式
            <select
              className="rounded-lg border border-border bg-background px-3 py-1.5"
              value={source ? 'source' : 'offline'}
              onChange={(e) => setSource(e.target.value === 'source')}
            >
              <option value="offline">Docker Compose 离线包</option>
              <option value="source">源码仓库</option>
            </select>
          </label>
          <p>
            在{source ? '已构建客户端的 managed-agents 目录' : '离线包目录'}运行。首次登录时在终端输入密码，CLI 和 ACP
            共用本机登录凭据。
          </p>
          <Snippet
            title="首次登录 · Bash / Zsh"
            text={`export AGENTSCOPE_URL=${quote(endpoint)}
(
  printf 'Password: '
  IFS= read -rs AGENTSCOPE_PASSWORD || exit 1
  printf '\\n'
  printf '%s' "$AGENTSCOPE_PASSWORD" | ${cli} login --user ${quote(getUsername() || 'YOUR_USERNAME')}
)`}
          />
        </>
      )}
      {surface === 'CLI' && (
        <>
          <Snippet title={id ? '打开会话并订阅进度' : '查看最近会话'} text={exports + '\n' + cmd} />
          {id && (
            <p>
              按 Ctrl+C 停止订阅。
              {session?.readOnly ? (
                '当前会话不可提交新消息。'
              ) : (
                <>
                  有提交权限时，在同一目录运行{' '}
                  <code className="text-foreground">{cli} send '继续上次的工作'</code>，回复会同步到 Web
                  Chat。
                </>
              )}
            </p>
          )}
        </>
      )}
      {surface === 'Agent SDK' && (
        <>
          <div className="flex gap-1">
            {['TypeScript', 'Java'].map((name) => (
              <Button
                key={name}
                variant={java === (name === 'Java') ? 'secondary' : 'ghost'}
                size="sm"
                aria-pressed={java === (name === 'Java')}
                onClick={() => setJava(name === 'Java')}
              >
                {name}
              </Button>
            ))}
          </div>
          <p>
            {java
              ? '使用 sdk/java 中的 ServiceClient，以下是 Java 方法内的核心代码。'
              : '在 Node.js 项目中引入工作区内的 @agentscope-ai/managed-agents-sdk。'}
            将有会话访问权限的用户令牌放入服务端环境变量 <code>AGENTSCOPE_TOKEN</code>。请勿将令牌写入前端代码。
          </p>
          <Snippet title={id ? '读取快照并订阅后续事件' : '列出当前空间的会话'} text={java ? jvm : ts} />
          {id && !session?.readOnly && (
            <p>
              有提交权限时，使用 <code>{java ? 'sessions.submit' : 'session.submit'}</code>{' '}
              继续对话。重试同一次请求时请沿用原请求 ID。
            </p>
          )}
        </>
      )}
      {surface === 'ACP' && (
        <>
          <Snippet
            title="编辑器进程配置 · 请替换为本机绝对路径"
            text={JSON.stringify(
              {
                command: source
                  ? '/path/to/agentscope-java/agentscope-examples/managed-agents/tools/managed-native.sh'
                  : '/path/to/bundle/run.py',
                args: ['acp'],
                env,
              },
              null,
              2,
            )}
          />
          <p>
            在支持 ACP 的编辑器中配置以上命令、参数和环境变量。通过 <code>session/list</code> 查找会话，使用{' '}
            <code>session/load</code> 加载{id ? '上方 ID 对应的会话' : '目标会话'}
            。可回看消息，按权限提交问题或处理审批。
          </p>
        </>
      )}
      {surface === 'App' && (
        <>
          <h3 className="font-semibold text-foreground">手机浏览器</h3>
          {local ? (
            <p>当前地址仅本机可用。请先使用手机可访问的安全部署地址登录控制台，再从 Chat 打开同一会话。</p>
          ) : (
            <>
              <p>在手机上打开链接并登录。链接本身不授予访问权限。</p>
              <Snippet title="Web Chat" text={link} />
            </>
          )}
          <h3 className="font-semibold text-foreground">钉钉与飞书</h3>
          <p>
            在个人空间配置机器人并生成绑定码，私聊机器人发送 <code>/bind 绑定码</code>
            。绑定后可按权限查进度、发消息和处理审批。
          </p>
          {id && <Snippet title="私聊机器人 · 查询最近任务" text={`/session ${id} status`} />}
          {id && !session?.readOnly && (
            <p>
              有提交权限时，发送{' '}
              <code className="break-all text-foreground">/session {id} send 消息内容</code> 继续对话。
            </p>
          )}
          <Link
            className="inline-flex items-center gap-1 text-primary hover:underline"
            to={scopedPath('/agent-center/entrypoints')}
          >
            查看 Channels <ArrowUpRight size={14} />
          </Link>
        </>
      )}
      <div className="border-t border-border pt-4">
        <Button variant="outline" size="sm" onClick={back}>
          <ArrowLeft size={15} />
          返回 Web Chat
        </Button>
      </div>
    </div>
  );
}

export function ChatClients({
  children,
  session,
  external,
}: {
  children: ReactNode;
  session?: Session;
  external?: boolean;
}) {
  const [active, select] = useState<Client>('Web Chat');
  const prefix = useId();
  const location = useLocation();
  useEffect(() => select('Web Chat'), [location.key]);
  return (
    <div className="flex min-w-0 flex-1 flex-col">
      <div
        role="tablist"
        aria-label="会话接入方式"
        className="console-chat flex shrink-0 items-center gap-1 overflow-x-auto border-b border-border px-2 sm:gap-3 sm:px-5"
      >
        {clients.map(({ label, icon: Icon }, index) => (
          <button
            type="button"
            role="tab"
            id={prefix + index}
            key={label}
            aria-selected={active === label}
            tabIndex={active === label ? 0 : -1}
            aria-controls={prefix + '-panel'}
            className="flex shrink-0 items-center gap-2 whitespace-nowrap border-b-2 border-transparent px-2 py-3 text-[13px] font-medium text-muted-foreground hover:text-foreground aria-selected:border-primary aria-selected:text-primary"
            onClick={() => select(label)}
            onKeyDown={(e) => {
              const target =
                e.key === 'ArrowRight'
                  ? index + 1
                  : e.key === 'ArrowLeft'
                    ? index - 1
                    : e.key === 'Home'
                      ? 0
                      : e.key === 'End'
                        ? clients.length - 1
                        : undefined;
              if (target === undefined) return;
              e.preventDefault();
              const next = (target + clients.length) % clients.length;
              select(clients[next].label);
              document.getElementById(prefix + next)?.focus();
            }}
          >
            <Icon className="hidden sm:block" size={15} />
            {label}
          </button>
        ))}
      </div>
      <div
        role="tabpanel"
        id={prefix + '-panel'}
        aria-labelledby={prefix + clients.findIndex((c) => c.label === active)}
        className="flex min-h-0 flex-1 flex-col"
      >
        {/* Keep the composer, pending approvals and event subscription mounted. */}
        <div hidden={active !== 'Web Chat'} className={active === 'Web Chat' ? 'flex min-h-0 flex-1 flex-col' : undefined}>{children}</div>
        {active !== 'Web Chat' && (
          <div className="console-chat min-h-0 flex-1 overflow-auto" key={active}>
            <Guide surface={active} session={session} external={external} back={() => select('Web Chat')} />
          </div>
        )}
      </div>
    </div>
  );
}
