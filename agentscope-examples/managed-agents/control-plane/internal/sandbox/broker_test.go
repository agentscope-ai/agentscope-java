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

	apierrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/apis/meta/v1/unstructured"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/runtime/schema"
	"k8s.io/apimachinery/pkg/types"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/client/fake"

	"github.com/agentscope-ai/agentscope-java/agentscope-examples/managed-agents/control-plane/v2/api/v1alpha1"
)

// sandboxResourceGVK is the agent-sandbox.sigs.k8s.io Sandbox kind that
// Broker creates. It is an external CRD (not compiled into this module), so
// tests register it on a scoped scheme as an unstructured type rather than
// relying on a generated Go type.
var sandboxResourceGVK = schema.GroupVersionKind{
	Group:   "agent-sandbox.sigs.k8s.io",
	Version: "v1alpha1",
	Kind:    "Sandbox",
}

func newBrokerTestScheme(t *testing.T) *runtime.Scheme {
	t.Helper()
	s := runtime.NewScheme()
	if err := v1alpha1.AddToScheme(s); err != nil {
		t.Fatalf("add v1alpha1 to scheme: %v", err)
	}
	s.AddKnownTypeWithName(sandboxResourceGVK, &unstructured.Unstructured{})
	listGVK := sandboxResourceGVK.GroupVersion().WithKind(sandboxResourceGVK.Kind + "List")
	s.AddKnownTypeWithName(listGVK, &unstructured.UnstructuredList{})
	return s
}

func newTestClaim(name string) *v1alpha1.SandboxClaim {
	return &v1alpha1.SandboxClaim{
		ObjectMeta: metav1.ObjectMeta{Name: name, Namespace: "default", UID: types.UID("test-uid-" + name)},
		Spec: v1alpha1.SandboxClaimSpec{
			AgentRef:   v1alpha1.ObjectReference{Name: "my-agent"},
			SessionRef: v1alpha1.ObjectReference{Name: "sess-1"},
			SandboxTemplate: v1alpha1.SandboxTemplateSpec{
				PodTemplate: &v1alpha1.PodTemplateSpec{
					Containers: []v1alpha1.ContainerSpec{{Name: "sandbox", Image: "example/sandbox:latest"}},
				},
				Lifecycle: &v1alpha1.SandboxLifecycle{IdleTimeout: "1h"},
				Network:   &v1alpha1.NetworkPolicy{AllowedDomains: []string{"example.com"}},
			},
		},
	}
}

func TestBrokerProvisionCreatesSandboxAndBindsClaim(t *testing.T) {
	s := newBrokerTestScheme(t)
	claim := newTestClaim("claim-1")
	c := fake.NewClientBuilder().WithScheme(s).WithObjects(claim).
		WithStatusSubresource(&v1alpha1.SandboxClaim{}).Build()

	b := NewBroker(c, "agent-sandboxes")
	ctx := context.Background()

	if err := b.Provision(ctx, claim); err != nil {
		t.Fatalf("Provision() error = %v", err)
	}

	if claim.Status.Phase != v1alpha1.SandboxPhaseBound {
		t.Errorf("Status.Phase = %v, want %v", claim.Status.Phase, v1alpha1.SandboxPhaseBound)
	}
	wantSandboxName := "my-agent-claim-1"
	if claim.Status.SandboxRef == nil || claim.Status.SandboxRef.Name != wantSandboxName {
		t.Fatalf("Status.SandboxRef = %+v, want name %q", claim.Status.SandboxRef, wantSandboxName)
	}
	wantFQDN := wantSandboxName + ".agent-sandboxes.svc.cluster.local"
	if claim.Status.ServiceFQDN != wantFQDN {
		t.Errorf("Status.ServiceFQDN = %q, want %q", claim.Status.ServiceFQDN, wantFQDN)
	}

	var sandbox unstructured.Unstructured
	sandbox.SetGroupVersionKind(sandboxResourceGVK)
	if err := c.Get(ctx, client.ObjectKey{Namespace: "agent-sandboxes", Name: wantSandboxName}, &sandbox); err != nil {
		t.Fatalf("expected Sandbox resource to exist: %v", err)
	}

	owners := sandbox.GetOwnerReferences()
	if len(owners) != 0 {
		t.Errorf("owner references = %+v, want none for a cross-namespace claim", owners)
	}

	labels := sandbox.GetLabels()
	if labels["managed.ma.internal/claim"] != claim.Name {
		t.Errorf("labels = %+v, want managed.ma.internal/claim=%s", labels, claim.Name)
	}
}

func TestBrokerProvisionSetsOwnerReferenceInSameNamespace(t *testing.T) {
	s := newBrokerTestScheme(t)
	claim := newTestClaim("claim-same-ns")
	claim.Namespace = "agent-sandboxes"
	c := fake.NewClientBuilder().WithScheme(s).WithObjects(claim).
		WithStatusSubresource(&v1alpha1.SandboxClaim{}).Build()

	b := NewBroker(c, "agent-sandboxes")
	ctx := context.Background()

	if err := b.Provision(ctx, claim); err != nil {
		t.Fatalf("Provision() error = %v", err)
	}

	var sandbox unstructured.Unstructured
	sandbox.SetGroupVersionKind(sandboxResourceGVK)
	if err := c.Get(ctx, client.ObjectKey{Namespace: "agent-sandboxes", Name: "my-agent-claim-same-ns"}, &sandbox); err != nil {
		t.Fatalf("expected Sandbox resource to exist: %v", err)
	}
	owners := sandbox.GetOwnerReferences()
	if len(owners) != 1 || owners[0].Name != claim.Name || owners[0].Kind != "SandboxClaim" {
		t.Errorf("owner references = %+v, want single SandboxClaim/%s owner", owners, claim.Name)
	}
}

func TestBrokerReleaseDeletesSandboxAndMarksReleased(t *testing.T) {
	s := newBrokerTestScheme(t)
	claim := newTestClaim("claim-2")
	c := fake.NewClientBuilder().WithScheme(s).WithObjects(claim).
		WithStatusSubresource(&v1alpha1.SandboxClaim{}).Build()
	b := NewBroker(c, "agent-sandboxes")
	ctx := context.Background()

	if err := b.Provision(ctx, claim); err != nil {
		t.Fatalf("Provision() error = %v", err)
	}
	sandboxName := claim.Status.SandboxRef.Name

	if err := b.Release(ctx, claim); err != nil {
		t.Fatalf("Release() error = %v", err)
	}
	if claim.Status.Phase != v1alpha1.SandboxPhaseReleased {
		t.Errorf("Status.Phase = %v, want %v", claim.Status.Phase, v1alpha1.SandboxPhaseReleased)
	}

	var sandbox unstructured.Unstructured
	sandbox.SetGroupVersionKind(sandboxResourceGVK)
	err := c.Get(ctx, client.ObjectKey{Namespace: "agent-sandboxes", Name: sandboxName}, &sandbox)
	if !apierrors.IsNotFound(err) {
		t.Errorf("expected Sandbox resource to be deleted, Get returned err=%v", err)
	}
}

func TestBrokerReleaseWithoutSandboxRefIsNoop(t *testing.T) {
	s := newBrokerTestScheme(t)
	claim := newTestClaim("claim-3")
	c := fake.NewClientBuilder().WithScheme(s).WithObjects(claim).
		WithStatusSubresource(&v1alpha1.SandboxClaim{}).Build()
	b := NewBroker(c, "agent-sandboxes")

	if err := b.Release(context.Background(), claim); err != nil {
		t.Fatalf("Release() error = %v, want nil for a claim with no SandboxRef", err)
	}
	if claim.Status.Phase != "" {
		t.Errorf("Status.Phase = %v, want unchanged empty phase", claim.Status.Phase)
	}
}

func TestNewBrokerDefaultsNamespace(t *testing.T) {
	b := NewBroker(nil, "")
	if b.sandboxNamespace != "agent-sandboxes" {
		t.Errorf("sandboxNamespace = %q, want %q", b.sandboxNamespace, "agent-sandboxes")
	}
}

func TestBrokerReleaseToleratesAlreadyDeletedSandbox(t *testing.T) {
	s := newBrokerTestScheme(t)
	claim := newTestClaim("claim-gone")
	claim.Status = v1alpha1.SandboxClaimStatus{
		Phase:      v1alpha1.SandboxPhaseBound,
		SandboxRef: &v1alpha1.ObjectReference{Name: "my-agent-claim-gone", Namespace: "agent-sandboxes"},
	}
	c := fake.NewClientBuilder().WithScheme(s).WithObjects(claim).
		WithStatusSubresource(&v1alpha1.SandboxClaim{}).Build()
	b := NewBroker(c, "agent-sandboxes")

	if err := b.Release(context.Background(), claim); err != nil {
		t.Fatalf("Release() error = %v, want nil when the Sandbox is already gone", err)
	}
	if claim.Status.Phase != v1alpha1.SandboxPhaseReleased {
		t.Errorf("Status.Phase = %v, want %v", claim.Status.Phase, v1alpha1.SandboxPhaseReleased)
	}
}
