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

package httpapi

import (
	"context"
	"fmt"
	"sync/atomic"
	"testing"

	serviceapi "github.com/agentscope-ai/agentscope-java/agentscope-service/service-controlplane/v2/internal/invocation"
	"github.com/agentscope-ai/agentscope-java/agentscope-service/service-controlplane/v2/internal/store"
	"github.com/google/uuid"
)

// lockCountingStore counts WithSessionLock acquisitions so the projection
// catch-up cost cannot silently regress to one lock per event.
type lockCountingStore struct {
	store.Store
	locks atomic.Int64
}

func (s *lockCountingStore) WithSessionLock(ctx context.Context, sessionKey string, fn func(context.Context) error) error {
	s.locks.Add(1)
	return s.Store.WithSessionLock(ctx, sessionKey, fn)
}

func TestPublicSessionEventCatchUpDoesNotLockPerEvent(t *testing.T) {
	s, st, a := sessionTestFixture(t)
	body := `{"target":{"type":"agent","id":"` + a.ID.String() + `"}}`
	v := decodeSessionTest(t, sessionTestRequest(s, "POST", "/api/v1/agent-sessions", body, "create", ""), 201)
	base := "/api/v1/agent-sessions/" + v["id"].(string)
	turn := decodeSessionTest(t, sessionTestRequest(s, "POST", base+"/turns", `{"message":"hello"}`, "turn", ""), 202)

	const seeded = 200
	journal := serviceapi.Journal{Store: st, Tenant: "t", InvocationID: uuid.MustParse(turn["id"].(string))}
	for n := 0; n < seeded; n++ {
		if _, err := journal.Append(t.Context(), fmt.Sprintf("seed-%d", n), "item.delta", map[string]any{"item_id": "m", "content": []any{map[string]any{"type": "text", "text": "x"}}}); err != nil {
			t.Fatal(err)
		}
	}

	counting := &lockCountingStore{Store: st}
	countingServer := NewServer(ServerOptions{Store: counting, AuthToken: "console", DefaultTenant: "t", DefaultNamespace: "n"})
	page := decodeSessionTest(t, sessionTestRequest(countingServer, "GET", base+"/events?limit=1000", "", "", ""), 200)
	deltas := 0
	for _, raw := range page["data"].([]any) {
		if raw.(map[string]any)["type"] == "item.delta" {
			deltas++
		}
	}
	if deltas != seeded {
		t.Fatalf("projected %d of %d seeded events", deltas, seeded)
	}
	// One lock per projected event would need at least `seeded` acquisitions;
	// batched projection stays proportional to pages, not events.
	if got := counting.locks.Load(); got > seeded/2 {
		t.Fatalf("event catch-up acquired %d session locks for %d events", got, seeded)
	}
}
