// Copyright 2024-2026 the original author or authors.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package sandbox

import (
	"context"
	"testing"
	"time"

	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/client/fake"

	"github.com/agentscope-ai/agentscope-java/agentscope-examples/managed-agents/control-plane/v2/api/v1alpha1"
)

func boundClaim(name string, created time.Time, idleTimeout string) *v1alpha1.SandboxClaim {
	return &v1alpha1.SandboxClaim{
		ObjectMeta: metav1.ObjectMeta{
			Name:              name,
			Namespace:         "default",
			CreationTimestamp: metav1.NewTime(created),
		},
		Spec: v1alpha1.SandboxClaimSpec{
			AgentRef:   v1alpha1.ObjectReference{Name: "agent"},
			SessionRef: v1alpha1.ObjectReference{Name: "sess-1"},
			SandboxTemplate: v1alpha1.SandboxTemplateSpec{
				Lifecycle: &v1alpha1.SandboxLifecycle{IdleTimeout: idleTimeout},
			},
		},
		Status: v1alpha1.SandboxClaimStatus{
			Phase:      v1alpha1.SandboxPhaseBound,
			SandboxRef: &v1alpha1.ObjectReference{Name: "agent-" + name, Namespace: "agent-sandboxes"},
		},
	}
}

func boundClaimNoLifecycle(name string) *v1alpha1.SandboxClaim {
	return &v1alpha1.SandboxClaim{
		ObjectMeta: metav1.ObjectMeta{Name: name, Namespace: "default"},
		Spec: v1alpha1.SandboxClaimSpec{
			AgentRef: v1alpha1.ObjectReference{Name: "agent"},
		},
		Status: v1alpha1.SandboxClaimStatus{Phase: v1alpha1.SandboxPhaseBound},
	}
}

func TestCheckIdleTimeout(t *testing.T) {
	m := NewLifecycleManager(nil, nil)

	tests := []struct {
		name  string
		claim *v1alpha1.SandboxClaim
		want  bool
	}{
		{
			name:  "not bound",
			claim: &v1alpha1.SandboxClaim{Status: v1alpha1.SandboxClaimStatus{Phase: v1alpha1.SandboxPhasePending}},
			want:  false,
		},
		{
			name:  "bound without lifecycle spec",
			claim: boundClaimNoLifecycle("no-lifecycle"),
			want:  false,
		},
		{
			name:  "invalid duration string",
			claim: boundClaim("bad-duration", time.Now().Add(-2*time.Hour), "not-a-duration"),
			want:  false,
		},
		{
			name:  "within timeout window",
			claim: boundClaim("fresh", time.Now().Add(-1*time.Minute), "1h"),
			want:  false,
		},
		{
			name:  "past timeout window",
			claim: boundClaim("expired", time.Now().Add(-2*time.Hour), "1h"),
			want:  true,
		},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			if got := m.CheckIdleTimeout(context.Background(), tt.claim); got != tt.want {
				t.Errorf("CheckIdleTimeout() = %v, want %v", got, tt.want)
			}
		})
	}
}

func TestReleaseExpiredReleasesOnlyExpiredBoundClaims(t *testing.T) {
	s := newBrokerTestScheme(t)
	expired := boundClaim("expired", time.Now().Add(-2*time.Hour), "1h")
	fresh := boundClaim("fresh", time.Now(), "1h")

	c := fake.NewClientBuilder().WithScheme(s).WithObjects(expired, fresh).
		WithStatusSubresource(&v1alpha1.SandboxClaim{}).Build()

	m := NewLifecycleManager(c, NewBroker(c, "agent-sandboxes"))
	ctx := context.Background()

	if err := m.ReleaseExpired(ctx, "default"); err != nil {
		t.Fatalf("ReleaseExpired() error = %v", err)
	}

	var got v1alpha1.SandboxClaim
	if err := c.Get(ctx, client.ObjectKey{Namespace: "default", Name: "expired"}, &got); err != nil {
		t.Fatalf("get expired claim: %v", err)
	}
	if got.Status.Phase != v1alpha1.SandboxPhaseReleased {
		t.Errorf("expired claim Status.Phase = %v, want %v", got.Status.Phase, v1alpha1.SandboxPhaseReleased)
	}

	if err := c.Get(ctx, client.ObjectKey{Namespace: "default", Name: "fresh"}, &got); err != nil {
		t.Fatalf("get fresh claim: %v", err)
	}
	if got.Status.Phase != v1alpha1.SandboxPhaseBound {
		t.Errorf("fresh claim Status.Phase = %v, want still %v", got.Status.Phase, v1alpha1.SandboxPhaseBound)
	}
}

func TestHandleSessionTerminationReleasesMatchingClaims(t *testing.T) {
	s := newBrokerTestScheme(t)
	matching := boundClaim("matching", time.Now(), "1h")
	other := boundClaim("other", time.Now(), "1h")
	other.Spec.SessionRef = v1alpha1.ObjectReference{Name: "different-session"}

	c := fake.NewClientBuilder().WithScheme(s).WithObjects(matching, other).
		WithStatusSubresource(&v1alpha1.SandboxClaim{}).Build()

	m := NewLifecycleManager(c, NewBroker(c, "agent-sandboxes"))
	ctx := context.Background()

	if err := m.HandleSessionTermination(ctx, "sess-1", "default"); err != nil {
		t.Fatalf("HandleSessionTermination() error = %v", err)
	}

	var got v1alpha1.SandboxClaim
	if err := c.Get(ctx, client.ObjectKey{Namespace: "default", Name: "matching"}, &got); err != nil {
		t.Fatalf("get matching claim: %v", err)
	}
	if got.Status.Phase != v1alpha1.SandboxPhaseReleased {
		t.Errorf("matching claim Status.Phase = %v, want %v", got.Status.Phase, v1alpha1.SandboxPhaseReleased)
	}

	if err := c.Get(ctx, client.ObjectKey{Namespace: "default", Name: "other"}, &got); err != nil {
		t.Fatalf("get other claim: %v", err)
	}
	if got.Status.Phase != v1alpha1.SandboxPhaseBound {
		t.Errorf("other claim Status.Phase = %v, want still %v", got.Status.Phase, v1alpha1.SandboxPhaseBound)
	}
}
