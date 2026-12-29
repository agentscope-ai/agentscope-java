/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.harness.agent.bus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.OverlayFilesystem;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.filesystem.model.EditResult;
import io.agentscope.harness.agent.filesystem.model.ListingResult;
import io.agentscope.harness.agent.filesystem.model.LsResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

class WorkspaceAsyncToolRegistryTest {

    @TempDir Path tempDir;
    private WorkspaceAsyncToolRegistry registry;

    @BeforeEach
    void setUp() {
        LocalFilesystem fs = new LocalFilesystem(tempDir, true, 10);
        registry = new WorkspaceAsyncToolRegistry(fs, "/async-tools");
    }

    @Test
    void registerAndFindStale() {
        AsyncToolRecord old =
                new AsyncToolRecord(
                        "r1",
                        "s1",
                        "slow_tool",
                        "tc1",
                        AsyncToolRecord.RUNNING,
                        Instant.now().minus(Duration.ofMinutes(10)));
        registry.register(old).block();

        List<AsyncToolRecord> stale = registry.findStale("s1", Duration.ofMinutes(5)).block();
        assertEquals(1, stale.size());
        assertEquals("r1", stale.get(0).id());
        assertEquals("slow_tool", stale.get(0).toolName());
    }

    @Test
    void recentRunningNotStale() {
        AsyncToolRecord recent =
                new AsyncToolRecord(
                        "r1", "s1", "tool", "tc1", AsyncToolRecord.RUNNING, Instant.now());
        registry.register(recent).block();

        List<AsyncToolRecord> stale = registry.findStale("s1", Duration.ofMinutes(5)).block();
        assertTrue(stale.isEmpty());
    }

    @Test
    void completedNotReturnedByFindStale() {
        AsyncToolRecord old =
                new AsyncToolRecord(
                        "r1",
                        "s1",
                        "tool",
                        "tc1",
                        AsyncToolRecord.RUNNING,
                        Instant.now().minus(Duration.ofMinutes(10)));
        registry.register(old).block();
        registry.complete("r1", "done").block();

        List<AsyncToolRecord> stale = registry.findStale("s1", Duration.ofMinutes(5)).block();
        assertTrue(stale.isEmpty());
    }

    @Test
    void truncatedListingLeavesRunningRecordAvailableForCompletionRetry() throws IOException {
        var lower = mock(AbstractFilesystem.class);
        when(lower.lsDetailed(any(), anyString()))
                .thenReturn(ListingResult.of(LsResult.success(List.of())));
        var overlay = OverlayFilesystem.of(new LocalFilesystem(tempDir, true), lower);
        registry = new WorkspaceAsyncToolRegistry(overlay, "/async-tools");
        var record =
                new AsyncToolRecord(
                        "r1", "s1", "tool", "tc1", AsyncToolRecord.RUNNING, Instant.EPOCH);
        registry.register(record).block();
        assertEquals(List.of(record), registry.findStale("s1", Duration.ZERO).block());

        when(lower.lsDetailed(any(), anyString()))
                .thenReturn(new ListingResult<>(LsResult.fail("output limit"), true));
        var scanError =
                assertThrows(
                        IllegalStateException.class,
                        () -> registry.findStale("s1", Duration.ZERO).block());
        assertTrue(scanError.getMessage().contains("/async-tools/s1"));
        var completeError =
                assertThrows(
                        IllegalStateException.class, () -> registry.complete("r1", "done").block());
        assertTrue(completeError.getMessage().contains("truncated"));

        when(lower.lsDetailed(any(), anyString()))
                .thenReturn(ListingResult.of(LsResult.success(List.of())));
        assertEquals(List.of(record), registry.findStale("s1", Duration.ZERO).block());
        registry.complete("r1", "done").block();
        String stored = Files.readString(tempDir.resolve("async-tools/s1/r1.json"));
        assertEquals(
                AsyncToolRecord.COMPLETED,
                JsonUtils.getJsonCodec().fromJson(stored, AsyncToolRecord.class).status());
        assertTrue(registry.findStale("s1", Duration.ZERO).block().isEmpty());
    }

    @Test
    void missingRecordAndSessionAreBenign() {
        registry.complete("missing", "done").block();
        assertTrue(registry.findStale("missing", Duration.ZERO).block().isEmpty());
    }

    @Test
    void markTimeoutRemovesFromStale() {
        AsyncToolRecord old =
                new AsyncToolRecord(
                        "r1",
                        "s1",
                        "tool",
                        "tc1",
                        AsyncToolRecord.RUNNING,
                        Instant.now().minus(Duration.ofMinutes(10)));
        registry.register(old).block();
        registry.markTimeout("r1").block();

        List<AsyncToolRecord> stale = registry.findStale("s1", Duration.ofMinutes(5)).block();
        assertTrue(stale.isEmpty());
    }

    @Test
    void isolatedBySession() {
        registry.register(
                        new AsyncToolRecord(
                                "r1",
                                "s1",
                                "tool",
                                "tc1",
                                AsyncToolRecord.RUNNING,
                                Instant.now().minus(Duration.ofMinutes(10))))
                .block();
        registry.register(
                        new AsyncToolRecord(
                                "r2",
                                "s2",
                                "tool",
                                "tc2",
                                AsyncToolRecord.RUNNING,
                                Instant.now().minus(Duration.ofMinutes(10))))
                .block();

        List<AsyncToolRecord> staleS1 = registry.findStale("s1", Duration.ofMinutes(5)).block();
        assertEquals(1, staleS1.size());
        assertEquals("r1", staleS1.get(0).id());

        List<AsyncToolRecord> staleS2 = registry.findStale("s2", Duration.ofMinutes(5)).block();
        assertEquals(1, staleS2.size());
        assertEquals("r2", staleS2.get(0).id());
    }

    @Test
    void staleScanChecksStoredSessionWhenSanitizedDirectoriesCollide() {
        var foreign =
                new AsyncToolRecord(
                        "foreign",
                        "a/b",
                        "private-tool",
                        "f",
                        AsyncToolRecord.RUNNING,
                        Instant.EPOCH);
        var mine =
                new AsyncToolRecord(
                        "mine", "a_b", "tool", "m", AsyncToolRecord.RUNNING, Instant.EPOCH);
        registry.register(foreign).block();
        registry.register(mine).block();

        assertEquals(List.of(mine), registry.findStale("a_b", Duration.ZERO).block());
        registry.markTimeout("a_b", "mine").block();
        assertTrue(registry.findStale("a_b", Duration.ZERO).block().isEmpty());
        assertEquals(List.of(foreign), registry.findStale("a/b", Duration.ZERO).block());
    }

    @Test
    void claimingATimeoutPreservesExistingRegistryOverrides() {
        var calls = new AtomicInteger();
        registry =
                new WorkspaceAsyncToolRegistry(new LocalFilesystem(tempDir, true), "/registry") {
                    @Override
                    public Mono<Void> markTimeout(String id) {
                        return Mono.defer(
                                        () -> {
                                            calls.incrementAndGet();
                                            return super.markTimeout(id);
                                        })
                                .subscribeOn(Schedulers.boundedElastic());
                    }
                };
        var record =
                new AsyncToolRecord(
                        "r", "s", "tool", "call", AsyncToolRecord.RUNNING, Instant.EPOCH);
        registry.register(record).block();

        var claim = registry.tryMarkTimeout(record);
        assertEquals(true, claim.block());
        assertEquals(false, claim.block());
        assertEquals(2, calls.get());
    }

    @Test
    void onlyTheWinningClaimSurvivesALostLegacyReceipt() {
        var receipt = Sinks.<Void>empty();
        var lostReceipt = new IllegalStateException("lost receipt");
        registry =
                new WorkspaceAsyncToolRegistry(new LocalFilesystem(tempDir, true), "/async-tools") {
                    @Override
                    public Mono<Void> markTimeout(String id) {
                        return super.markTimeout(id).then(receipt.asMono());
                    }
                };
        var record =
                new AsyncToolRecord(
                        "t", "s", "tool", "call", AsyncToolRecord.RUNNING, Instant.EPOCH);
        registry.register(record).block();

        var claim =
                registry.tryMarkTimeout(record).onErrorReturn(error -> error == lostReceipt, false);
        var winner = claim.toFuture();
        var loser = claim.toFuture();
        assertEquals(2, receipt.currentSubscriberCount());
        receipt.tryEmitError(lostReceipt).orThrow();

        assertEquals(true, winner.join());
        assertEquals(false, loser.join());
        assertTrue(registry.findStale("s", Duration.ZERO).block().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"true, false", "true, true", "false, false", "false, true"})
    void timeoutClaimChecksWhetherTheFailedEditWasApplied(boolean applied, boolean throwsError) {
        var fs =
                new LocalFilesystem(tempDir, true) {
                    @Override
                    public EditResult edit(
                            RuntimeContext ctx,
                            String path,
                            String oldText,
                            String newText,
                            boolean all) {
                        if (applied) {
                            assertTrue(super.edit(ctx, path, oldText, newText, all).isSuccess());
                        }
                        if (throwsError) throw new IllegalStateException("edit failed");
                        return EditResult.fail("edit failed");
                    }
                };
        var faulty = new WorkspaceAsyncToolRegistry(fs, "/async-tools");
        var record =
                new AsyncToolRecord(
                        "t", "s", "tool", "call", AsyncToolRecord.RUNNING, Instant.EPOCH);
        faulty.register(record).block();

        if (applied) {
            assertEquals(true, faulty.tryMarkTimeout(record).block());
        } else {
            var error =
                    assertThrows(
                            IllegalStateException.class,
                            () -> faulty.tryMarkTimeout(record).block());
            assertTrue(error.getMessage().contains("edit failed"));
        }
        assertEquals(
                applied ? List.of() : List.of(record),
                registry.findStale("s", Duration.ZERO).block());
        assertEquals(!applied, registry.tryMarkTimeout(record).block());
        assertEquals(false, registry.tryMarkTimeout(record).block());
    }

    @Test
    void timeoutForADifferentExecutionDoesNotConfirmTheFailedEdit() {
        var fs =
                new LocalFilesystem(tempDir, true) {
                    @Override
                    public EditResult edit(
                            RuntimeContext ctx,
                            String path,
                            String oldText,
                            String newText,
                            boolean all) {
                        assertTrue(
                                super.edit(
                                                ctx,
                                                path,
                                                oldText,
                                                newText.replace("first-call", "other-call"),
                                                all)
                                        .isSuccess());
                        return EditResult.fail("execution replaced");
                    }
                };
        var faulty = new WorkspaceAsyncToolRegistry(fs, "/async-tools");
        var record =
                new AsyncToolRecord(
                        "t", "s", "tool", "first-call", AsyncToolRecord.RUNNING, Instant.EPOCH);
        faulty.register(record).block();

        var error =
                assertThrows(
                        IllegalStateException.class, () -> faulty.tryMarkTimeout(record).block());
        assertTrue(error.getMessage().contains("execution replaced"));
        assertEquals(false, registry.tryMarkTimeout(record).block());
    }

    @Test
    void onlyOneWorkspaceInstanceClaimsTheRunningRecord() throws Exception {
        var other =
                new WorkspaceAsyncToolRegistry(new LocalFilesystem(tempDir, true), "/async-tools");
        var record =
                new AsyncToolRecord("t", "s", "tool", "t", AsyncToolRecord.RUNNING, Instant.EPOCH);
        registry.register(record).block();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var claims =
                    List.of(registry, other).stream()
                            .map(
                                    view ->
                                            pool.submit(
                                                    () -> {
                                                        ready.countDown();
                                                        start.await();
                                                        return view.tryMarkTimeout(record).block();
                                                    }))
                            .toList();
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            int winners = 0;
            for (var claim : claims) {
                if (claim.get(5, TimeUnit.SECONDS)) winners++;
            }
            assertEquals(1, winners);
            assertEquals(
                    AsyncToolRecord.TIMEOUT,
                    JsonUtils.getJsonCodec()
                            .fromJson(
                                    Files.readString(tempDir.resolve("async-tools/s/t.json")),
                                    AsyncToolRecord.class)
                            .status());
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void survivesCrossInstanceRecovery() {
        registry.register(
                        new AsyncToolRecord(
                                "r1",
                                "s1",
                                "tool",
                                "tc1",
                                AsyncToolRecord.RUNNING,
                                Instant.now().minus(Duration.ofMinutes(10))))
                .block();

        LocalFilesystem fs2 = new LocalFilesystem(tempDir, true, 10);
        WorkspaceAsyncToolRegistry registry2 = new WorkspaceAsyncToolRegistry(fs2, "/async-tools");

        List<AsyncToolRecord> stale = registry2.findStale("s1", Duration.ofMinutes(5)).block();
        assertEquals(1, stale.size());
        assertEquals("r1", stale.get(0).id());
    }
}
