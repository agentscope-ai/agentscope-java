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
package io.agentscope.harness.agent.team;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LocalTeamClientTest {

    @Test
    void assignThenOwnerClaim_selfClaimRejectedForOthers() {
        LocalTeamClient client = new LocalTeamClient(new InMemoryStore());
        client.createTeam(
                        new TeamCreateSpec(
                                "t1",
                                "ns",
                                "obj",
                                "lead-agent",
                                "",
                                List.of(new TeamMemberSpec("alice", "a", "", "byo"))))
                .block();

        TeamTask created = client.createTask("ns", "t1", "work", "", List.of(), "").block();
        TeamTask assigned =
                client.assignTask("ns", "t1", created.taskId(), "alice", created.version()).block();
        assertEquals("alice", assigned.owner());
        assertEquals(TeamTask.PENDING, assigned.state());

        assertThrows(
                TeamConflictException.class,
                () ->
                        client.claimTask("ns", "t1", assigned.taskId(), "bob", assigned.version())
                                .block());

        TeamTask started =
                client.claimTask("ns", "t1", assigned.taskId(), "alice", assigned.version())
                        .block();
        assertEquals(TeamTask.IN_PROGRESS, started.state());
    }

    @Test
    void claimWithExpectedVersionZero_usesCurrentVersion() {
        LocalTeamClient client = new LocalTeamClient(new InMemoryStore());
        client.createTeam(new TeamCreateSpec("t0", "ns", "obj", "lead", "", List.of())).block();
        TeamTask created = client.createTask("ns", "t0", "work", "", List.of(), "w1").block();
        assertEquals(1L, created.version());

        TeamTask claimed = client.claimTask("ns", "t0", created.taskId(), "w1", 0L).block();
        assertEquals(TeamTask.IN_PROGRESS, claimed.state());
        assertEquals("w1", claimed.owner());

        // Idempotent second claim by same owner.
        TeamTask again = client.claimTask("ns", "t0", created.taskId(), "w1", 0L).block();
        assertEquals(TeamTask.IN_PROGRESS, again.state());
    }

    @Test
    void listClaimableTasks_includesAssignedToMember() {
        LocalTeamClient client = new LocalTeamClient(new InMemoryStore());
        client.createTeam(new TeamCreateSpec("tc", "ns", "obj", "lead", "", List.of())).block();
        TeamTask assigned = client.createTask("ns", "tc", "for-w1", "", List.of(), "w1").block();
        TeamTask open = client.createTask("ns", "tc", "open", "", List.of(), "").block();

        assertEquals(1, client.listClaimableTasks("ns", "tc").block().size());
        List<TeamTask> forW1 = client.listClaimableTasks("ns", "tc", "w1").block();
        assertEquals(2, forW1.size());
        assertTrue(forW1.stream().anyMatch(t -> t.taskId().equals(assigned.taskId())));
        assertTrue(forW1.stream().anyMatch(t -> t.taskId().equals(open.taskId())));
    }

    @Test
    void completeTask_notifiesLeadWithResult() {
        LocalTeamClient client = new LocalTeamClient(new InMemoryStore());
        client.createTeam(new TeamCreateSpec("done", "ns", "obj", "lead", "", List.of())).block();
        TeamTask task = client.createTask("ns", "done", "ship it", "", List.of(), "w1").block();
        client.claimTask("ns", "done", task.taskId(), "w1", 0L).block();

        client.completeTask("ns", "done", task.taskId(), "shipped in commit abc123").block();

        List<TeamMessage> inbox = leadInbox(client, "done");
        assertEquals(1, inbox.size());
        assertEquals("w1", inbox.get(0).from());
        assertTrue(inbox.get(0).content().contains("completed"));
        assertTrue(inbox.get(0).content().contains("shipped in commit abc123"));
    }

    @Test
    void failTask_marksFailedNotifiesLeadAndIsTerminal() {
        LocalTeamClient client = new LocalTeamClient(new InMemoryStore());
        client.createTeam(new TeamCreateSpec("bad", "ns", "obj", "lead", "", List.of())).block();
        TeamTask task = client.createTask("ns", "bad", "risky", "", List.of(), "w1").block();
        client.claimTask("ns", "bad", task.taskId(), "w1", 0L).block();

        TeamTask failed = client.failTask("ns", "bad", task.taskId(), "sandbox exploded").block();
        assertEquals(TeamTask.FAILED, failed.state());
        assertEquals("sandbox exploded", failed.result());
        assertTrue(TeamTask.isTerminal(failed.state()));

        List<TeamMessage> inbox = leadInbox(client, "bad");
        assertEquals(1, inbox.size());
        assertTrue(inbox.get(0).content().contains("sandbox exploded"));

        assertThrows(
                TeamConflictException.class,
                () -> client.failTask("ns", "bad", task.taskId(), "again").block());
        assertTrue(client.listClaimableTasks("ns", "bad", "w1").block().isEmpty());
    }

    private static List<TeamMessage> leadInbox(LocalTeamClient client, String team) {
        return inboxOf(client, team, "lead");
    }

    private static List<TeamMessage> inboxOf(LocalTeamClient client, String team, String member) {
        return client.listMessages("ns", team, 50).block().stream()
                .filter(m -> member.equals(m.to()))
                .toList();
    }

    @Test
    void assignTask_notifiesOwnerWithTaskAndDescription() {
        LocalTeamClient client = new LocalTeamClient(new InMemoryStore());
        client.createTeam(new TeamCreateSpec("nudge", "ns", "obj", "lead", "", List.of())).block();
        TeamTask open =
                client.createTask("ns", "nudge", "collect docs", "read the guide", List.of(), "")
                        .block();
        assertTrue(inboxOf(client, "nudge", "w1").isEmpty(), "unowned task notifies nobody");

        client.assignTask("ns", "nudge", open.taskId(), "w1", open.version()).block();

        List<TeamMessage> inbox = inboxOf(client, "nudge", "w1");
        assertEquals(1, inbox.size());
        assertEquals("lead", inbox.get(0).from());
        assertTrue(inbox.get(0).content().contains(open.taskId()));
        assertTrue(inbox.get(0).content().contains("read the guide"));
        assertTrue(inbox.get(0).content().contains("claimTask"));
    }

    @Test
    void selfAddressedMessage_isRejected() {
        LocalTeamClient client = new LocalTeamClient(new InMemoryStore());
        client.createTeam(new TeamCreateSpec("echo", "ns", "obj", "lead", "", List.of())).block();

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        client.sendMessage("ns", "echo", "lead", "lead", "here are the docs")
                                .block());
        assertTrue(inboxOf(client, "echo", "lead").isEmpty());
    }

    @Test
    void createTaskWithOwner_notifiesOwnerImmediately() {
        LocalTeamClient client = new LocalTeamClient(new InMemoryStore());
        client.createTeam(new TeamCreateSpec("direct", "ns", "obj", "lead", "", List.of())).block();

        client.createTask("ns", "direct", "ship it", "", List.of(), "w1").block();

        assertEquals(1, inboxOf(client, "direct", "w1").size());
        assertTrue(inboxOf(client, "direct", "lead").isEmpty(), "lead must not notify itself");
    }

    @Test
    void concurrentSelfClaim_onlyOneWins() throws Exception {
        LocalTeamClient client = new LocalTeamClient(new InMemoryStore());
        client.createTeam(new TeamCreateSpec("race", "ns", "obj", "lead", "", List.of())).block();
        TeamTask task = client.createTask("ns", "race", "one", "", List.of(), "").block();

        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        Thread t1 =
                new Thread(
                        () -> {
                            try {
                                start.await();
                                client.claimTask("ns", "race", task.taskId(), "a", task.version())
                                        .block();
                                wins.incrementAndGet();
                            } catch (TeamConflictException e) {
                                conflicts.incrementAndGet();
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                        });
        Thread t2 =
                new Thread(
                        () -> {
                            try {
                                start.await();
                                client.claimTask("ns", "race", task.taskId(), "b", task.version())
                                        .block();
                                wins.incrementAndGet();
                            } catch (TeamConflictException e) {
                                conflicts.incrementAndGet();
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                        });
        t1.start();
        t2.start();
        start.countDown();
        t1.join();
        t2.join();
        assertEquals(1, wins.get());
        assertEquals(1, conflicts.get());
        assertTrue(client.listClaimableTasks("ns", "race").block().isEmpty());
    }

    @Test
    void taskBoardKeepsAllTasksAndAllocatesIdsBeyondTheFirstPage() {
        LocalTeamClient client = new LocalTeamClient(new InMemoryStore());
        client.createTeam(new TeamCreateSpec("large", "ns", "obj", "lead", "", List.of())).block();

        for (int index = 1; index <= 551; index++) {
            TeamTask task =
                    client.createTask("ns", "large", "work " + index, "", List.of(), "").block();
            assertEquals("task-" + index, task.taskId());
        }

        assertEquals(551, client.listTasks("ns", "large").block().size());
        assertEquals(551, client.listClaimableTasks("ns", "large").block().size());
    }

    @Test
    void taskBoardContinuesAfterShortPagesAndFindsCompletedDependencies() {
        LocalTeamClient client = new LocalTeamClient(new ShortPageStore());
        client.createTeam(new TeamCreateSpec("short", "ns", "obj", "lead", "", List.of())).block();
        client.createTask("ns", "short", "first", "", List.of(), "").block();
        TeamTask upstream = client.createTask("ns", "short", "upstream", "", List.of(), "").block();
        TeamTask dependent =
                client.createTask(
                                "ns", "short", "after upstream", "", List.of(upstream.taskId()), "")
                        .block();
        assertEquals("task-3", dependent.taskId());
        assertEquals(3, client.listTasks("ns", "short").block().size());
        assertEquals(
                List.of("task-1", "task-2"),
                client.listClaimableTasks("ns", "short").block().stream()
                        .map(TeamTask::taskId)
                        .toList());

        client.claimTask("ns", "short", upstream.taskId(), "worker", upstream.version()).block();
        client.completeTask("ns", "short", upstream.taskId(), "done").block();

        assertEquals(
                List.of("task-1", dependent.taskId()),
                client.listClaimableTasks("ns", "short").block().stream()
                        .map(TeamTask::taskId)
                        .toList());
    }

    @Test
    void missingValueInOneKeyPageDoesNotHideLaterTasks() {
        AtomicBoolean omitSecond = new AtomicBoolean();
        InMemoryStore store =
                new ShortPageStore() {
                    @Override
                    public List<StoreItem> getMany(List<String> namespace, List<String> keys) {
                        return super.getMany(namespace, keys).stream()
                                .filter(item -> !omitSecond.get() || !"task-2".equals(item.key()))
                                .toList();
                    }
                };
        LocalTeamClient client = new LocalTeamClient(store);
        client.createTeam(new TeamCreateSpec("missing", "ns", "obj", "lead", "", List.of()))
                .block();
        for (int i = 1; i <= 3; i++) {
            client.createTask("ns", "missing", "work " + i, "", List.of(), "").block();
        }

        // The key listing still returns task-2, but its value is no longer readable.
        omitSecond.set(true);
        assertEquals(
                List.of("task-1", "task-3"),
                client.listTasks("ns", "missing").block().stream().map(TeamTask::taskId).toList());
        assertEquals(
                List.of("task-1", "task-3"),
                client.listClaimableTasks("ns", "missing").block().stream()
                        .map(TeamTask::taskId)
                        .toList());
    }

    @Test
    void concurrentTaskInsertionDoesNotDuplicateTasksAcrossPages() {
        AtomicBoolean insertDuringRead = new AtomicBoolean();
        InMemoryStore store =
                new InMemoryStore() {
                    @Override
                    public List<String> listKeys(
                            List<String> namespace, String prefix, int limit, int offset) {
                        List<String> keys = super.listKeys(namespace, prefix, limit, offset);
                        if (offset == 0 && insertDuringRead.compareAndSet(true, false)) {
                            // Another client inserts after the reader has listed its first page.
                            // task-501 sorts before the last key in that page.
                            TeamTask inserted =
                                    new LocalTeamClient(this)
                                            .createTask("ns", "overlap", "new", "", List.of(), "")
                                            .block(Duration.ofSeconds(10));
                            assertEquals("task-501", inserted.taskId());
                        }
                        return keys;
                    }
                };
        LocalTeamClient client = new LocalTeamClient(store);
        client.createTeam(new TeamCreateSpec("overlap", "ns", "obj", "lead", "", List.of()))
                .block();
        for (int i = 1; i <= 500; i++) {
            client.createTask("ns", "overlap", "work " + i, "", List.of(), "").block();
        }

        insertDuringRead.set(true);
        List<TeamTask> during = client.listTasks("ns", "overlap").block(Duration.ofSeconds(10));
        assertEquals(during.size(), during.stream().map(TeamTask::taskId).distinct().count());
        assertEquals(500, during.size());

        // A stable read must see every task, including the concurrent insertion.
        List<TeamTask> after = client.listTasks("ns", "overlap").block();
        assertEquals(501, after.size());
        assertEquals(501, after.stream().map(TeamTask::taskId).distinct().count());
        assertTrue(after.stream().anyMatch(task -> task.taskId().equals("task-501")));
    }

    private static class ShortPageStore extends InMemoryStore {
        @Override
        public List<StoreItem> search(List<String> namespace, int limit, int offset) {
            return super.search(namespace, Math.min(limit, 1), offset);
        }

        @Override
        public List<String> listKeys(List<String> namespace, String prefix, int limit, int offset) {
            return super.listKeys(namespace, prefix, Math.min(limit, 1), offset);
        }
    }
}
