/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.extensions.drift;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.ThreadKey;
import io.agentscope.core.embedding.EmbeddingModel;
import io.agentscope.core.embedding.EmbeddingResponse;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.state.AgentState;
import io.agentscope.extensions.drift.DriftSnapshot.Label;
import java.util.ArrayDeque;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * 可选的只读用户话题观测 middleware。显式装配后才会调用调用方提供的 embedding 模型。
 * 分析与通知使用独立有界资源；应用应关闭 meter，模型生命周期仍由调用方管理。
 */
public final class SessionDriftMeter implements MiddlewareBase, AutoCloseable {
    private final Object lock = new Object();
    private final EmbeddingModel embeddingModel;
    private final DriftConfig config;
    private final Consumer<DriftSnapshot> listener;
    private final Map<ThreadKey, Session> sessions = new LinkedHashMap<>(16, 0.75f, true);
    private final ArrayDeque<Work> queue = new ArrayDeque<>();
    private final ThreadPoolExecutor providerExecutor;
    private final Scheduler providerScheduler;
    private final ThreadPoolExecutor notifications;
    private final Thread worker;
    private Work active;
    private boolean closed;

    private SessionDriftMeter(Builder builder) {
        embeddingModel = Objects.requireNonNull(builder.embeddingModel, "embeddingModel");
        config = Objects.requireNonNull(builder.config, "config");
        listener = builder.listener;
        providerExecutor = executor("session-drift-provider", 1);
        providerScheduler = Schedulers.fromExecutorService(providerExecutor);
        notifications =
                listener == null
                        ? null
                        : executor("session-drift-listener", config.listenerQueueCapacity());
        worker = daemonFactory("session-drift-analysis").newThread(this::drain);
        worker.start();
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public Set<ExtensionPoint> activePoints() {
        return EnumSet.of(ExtensionPoint.ON_AGENT_STATE_READY);
    }

    @Override
    public int order() {
        return 0;
    }

    @Override
    public void onAgentStateReady(
            Agent agent, RuntimeContext ctx, AgentState state, List<Msg> inputMessages) {
        try {
            Captured captured = capture(inputMessages);
            if (captured == null) return;
            ThreadKey key =
                    agent instanceof ReActAgent reactAgent
                            ? reactAgent.threadKey(ctx)
                            : new ThreadKey(
                                    ctx.getUserId(),
                                    agent.getAgentId(),
                                    ctx.getSessionId(),
                                    ctx.getThreadId());
            synchronized (lock) {
                if (closed) return;
                Session session = sessions.get(key);
                if (session == null) {
                    if (sessions.size() >= config.maxSessions()) {
                        Session eldest = sessions.values().iterator().next();
                        sessions.remove(eldest.key);
                        invalidate(eldest);
                    }
                    session = new Session(key, config);
                    sessions.put(key, session);
                }
                long sequence = ++session.submitted;
                session.version++;
                if (queue.size() >= config.queueCapacity()) {
                    session.dropped++;
                    session.lastDropped = sequence;
                } else {
                    queue.addLast(new Work(session, sequence, captured));
                }
                lock.notifyAll();
            }
        } catch (RuntimeException ignored) {
            // 观测入口不能让身份解析或投递失败传播到 agent。
        }
    }

    /** 返回最新不可变快照；丢失输入尚未被处理时指标不可用。 */
    public Optional<DriftSnapshot> snapshot(ThreadKey key) {
        synchronized (lock) {
            Session session = sessions.get(Objects.requireNonNull(key, "key"));
            return session == null ? Optional.empty() : Optional.of(snapshotOf(session));
        }
    }

    /** 清除侧状态和排队文本；旧代结果不能重新创建此会话。 */
    public void clear(ThreadKey key) {
        synchronized (lock) {
            Session removed = sessions.remove(Objects.requireNonNull(key, "key"));
            if (removed != null) invalidate(removed);
            lock.notifyAll();
        }
    }

    /** 只抽取当前有界窗口内的用户原文，不调用模型或创建新会话。 */
    public String handoff(ThreadKey key) {
        Optional<DriftSnapshot> snapshot = snapshot(key);
        StringBuilder markdown =
                new StringBuilder("# 会话交接摘录\n\n" + "仅包含观测窗口内的用户输入，可能缺失或截断；不包含助手结论。\n");
        snapshot.ifPresent(
                value -> {
                    for (DriftSnapshot.Turn turn : value.turns()) {
                        if (!turn.text().isBlank()) {
                            markdown.append("\n## 输入 ").append(turn.sequence());
                            if (turn.transition() == DriftSnapshot.Transition.ROOTED)
                                markdown.append(" (rooted)");
                            if (turn.truncated()) markdown.append(" [截断]");
                            markdown.append("\n\n").append(turn.text()).append('\n');
                        }
                    }
                });
        return markdown.toString();
    }

    private Captured capture(List<Msg> messages) {
        StringBuilder text = new StringBuilder();
        int budget = config.maxTextChars();
        for (Msg message : messages) {
            if (message.getRole() != MsgRole.USER
                    || (message.getMetadata() != null
                            && Boolean.TRUE.equals(message.getMetadata().get("synthetic"))))
                continue;
            for (ContentBlock block : message.getContent()) {
                if (!(block instanceof TextBlock part) || part.getText() == null) continue;
                String source = part.getText();
                int separator = text.length() > 0 ? 1 : 0;
                int length = Math.min(Math.max(0, budget - separator), source.length());
                // 空白文本也消耗扫描预算，不检查预算之外的尾部。
                budget -= length;
                if (length > 0
                        && length < source.length()
                        && Character.isHighSurrogate(source.charAt(length - 1))) length--;
                String prefix = source.substring(0, length);
                if (!prefix.isBlank()) {
                    if (separator != 0) {
                        text.append('\n');
                        budget--;
                    }
                    text.append(prefix);
                }
                if (length < source.length())
                    return text.length() == 0 ? null : new Captured(text.toString(), true);
            }
        }
        return text.length() == 0 ? null : new Captured(text.toString(), false);
    }

    private void drain() {
        while (true) {
            try {
                Work work;
                synchronized (lock) {
                    while (!closed && queue.isEmpty()) {
                        for (Session session : sessions.values()) {
                            if (session.analyzer.processed() < session.submitted) {
                                session.analyzer.skipTo(session.submitted);
                                session.version++;
                                notifyListener(session);
                            }
                        }
                        lock.wait();
                    }
                    if (closed) return;
                    work = queue.removeFirst();
                    active = work;
                }
                analyze(work);
                synchronized (lock) {
                    if (active == work) active = null;
                    // 清除旧任务迟到的取消信号，避免误取消下一轮。
                    Thread.interrupted();
                }
            } catch (InterruptedException ignored) {
                synchronized (lock) {
                    if (closed) return;
                }
            }
        }
    }

    private void analyze(Work work) {
        CompletableFuture<EmbeddingResponse> future;
        synchronized (lock) {
            if (!work.session.alive || closed) return;
            // 订阅只排入独立 provider 线程；清除操作必须能看到已登记的取消句柄。
            future =
                    Mono.defer(
                                    () -> {
                                        synchronized (lock) {
                                            if (!work.session.alive || closed) return Mono.empty();
                                        }
                                        return embeddingModel.embed(
                                                TextBlock.builder()
                                                        .text(work.captured.text())
                                                        .build());
                                    })
                            .subscribeOn(providerScheduler)
                            .timeout(config.embeddingTimeout())
                            .toFuture();
            work.future = future;
        }
        EmbeddingResponse response = null;
        try {
            // 仅专用控制线程等待；provider 订阅和 listener 都使用独立执行器。
            response = future.get();
        } catch (InterruptedException ignored) {
            // 取消可能同步调用 provider 清理逻辑，只允许在控制线程且锁外执行。
            future.cancel(true);
            return;
        } catch (ExecutionException | CancellationException ignored) {
            // 失败、取消和超时只影响观测。
        }
        synchronized (lock) {
            if (!work.session.alive || closed) return;
            try {
                work.session.analyzer.accept(
                        work.sequence,
                        work.captured.text(),
                        work.captured.truncated(),
                        response == null ? null : response.getEmbedding());
            } catch (RuntimeException ignored) {
                work.session.failed++;
                work.session.analyzer.missing(work.sequence);
            }
            work.session.version++;
            notifyListener(work.session);
        }
    }

    private DriftSnapshot snapshotOf(Session session) {
        boolean complete = session.analyzer.processed() >= session.lastDropped;
        return new DriftSnapshot(
                session.key,
                session.version,
                session.submitted,
                session.analyzer.processed(),
                complete ? session.analyzer.deviation() : null,
                complete ? session.analyzer.continuity() : null,
                complete ? session.analyzer.label() : Label.UNAVAILABLE,
                session.analyzer.decidedCount(),
                session.dropped,
                session.failed,
                session.droppedNotifications,
                session.listenerFailures,
                session.analyzer.turns());
    }

    /** 调用时持有短控制锁，用户回调在锁外执行。 */
    private void notifyListener(Session session) {
        if (notifications == null) return;
        DriftSnapshot snapshot = snapshotOf(session);
        try {
            notifications.execute(new Notification(session, snapshot));
        } catch (RuntimeException ignored) {
            session.droppedNotifications++;
            session.version++;
        }
    }

    private void invalidate(Session session) {
        session.alive = false;
        queue.removeIf(work -> work.session == session);
        if (notifications != null)
            notifications
                    .getQueue()
                    .removeIf(
                            task ->
                                    task instanceof SessionDriftMeter.Notification notice
                                            && notice.session == session);
        if (active != null && active.session == session && active.future != null)
            worker.interrupt();
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true;
            for (Session session : sessions.values()) invalidate(session);
            sessions.clear();
            queue.clear();
            lock.notifyAll();
        }
        worker.interrupt();
        providerScheduler.dispose();
        providerExecutor.shutdownNow();
        if (notifications != null) notifications.shutdownNow();
    }

    private static ThreadPoolExecutor executor(String name, int capacity) {
        return new ThreadPoolExecutor(
                1,
                1,
                0,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity),
                daemonFactory(name),
                new ThreadPoolExecutor.AbortPolicy());
    }

    private static ThreadFactory daemonFactory(String name) {
        return task -> {
            Thread thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    public static final class Builder {
        private EmbeddingModel embeddingModel;
        private DriftConfig config = DriftConfig.defaults();
        private Consumer<DriftSnapshot> listener;

        public Builder embeddingModel(EmbeddingModel value) {
            embeddingModel = value;
            return this;
        }

        public Builder config(DriftConfig value) {
            config = value;
            return this;
        }

        public Builder listener(Consumer<DriftSnapshot> value) {
            listener = value;
            return this;
        }

        public SessionDriftMeter build() {
            return new SessionDriftMeter(this);
        }
    }

    private static final class Session {
        final ThreadKey key;
        final DriftAnalyzer analyzer;
        boolean alive = true;
        long version;
        long submitted;
        long dropped;
        long lastDropped;
        long failed;
        long droppedNotifications;
        long listenerFailures;

        Session(ThreadKey key, DriftConfig config) {
            this.key = key;
            analyzer = new DriftAnalyzer(config);
        }
    }

    private static final class Work {
        final Session session;
        final long sequence;
        final Captured captured;
        CompletableFuture<EmbeddingResponse> future;

        Work(Session session, long sequence, Captured captured) {
            this.session = session;
            this.sequence = sequence;
            this.captured = captured;
        }
    }

    private record Captured(String text, boolean truncated) {}

    private final class Notification implements Runnable {
        final Session session;
        final DriftSnapshot snapshot;

        Notification(Session session, DriftSnapshot snapshot) {
            this.session = session;
            this.snapshot = snapshot;
        }

        @Override
        public void run() {
            synchronized (lock) {
                if (!session.alive || closed) return;
            }
            try {
                listener.accept(snapshot);
            } catch (RuntimeException ignored) {
                synchronized (lock) {
                    session.listenerFailures++;
                    session.version++;
                }
            }
        }
    }
}
