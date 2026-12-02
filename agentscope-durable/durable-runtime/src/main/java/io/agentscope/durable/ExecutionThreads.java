/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.durable;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.UnaryOperator;

/** Executors for hosts that configure execution parallelism. Zero selects elastic execution. */
public final class ExecutionThreads {
    private ExecutionThreads() {}

    public static ExecutorService create(int parallelism, String name) {
        return create(parallelism, name, UnaryOperator.identity());
    }

    public static ExecutorService create(
            int parallelism, String name, UnaryOperator<Runnable> decorate) {
        if (parallelism < 0) throw new IllegalArgumentException("Parallelism cannot be negative");
        ThreadFactory platformThreads =
                task -> {
                    var thread = new Thread(decorate.apply(task), name);
                    thread.setDaemon(true);
                    return thread;
                };
        if (parallelism > 0) return Executors.newFixedThreadPool(parallelism, platformThreads);
        if (Runtime.version().feature() < 21) return Executors.newCachedThreadPool(platformThreads);
        try {
            // Keep the Java 17 binary target while using virtual threads on supported JVMs.
            var builder = Thread.class.getMethod("ofVirtual").invoke(null);
            var factory =
                    (ThreadFactory)
                            Class.forName("java.lang.Thread$Builder")
                                    .getMethod("factory")
                                    .invoke(builder);
            ThreadFactory virtualThreads =
                    task -> {
                        var thread = factory.newThread(decorate.apply(task));
                        thread.setName(name);
                        return thread;
                    };
            return (ExecutorService)
                    Executors.class
                            .getMethod("newThreadPerTaskExecutor", ThreadFactory.class)
                            .invoke(null, virtualThreads);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot create virtual execution threads", failure);
        }
    }
}
