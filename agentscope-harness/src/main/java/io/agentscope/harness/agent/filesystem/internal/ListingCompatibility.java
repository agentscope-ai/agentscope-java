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
package io.agentscope.harness.agent.filesystem.internal;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.ListingResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;

/** Internal bridges between detailed listings and operations overridden by pre-existing subclasses. */
public final class ListingCompatibility {
    private ListingCompatibility() {}

    private static final String INCOMPLETE = "Backend results truncated. Total unknown.";

    // An inherited detailed method must honor an override of the corresponding old operation.
    // Resolve once per implementation class; a plugin class loader can still be unloaded.
    private record Declarations(Class<?> ls, Class<?> grep, Class<?> glob) {}

    private static final ClassValue<Declarations> DECLARATIONS =
            new ClassValue<>() {
                @Override
                protected Declarations computeValue(Class<?> type) {
                    try {
                        return new Declarations(
                                type.getMethod("ls", RuntimeContext.class, String.class)
                                        .getDeclaringClass(),
                                type.getMethod(
                                                "grep",
                                                RuntimeContext.class,
                                                String.class,
                                                String.class,
                                                String.class)
                                        .getDeclaringClass(),
                                type.getMethod(
                                                "glob",
                                                RuntimeContext.class,
                                                String.class,
                                                String.class)
                                        .getDeclaringClass());
                    } catch (NoSuchMethodException e) {
                        throw new AssertionError("Missing AbstractFilesystem operation", e);
                    }
                }
            };

    public static boolean overridesLs(AbstractFilesystem fs, Class<?> owner) {
        return DECLARATIONS.get(fs.getClass()).ls() != owner;
    }

    public static boolean overridesGrep(AbstractFilesystem fs, Class<?> owner) {
        return DECLARATIONS.get(fs.getClass()).grep() != owner;
    }

    public static boolean overridesGlob(AbstractFilesystem fs, Class<?> owner) {
        return DECLARATIONS.get(fs.getClass()).glob() != owner;
    }

    // Old callers cannot distinguish partial rows from a complete success. Keep original errors.
    public static LsResult legacyLs(ListingResult<LsResult> page) {
        return page.truncated() && page.result().isSuccess()
                ? LsResult.fail(INCOMPLETE)
                : page.result();
    }

    public static GrepResult legacyGrep(ListingResult<GrepResult> page) {
        return page.truncated() && page.result().isSuccess()
                ? GrepResult.fail(INCOMPLETE)
                : page.result();
    }

    public static GlobResult legacyGlob(ListingResult<GlobResult> page) {
        return page.truncated() && page.result().isSuccess()
                ? GlobResult.fail(INCOMPLETE)
                : page.result();
    }
}
