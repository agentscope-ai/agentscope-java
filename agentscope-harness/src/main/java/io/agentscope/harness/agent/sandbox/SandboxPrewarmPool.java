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
package io.agentscope.harness.agent.sandbox;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Each slot belongs to the pool until checkout transfers it to exactly one caller. */
final class SandboxPrewarmPool implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(SandboxPrewarmPool.class);
    private final SandboxPrewarmConfig config;
    private final SandboxClient<SandboxClientOptions> client;
    private final SandboxClientOptions options;
    private final String root;
    private final ExecutorService builders;
    private final ArrayDeque<Slot> available = new ArrayDeque<>();
    private final Set<Slot> owned = new HashSet<>();
    private int creating;
    private int failed;
    private volatile boolean closed;

    private static final class Slot {
        final CompletableFuture<PrewarmableSandbox> build = new CompletableFuture<>();
        final CompletableFuture<Void> released = new CompletableFuture<>();
        boolean resolving;
        boolean cancelled;
    }

    @SuppressWarnings("unchecked")
    SandboxPrewarmPool(SandboxPrewarmConfig config, SandboxContext defaults) {
        this.config = config;
        client = (SandboxClient<SandboxClientOptions>) defaults.getClient();
        options = defaults.getClientOptions();
        root = defaults.getWorkspaceSpec().getRoot();
        builders =
                Executors.newFixedThreadPool(
                        Math.min(config.size(), config.maxCreating()),
                        task -> {
                            Thread thread = new Thread(task, "sandbox-prewarm");
                            thread.setDaemon(true);
                            return thread;
                        });
        refill();
    }

    static boolean supported(SandboxContext context) {
        WorkspaceSpec spec = context.getWorkspaceSpec();
        return context.getClient() instanceof PrewarmableSandbox.Provider provider
                && spec != null
                && spec.getRoot() != null
                && !spec.getRoot().isBlank()
                && spec.getEnvironment().isEmpty()
                && !WorkspaceMountSupport.hasBindMounts(spec)
                && provider.supportsPrewarm(context.getClientOptions());
    }

    // A failed build consumes its place until the next checkout. Successful siblings
    // may finish filling the other places but cannot spin retrying this one.
    private synchronized void refill() {
        while (!closed
                && available.size() + failed < config.size()
                && creating < config.maxCreating()) {
            Slot slot = new Slot();
            owned.add(slot);
            available.addLast(slot);
            creating++;
            builders.execute(() -> build(slot));
        }
    }

    private void build(Slot slot) {
        PrewarmableSandbox sandbox = null;
        try {
            WorkspaceSpec blank = new WorkspaceSpec();
            blank.setRoot(root);
            sandbox = (PrewarmableSandbox) client.create(blank, null, options);
            sandbox.prewarm();
        } catch (Exception failure) {
            log.warn("Sandbox prewarm failed", failure);
            if (sandbox != null) {
                try {
                    sandbox.cleanupAfterStartFailure();
                } catch (Exception cleanup) {
                    log.warn("Failed to clean up partial sandbox allocation", cleanup);
                }
            }
            sandbox = null;
        }
        synchronized (this) {
            creating--;
            if (sandbox == null) {
                available.remove(slot);
                failed++;
                release(slot);
            }
        }
        slot.build.complete(sandbox);
        synchronized (this) {
            // A late completion gets first refusal on the vacant slot.
            if (!slot.resolving) refill();
        }
    }

    Mono<PrewarmableSandbox> checkout(SandboxContext context) {
        return Mono.defer(
                () -> {
                    if (context.getClient() != client
                            || context.getClientOptions() != options
                            || !supported(context)
                            || !root.equals(context.getWorkspaceSpec().getRoot())) {
                        return Mono.empty();
                    }
                    Slot slot;
                    synchronized (this) {
                        if (closed)
                            return Mono.error(new IllegalStateException("Sandbox pool closed"));
                        failed = 0;
                        slot =
                                available.stream()
                                        .filter(s -> s.build.isDone())
                                        .findFirst()
                                        .orElse(available.peekFirst());
                        if (slot != null) available.remove(slot);
                        refill();
                    }
                    if (slot == null) return Mono.empty();
                    Mono<PrewarmableSandbox> ready = Mono.fromFuture(slot.build, true);
                    if (!slot.build.isDone()) {
                        ready =
                                ready.timeout(
                                        config.acquireTimeout(),
                                        Mono.defer(
                                                () -> {
                                                    abandon(slot, true);
                                                    return Mono.empty();
                                                }));
                    }
                    return ready.publishOn(Schedulers.boundedElastic())
                            .mapNotNull(sandbox -> transfer(slot, sandbox))
                            .doOnCancel(() -> abandon(slot, false));
                });
    }

    synchronized int readyCount() {
        return (int) available.stream().filter(slot -> slot.build.isDone()).count();
    }

    private synchronized boolean beginResolution(Slot slot) {
        if (!owned.contains(slot) || slot.resolving) return false;
        slot.resolving = true;
        return true;
    }

    private PrewarmableSandbox transfer(Slot slot, PrewarmableSandbox sandbox) {
        if (!beginResolution(slot)) throw new IllegalStateException("Reservation lost");
        boolean fresh = fresh(sandbox);
        synchronized (this) {
            if (!closed && !slot.cancelled && fresh) {
                release(slot);
                refill();
                return sandbox;
            }
        }
        dispose(slot, sandbox);
        if (closed || slot.cancelled) throw new IllegalStateException("Reservation cancelled");
        return null;
    }

    private void abandon(Slot slot, boolean timedOut) {
        synchronized (this) {
            if (!timedOut) slot.cancelled = true;
            if (!beginResolution(slot)) return;
        }
        slot.build.thenAcceptAsync(
                sandbox -> {
                    if (sandbox == null) return;
                    if (timedOut && !closed && fresh(sandbox)) {
                        synchronized (this) {
                            if (!closed && !slot.cancelled && available.size() < config.size()) {
                                // A delayed cancellation belongs to the old reservation.
                                Slot returned = new Slot();
                                returned.build.complete(sandbox);
                                release(slot);
                                owned.add(returned);
                                available.addFirst(returned);
                                refill();
                                return;
                            }
                        }
                    }
                    dispose(slot, sandbox);
                },
                builders);
    }

    private boolean fresh(PrewarmableSandbox sandbox) {
        try {
            return sandbox.isFresh();
        } catch (Exception e) {
            log.warn("Could not validate prewarmed sandbox", e);
            return false;
        }
    }

    private void dispose(Slot slot, PrewarmableSandbox sandbox) {
        try {
            client.delete(sandbox);
        } catch (Exception e) {
            log.warn("Failed to delete unused sandbox", e);
        } finally {
            release(slot);
            refill();
        }
    }

    private synchronized void release(Slot slot) {
        owned.remove(slot);
        slot.released.complete(null);
    }

    @Override
    public void close() {
        Slot[] remaining;
        synchronized (this) {
            closed = true;
            remaining = owned.toArray(Slot[]::new);
            available.clear();
        }
        for (Slot slot : remaining) abandon(slot, false);
        for (Slot slot : remaining) slot.released.join();
        builders.shutdown();
    }
}
