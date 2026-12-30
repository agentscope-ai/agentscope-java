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
package io.agentscope.harness.agent.skill.curator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;
import io.agentscope.harness.agent.filesystem.remote.store.StoreItem;
import io.agentscope.harness.agent.skill.curator.SkillUsageRecord.State;
import java.util.List;
import org.junit.jupiter.api.Test;

class SkillUsageStoreBaseStoreTest {

    @Test
    void baseStoreBackend_persistsAcrossStoreInstances() {
        InMemoryStore store = new InMemoryStore();
        SkillUsageStore writer = SkillUsageStore.baseStore(store);
        writer.markAgentDraft("persist", "session-1");
        writer.bumpUse("persist");

        SkillUsageStore reader = SkillUsageStore.baseStore(store);
        SkillUsageRecord rec = reader.get("persist").orElseThrow();
        assertEquals("agent-draft", rec.createdBy());
        assertEquals(1, rec.useCount());
        assertEquals("session-1", rec.sourceSessionId());
    }

    @Test
    void baseStoreBackend_casMutationsAccumulate() {
        InMemoryStore store = new InMemoryStore();
        SkillUsageStore usageStore = SkillUsageStore.baseStore(store);
        usageStore.markAgentDraft("hot", null);
        usageStore.bumpView("hot");
        usageStore.bumpView("hot");
        usageStore.markAgentCreated("hot", "reviewer", List.of("prod"));

        SkillUsageRecord rec = usageStore.get("hot").orElseThrow();
        assertEquals("agent", rec.createdBy());
        assertEquals(2, rec.viewCount());
        assertEquals(State.ACTIVE, rec.state());
        assertEquals(List.of("prod"), rec.environments());
    }

    @Test
    void baseStoreBackend_forgetRemovesKey() {
        InMemoryStore store = new InMemoryStore();
        SkillUsageStore usageStore = SkillUsageStore.baseStore(store);
        usageStore.markAgentDraft("gone", null);
        assertTrue(usageStore.get("gone").isPresent());

        usageStore.forget("gone");
        assertTrue(usageStore.get("gone").isEmpty());
    }

    @Test
    void baseStoreBackend_agentCreatedReportListsTrackedSkills() {
        InMemoryStore store = new InMemoryStore();
        SkillUsageStore usageStore = SkillUsageStore.baseStore(store);
        usageStore.markAgentDraft("d1", null);
        usageStore.save(java.util.Map.of("external", SkillUsageRecord.defaults()));

        var report = usageStore.agentCreatedReport();
        assertEquals(1, report.size());
        assertEquals("d1", report.get(0).getKey());
    }

    @Test
    void loadAll_walksPastTheFirstPage() {
        InMemoryStore store = new InMemoryStore();
        SkillUsageStore writer = SkillUsageStore.baseStore(store);
        for (int i = 1000; i <= 2000; i++) {
            writer.markAgentDraft("skill-" + i, "session-1");
        }
        SkillUsageStore reader = SkillUsageStore.baseStore(store);
        assertTrue(reader.get("skill-2000").isPresent());
        assertEquals(1001, reader.load().size(), "records after the first page must load");
        assertEquals(1001, reader.agentCreatedReport().size());
    }

    @Test
    void loadAll_terminatesWhenABackendIgnoresTheOffset() {
        InMemoryStore store = new InMemoryStore();
        SkillUsageStore writer = SkillUsageStore.baseStore(store);
        for (int i = 0; i < 1200; i++) {
            writer.markAgentDraft("skill-" + i, "session-1");
        }
        // A backend that answers every offset with the same first page must not loop
        // forever: the walk stops once a page yields no new keys.
        io.agentscope.harness.agent.filesystem.remote.store.BaseStore stale =
                org.mockito.Mockito.mock(
                        io.agentscope.harness.agent.filesystem.remote.store.BaseStore.class);
        org.mockito.Mockito.when(
                        stale.search(
                                org.mockito.ArgumentMatchers.anyList(),
                                org.mockito.ArgumentMatchers.anyInt(),
                                org.mockito.ArgumentMatchers.anyInt()))
                .thenAnswer(inv -> store.search(inv.getArgument(0), inv.getArgument(1), 0));
        assertEquals(
                1000,
                SkillUsageStore.baseStore(stale).load().size(),
                "the walk returns the delivered page and stops instead of looping");
    }

    @Test
    void loadAll_shortPageWithMalformedRecordStillWalks() {
        // A backend that returns one item per page must not stall on a
        // malformed record: the walk tracks the keys the backend returned,
        // so a page of undecodable entries still advances and the valid
        // record on the next page loads (#5192).
        io.agentscope.harness.agent.filesystem.remote.store.BaseStore paged =
                org.mockito.Mockito.mock(
                        io.agentscope.harness.agent.filesystem.remote.store.BaseStore.class);
        InMemoryStore store = new InMemoryStore();
        SkillUsageStore writer = SkillUsageStore.baseStore(store);
        writer.markAgentDraft("good", "session-1");

        var malformed =
                new io.agentscope.harness.agent.filesystem.remote.store.StoreItem(
                        "bad", java.util.Map.of("state", 12345), 1L);
        var good =
                store.search(List.of("skills", "usage"), 10, 0).stream()
                        .filter(item -> "good".equals(item.key()))
                        .findFirst()
                        .orElseThrow();
        var pages = List.of(List.of(malformed), List.of(good), List.<StoreItem>of());
        var pagesSeen = new int[] {0};
        org.mockito.Mockito.when(
                        paged.search(
                                org.mockito.ArgumentMatchers.anyList(),
                                org.mockito.ArgumentMatchers.anyInt(),
                                org.mockito.ArgumentMatchers.anyInt()))
                .thenAnswer(
                        inv -> {
                            int index = Math.min(pagesSeen[0]++, pages.size() - 1);
                            return pages.get(index);
                        });

        var loaded = SkillUsageStore.baseStore(paged).load();

        assertEquals(java.util.Set.of("good"), loaded.keySet());
        assertEquals("session-1", loaded.get("good").sourceSessionId());
    }
}
