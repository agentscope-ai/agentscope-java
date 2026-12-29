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
package io.agentscope.harness.agent.filesystem;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.GlobResult;
import io.agentscope.harness.agent.filesystem.model.GrepResult;
import io.agentscope.harness.agent.filesystem.model.ListingResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.io.TempDir;

class ListingCompatibilityTest {
    private static final RuntimeContext RC = RuntimeContext.empty();

    @Test
    void retainsTheRecordPatternsPublishedInBeta2() {
        assertRecordShape(GlobResult.class, "matches");
        assertRecordShape(GrepResult.class, "matches");
        assertRecordShape(LsResult.class, "entries");
    }

    private static void assertRecordShape(Class<?> type, String rows) {
        RecordComponent[] components = type.getRecordComponents();
        assertNotNull(components);
        assertEquals(
                List.of("error", rows),
                Arrays.stream(components).map(RecordComponent::getName).toList());
        assertEquals(
                List.of(String.class, List.class),
                Arrays.stream(components).map(RecordComponent::getType).toList());
    }

    @Test
    @EnabledForJreRange(min = JRE.JAVA_21)
    void compilesAnExistingJava21Consumer(@TempDir Path dir) throws Exception {
        Path source = dir.resolve("ListingConsumer.java");
        Files.writeString(
                source,
                """
                import io.agentscope.harness.agent.filesystem.model.*;
                class ListingConsumer {
                    boolean accepts(Object result) {
                        return switch (result) {
                            case LsResult(var error, var entries) -> error == null;
                            case GrepResult(var error, var hits) -> error == null;
                            case GlobResult(var error, var files) -> error == null;
                            default -> false;
                        };
                    }
                }
                """);
        String classes =
                Path.of(LsResult.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                        .toString();
        assertEquals(
                0,
                ToolProvider.getSystemJavaCompiler()
                        .run(
                                null,
                                null,
                                null,
                                "--release",
                                "21",
                                "-proc:none",
                                "-classpath",
                                classes,
                                "-d",
                                dir.toString(),
                                source.toString()));
    }

    @Test
    void anOldOverrideCallingSuperStillRunsOnceAndOtherOperationsCanReturnPartialPages(
            @TempDir Path dir) {
        LocalFilesystem partial =
                new LocalFilesystem(dir, true) {
                    @Override
                    public ListingResult<LsResult> lsDetailed(RuntimeContext rc, String path) {
                        return new ListingResult<>(LsResult.success(List.of()), true);
                    }
                };
        class CustomMount extends CompositeFilesystem {
            int globCalls;

            CustomMount() {
                super(partial, Map.of());
            }

            @Override
            public GlobResult glob(RuntimeContext rc, String pattern, String path) {
                globCalls++;
                return super.glob(rc, pattern, path);
            }
        }
        CustomMount mount = new CustomMount();
        assertTrue(mount.globDetailed(RC, "*.md", "/").result().isSuccess());
        assertEquals(1, mount.globCalls);
        assertTrue(mount.lsDetailed(RC, "/").truncated());
        assertFalse(mount.ls(RC, "/").isSuccess());
    }
}
