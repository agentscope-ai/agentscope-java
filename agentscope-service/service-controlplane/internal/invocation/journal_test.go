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

package invocation

import (
	"context"
	"encoding/json"
	"fmt"
	"testing"

	"github.com/agentscope-ai/agentscope-java/agentscope-service/service-controlplane/v2/internal/store"
	_ "github.com/agentscope-ai/agentscope-java/agentscope-service/service-controlplane/v2/internal/store/memory"
	"github.com/google/uuid"
)

func TestJournalSnapshotRetainsPrefixesAndToolFragments(t *testing.T) {
	ctx := context.Background()
	st, err := store.Open(ctx, store.Config{Driver: store.DriverMemory})
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	j := Journal{Store: st, Tenant: "t", InvocationID: uuid.New()}
	appendEvent := func(key, kind string, data map[string]any) {
		t.Helper()
		if _, err := j.Append(ctx, key, kind, data); err != nil {
			t.Fatal(err)
		}
	}
	d := func(content ...any) map[string]any {
		return map[string]any{"execution_id": "a", "item_id": "m", "content": content}
	}
	appendEvent("1", "item.delta", d(map[string]any{"type": "text", "text": "before "}))
	appendEvent("2", "item.delta", d(map[string]any{"type": "text", "text": "refresh"}, map[string]any{"type": "tool_use", "id": "tool-1", "name": "search", "content": "{\"q\":"}))
	appendEvent("3", "item.delta", d(map[string]any{"type": "tool_use", "content": "\"x\"}"}))
	appendEvent("3", "item.delta", d(map[string]any{"type": "tool_use", "content": "\"x\"}"}))
	snapshot, err := j.Snapshot(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if got := field(object(blocks(object(snapshot.Items["m"]["item"])["content"])[0]), "text"); got != "before refresh" {
		t.Fatalf("lost prefix %q", got)
	}
	if got := field(snapshot.Tools["a:tool-1"], "arguments"); got != "{\"q\":\"x\"}" {
		t.Fatalf("bad arguments %q", got)
	}
	appendEvent("4", "tool.completed", map[string]any{"execution_id": "a", "tool_call_id": "tool-1", "output": []any{"ok"}})
	events, _, more, err := j.Events(ctx, snapshot.AsOf, 10)
	if err != nil || more || len(events) != 1 || events[0].Type != "tool.completed" {
		t.Fatalf("replay %v %v %v", events, more, err)
	}
	if _, err = Position(uuid.New(), snapshot.AsOf); err == nil {
		t.Fatal("accepted cross-invocation cursor")
	}
}
func TestUncommittedSourceIndexCannotAliasAnotherEvent(t *testing.T) {
	ctx := context.Background()
	st, _ := store.Open(ctx, store.Config{Driver: store.DriverMemory})
	defer st.Close()
	j := Journal{Store: st, Tenant: "t", InvocationID: uuid.New()}
	id := uuid.NewSHA1(j.InvocationID, []byte("orphan")).String()
	raw, _ := json.Marshal(sourceReceipt{Sequence: 1})
	_, _ = st.KV().Put(ctx, "t", j.path(), "source/"+id, raw)
	if _, err := j.Append(ctx, "other", "step.updated", map[string]any{"step_id": "b"}); err != nil {
		t.Fatal(err)
	}
	event, err := j.Append(ctx, "orphan", "step.updated", map[string]any{"step_id": "a"})
	if err != nil {
		t.Fatal(err)
	}
	if event.Sequence != 2 {
		t.Fatalf("orphan aliased committed event: %+v", event)
	}
}
func TestSchemasSupportNestedConstraintsAndBlockRemoteReferences(t *testing.T) {
	schema := json.RawMessage(`{"type":"object","properties":{"n":{"type":"integer","minimum":2}},"required":["n"],"additionalProperties":false}`)
	if err := Validate(schema, map[string]any{"n": float64(1)}); err == nil {
		t.Fatal("minimum not enforced")
	}
	if err := Validate(schema, map[string]any{"n": float64(2)}); err != nil {
		t.Fatal(err)
	}
	if err := CheckSchema(json.RawMessage(`{"$ref":"https://example.invalid/schema"}`)); err == nil {
		t.Fatal("remote schema allowed")
	}
}

type countingKV struct {
	store.KVRepository
	gets         int
	searchAfters int
}

func (c *countingKV) Get(ctx context.Context, tenant, nsPath, key string) (*store.KVItem, error) {
	c.gets++
	return c.KVRepository.Get(ctx, tenant, nsPath, key)
}

func (c *countingKV) SearchAfter(ctx context.Context, tenant, nsPath, afterKey string, limit int) ([]*store.KVItem, error) {
	c.searchAfters++
	return c.KVRepository.SearchAfter(ctx, tenant, nsPath, afterKey, limit)
}

type countingStore struct {
	store.Store
	kv *countingKV
}

func (s countingStore) KV() store.KVRepository { return s.kv }

func TestJournalEventsReadsPageWithOneRangeQuery(t *testing.T) {
	ctx := context.Background()
	st, err := store.Open(ctx, store.Config{Driver: store.DriverMemory})
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	j := Journal{Store: st, Tenant: "t", InvocationID: uuid.New()}
	const total = 120
	for i := 0; i < total; i++ {
		if _, err = j.Append(ctx, fmt.Sprintf("event-%03d", i), "item.delta", map[string]any{"n": i}); err != nil {
			t.Fatal(err)
		}
	}
	counting := &countingKV{KVRepository: st.KV()}
	reader := Journal{Store: countingStore{Store: st, kv: counting}, Tenant: "t", InvocationID: j.InvocationID}

	events, next, more, err := reader.Events(ctx, "", 100)
	if err != nil || len(events) != 100 || !more {
		t.Fatalf("first page: events=%d more=%v err=%v", len(events), more, err)
	}
	if counting.searchAfters != 1 || counting.gets != 1 {
		t.Fatalf("first page used %d range reads and %d gets, want 1 and 1", counting.searchAfters, counting.gets)
	}

	counting.gets, counting.searchAfters = 0, 0
	events, _, more, err = reader.Events(ctx, next, 100)
	if err != nil || len(events) != total-100 || more {
		t.Fatalf("second page: events=%d more=%v err=%v", len(events), more, err)
	}
	if counting.searchAfters != 1 || counting.gets != 1 {
		t.Fatalf("second page used %d range reads and %d gets, want 1 and 1", counting.searchAfters, counting.gets)
	}
	for i, event := range events {
		if event.Sequence != int64(101+i) {
			t.Fatalf("event %d sequence = %d, want %d", i, event.Sequence, 101+i)
		}
	}
}

func TestJournalEventsReportsMissingSequence(t *testing.T) {
	ctx := context.Background()
	st, err := store.Open(ctx, store.Config{Driver: store.DriverMemory})
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	j := Journal{Store: st, Tenant: "t", InvocationID: uuid.New()}
	for n := 1; n <= 3; n++ {
		if _, err = j.Append(ctx, fmt.Sprintf("event-%d", n), "item.delta", map[string]any{"n": n}); err != nil {
			t.Fatal(err)
		}
	}
	if err = st.KV().Delete(ctx, "t", j.path()+"/events", fmt.Sprintf("%020d", 2)); err != nil {
		t.Fatal(err)
	}
	if _, _, _, err = j.Events(ctx, "", 10); err == nil {
		t.Fatal("missing journal event was silently skipped")
	}
}
