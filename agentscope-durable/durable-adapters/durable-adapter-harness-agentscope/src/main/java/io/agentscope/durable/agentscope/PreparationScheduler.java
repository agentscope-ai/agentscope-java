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

package io.agentscope.durable.agentscope;

import reactor.core.Disposable;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/** Marks work submitted for this preparation chain on Reactor's existing blocking scheduler. */
final class PreparationScheduler implements Scheduler {
    static final Scheduler INSTANCE = new PreparationScheduler();
    private static final ThreadLocal<Boolean> PREPARING = new ThreadLocal<>();

    private PreparationScheduler() {}

    static boolean onWorker() {
        return Boolean.TRUE.equals(PREPARING.get());
    }

    @Override
    public Disposable schedule(Runnable task) {
        return Schedulers.boundedElastic().schedule(mark(task));
    }

    @Override
    public Worker createWorker() {
        var worker = Schedulers.boundedElastic().createWorker();
        return new Worker() {
            @Override
            public Disposable schedule(Runnable task) {
                return worker.schedule(mark(task));
            }

            @Override
            public void dispose() {
                worker.dispose();
            }

            @Override
            public boolean isDisposed() {
                return worker.isDisposed();
            }
        };
    }

    private static Runnable mark(Runnable task) {
        return () -> {
            if (onWorker()) {
                task.run();
                return;
            }
            PREPARING.set(true);
            try {
                task.run();
            } finally {
                PREPARING.remove();
            }
        };
    }
}
