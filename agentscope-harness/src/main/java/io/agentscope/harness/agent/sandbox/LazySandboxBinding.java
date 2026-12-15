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

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

/**
 * Internal per-call lazy acquisition shared by shallow RuntimeContext copies.
 *
 * <p>The state lock protects only state transitions. Provider acquisition runs on the owner thread
 * without the lock; concurrent callers wait on the in-flight future, while release marks the call
 * closed and waits for that future on a blocking-capable caller.
 */
public final class LazySandboxBinding {
    private final Supplier<SandboxAcquireResult> acquire;
    private SandboxAcquireResult result;
    private RuntimeException failure;
    private CompletableFuture<SandboxAcquireResult> pending;
    private boolean released;

    public LazySandboxBinding(Supplier<SandboxAcquireResult> acquire) {
        this.acquire = Objects.requireNonNull(acquire);
    }

    public SandboxAcquireResult get() {
        CompletableFuture<SandboxAcquireResult> future;
        boolean owner;
        synchronized (this) {
            if (released) {
                throw releasedException();
            }
            if (failure != null) {
                throw failure;
            }
            if (result != null) {
                return result;
            }
            owner = pending == null;
            if (owner) {
                pending = new CompletableFuture<>();
            }
            future = pending;
        }
        acquireOrAwait(future, owner);
        synchronized (this) {
            if (released) {
                throw releasedException();
            }
            if (failure != null) {
                throw failure;
            }
            if (result == null) {
                throw new IllegalStateException("Sandbox acquisition completed without a result");
            }
            return result;
        }
    }

    /** Closes this binding and hands its acquired resource to the lifecycle owner exactly once. */
    public SandboxAcquireResult release() {
        CompletableFuture<SandboxAcquireResult> inFlight;
        synchronized (this) {
            if (released) {
                return null;
            }
            released = true;
            inFlight = pending;
            if (inFlight == null) {
                return result;
            }
        }
        try {
            inFlight.join();
        } catch (CompletionException error) {
            return null;
        }
        synchronized (this) {
            return result;
        }
    }

    private void acquireOrAwait(CompletableFuture<SandboxAcquireResult> future, boolean owner) {
        if (owner) {
            try {
                SandboxAcquireResult acquired = Objects.requireNonNull(acquire.get());
                synchronized (this) {
                    result = acquired;
                    pending = null;
                }
                future.complete(acquired);
            } catch (RuntimeException | Error error) {
                synchronized (this) {
                    if (error instanceof RuntimeException runtimeException) {
                        failure = runtimeException;
                        pending = null;
                    }
                }
                future.completeExceptionally(error);
            }
        }
        try {
            future.join();
        } catch (CompletionException completion) {
            Throwable cause = completion.getCause() != null ? completion.getCause() : completion;
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(cause);
        }
    }

    private static SandboxException.SandboxConfigurationException releasedException() {
        return new SandboxException.SandboxConfigurationException(
                "Sandbox acquisition has been released for this call");
    }
}
