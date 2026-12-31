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

package controller

import (
	"context"
	"testing"
	"time"

	apierrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/apis/meta/v1/unstructured"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/apimachinery/pkg/runtime/schema"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/client-go/tools/record"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/client/fake"
	"sigs.k8s.io/controller-runtime/pkg/controller/controllerutil"

	"github.com/agentscope-ai/agentscope-java/agentscope-examples/managed-agents/control-plane/v2/api/v1alpha1"
	"github.com/agentscope-ai/agentscope-java/agentscope-examples/managed-agents/control-plane/v2/internal/sandbox"
)

var brokerTestSandboxGVK = schema.GroupVersionKind{
	Group:   "agent-sandbox.sigs.k8s.io",
	Version: "v1alpha1",
	Kind:    "Sandbox",
}

func newSandboxBrokerTestScheme(t *testing.T) *runtime.Scheme {
	t.Helper()
	s := runtime.NewScheme()
	if err := v1alpha1.AddToScheme(s); err != nil {
		t.Fatalf("add v1alpha1 to scheme: %v", err)
	}
	s.AddKnownTypeWithName(brokerTestSandboxGVK, &unstructured.Unstructured{})
	listGVK := brokerTestSandboxGVK.GroupVersion().WithKind(brokerTestSandboxGVK.Kind + "List")
	s.AddKnownTypeWithName(listGVK, &unstructured.UnstructuredList{})
	return s
}

func newReconcilerTestClaim(name string) *v1alpha1.SandboxClaim {
	return &v1alpha1.SandboxClaim{
		ObjectMeta: metav1.ObjectMeta{Name: name, Namespace: "default", UID: types.UID("uid-" + name)},
		Spec: v1alpha1.SandboxClaimSpec{
			AgentRef:   v1alpha1.ObjectReference{Name: "my-agent"},
			SessionRef: v1alpha1.ObjectReference{Name: "sess-1"},
			SandboxTemplate: v1alpha1.SandboxTemplateSpec{
				PodTemplate: &v1alpha1.PodTemplateSpec{
					Containers: []v1alpha1.ContainerSpec{{Name: "sandbox", Image: "example/sandbox:latest"}},
				},
				Lifecycle: &v1alpha1.SandboxLifecycle{IdleTimeout: "1h"},
			},
		},
	}
}

func newReconciler(t *testing.T, objs ...client.Object) *SandboxBrokerReconciler {
	t.Helper()
	s := newSandboxBrokerTestScheme(t)
	builder := fake.NewClientBuilder().WithScheme(s)
	if len(objs) > 0 {
		builder = builder.WithObjects(objs...)
	}
	c := builder.WithStatusSubresource(&v1alpha1.SandboxClaim{}).Build()
	broker := sandbox.NewBroker(c, "agent-sandboxes")
	return &SandboxBrokerReconciler{
		Client:    c,
		Scheme:    s,
		Recorder:  record.NewFakeRecorder(20),
		Broker:    broker,
		Lifecycle: sandbox.NewLifecycleManager(c, broker),
	}
}

func TestSandboxBrokerReconcile_InvalidAgentRef(t *testing.T) {
	claim := newReconcilerTestClaim("invalid")
	claim.Spec.AgentRef.Name = ""
	r := newReconciler(t, claim)

	req := ctrl.Request{NamespacedName: types.NamespacedName{Namespace: "default", Name: "invalid"}}
	if _, err := r.Reconcile(context.Background(), req); err != nil {
		t.Fatalf("Reconcile() error = %v", err)
	}

	var got v1alpha1.SandboxClaim
	if err := r.Get(context.Background(), req.NamespacedName, &got); err != nil {
		t.Fatalf("get claim: %v", err)
	}
	if got.Status.Phase != "" {
		t.Errorf("Status.Phase = %v, want unchanged empty phase", got.Status.Phase)
	}
	if controllerutil.ContainsFinalizer(&got, sandboxClaimFinalizer) {
		t.Errorf("finalizer should not be added for an invalid claim")
	}
	found := false
	for _, c := range got.Status.Conditions {
		if c.Type == v1alpha1.ConditionAccepted && c.Status == metav1.ConditionFalse {
			found = true
		}
	}
	if !found {
		t.Errorf("Conditions = %+v, want Accepted=False", got.Status.Conditions)
	}
}

func TestSandboxBrokerReconcile_FirstPassAddsFinalizerOnly(t *testing.T) {
	claim := newReconcilerTestClaim("first-pass")
	r := newReconciler(t, claim)

	req := ctrl.Request{NamespacedName: types.NamespacedName{Namespace: "default", Name: "first-pass"}}
	if _, err := r.Reconcile(context.Background(), req); err != nil {
		t.Fatalf("Reconcile() error = %v", err)
	}

	var got v1alpha1.SandboxClaim
	if err := r.Get(context.Background(), req.NamespacedName, &got); err != nil {
		t.Fatalf("get claim: %v", err)
	}
	if !controllerutil.ContainsFinalizer(&got, sandboxClaimFinalizer) {
		t.Errorf("finalizer not added after first reconcile")
	}
	if got.Status.Phase == v1alpha1.SandboxPhaseBound {
		t.Errorf("Status.Phase = %v, provisioning should not happen in the same pass as the finalizer add", got.Status.Phase)
	}
}

func TestSandboxBrokerReconcile_ProvisionsAndBindsOnSecondPass(t *testing.T) {
	claim := newReconcilerTestClaim("second-pass")
	r := newReconciler(t, claim)
	ctx := context.Background()
	req := ctrl.Request{NamespacedName: types.NamespacedName{Namespace: "default", Name: "second-pass"}}

	if _, err := r.Reconcile(ctx, req); err != nil { // adds finalizer
		t.Fatalf("first Reconcile() error = %v", err)
	}
	result, err := r.Reconcile(ctx, req) // provisions
	if err != nil {
		t.Fatalf("second Reconcile() error = %v", err)
	}
	if result.RequeueAfter <= 0 {
		t.Errorf("RequeueAfter = %v, want a positive idle-check requeue since IdleTimeout is set", result.RequeueAfter)
	}

	var got v1alpha1.SandboxClaim
	if err := r.Get(ctx, req.NamespacedName, &got); err != nil {
		t.Fatalf("get claim: %v", err)
	}
	if got.Status.Phase != v1alpha1.SandboxPhaseBound {
		t.Fatalf("Status.Phase = %v, want %v", got.Status.Phase, v1alpha1.SandboxPhaseBound)
	}
	if got.Status.SandboxRef == nil {
		t.Fatalf("Status.SandboxRef is nil, want a bound sandbox reference")
	}

	var provisioned bool
	for _, c := range got.Status.Conditions {
		if c.Type == v1alpha1.ConditionProvisioned && c.Status == metav1.ConditionTrue {
			provisioned = true
		}
	}
	if !provisioned {
		t.Errorf("Conditions = %+v, want Provisioned=True", got.Status.Conditions)
	}
}

func TestSandboxBrokerReconcile_BoundIdleClaimGetsReleased(t *testing.T) {
	claim := newReconcilerTestClaim("idle")
	controllerutil.AddFinalizer(claim, sandboxClaimFinalizer)
	claim.CreationTimestamp = metav1.NewTime(time.Now().Add(-2 * time.Hour))
	claim.Status = v1alpha1.SandboxClaimStatus{
		Phase:      v1alpha1.SandboxPhaseBound,
		SandboxRef: &v1alpha1.ObjectReference{Name: "my-agent-idle", Namespace: "agent-sandboxes"},
	}
	r := newReconciler(t, claim)
	ctx := context.Background()
	req := ctrl.Request{NamespacedName: types.NamespacedName{Namespace: "default", Name: "idle"}}

	if _, err := r.Reconcile(ctx, req); err != nil {
		t.Fatalf("Reconcile() error = %v", err)
	}

	var got v1alpha1.SandboxClaim
	if err := r.Get(ctx, req.NamespacedName, &got); err != nil {
		t.Fatalf("get claim: %v", err)
	}
	if got.Status.Phase != v1alpha1.SandboxPhaseReleased {
		t.Errorf("Status.Phase = %v, want %v after idle timeout", got.Status.Phase, v1alpha1.SandboxPhaseReleased)
	}
}

func TestSandboxBrokerReconcile_BoundFreshClaimRequeuesWithoutReleasing(t *testing.T) {
	claim := newReconcilerTestClaim("fresh")
	controllerutil.AddFinalizer(claim, sandboxClaimFinalizer)
	claim.CreationTimestamp = metav1.NewTime(time.Now())
	claim.Status = v1alpha1.SandboxClaimStatus{
		Phase:      v1alpha1.SandboxPhaseBound,
		SandboxRef: &v1alpha1.ObjectReference{Name: "my-agent-fresh", Namespace: "agent-sandboxes"},
	}
	r := newReconciler(t, claim)
	ctx := context.Background()
	req := ctrl.Request{NamespacedName: types.NamespacedName{Namespace: "default", Name: "fresh"}}

	result, err := r.Reconcile(ctx, req)
	if err != nil {
		t.Fatalf("Reconcile() error = %v", err)
	}
	if result.RequeueAfter <= 0 {
		t.Errorf("RequeueAfter = %v, want positive requeue to re-check idle timeout later", result.RequeueAfter)
	}

	var got v1alpha1.SandboxClaim
	if err := r.Get(ctx, req.NamespacedName, &got); err != nil {
		t.Fatalf("get claim: %v", err)
	}
	if got.Status.Phase != v1alpha1.SandboxPhaseBound {
		t.Errorf("Status.Phase = %v, want still %v", got.Status.Phase, v1alpha1.SandboxPhaseBound)
	}
}

func TestSandboxBrokerReconcile_DeletionReleasesAndRemovesFinalizer(t *testing.T) {
	claim := newReconcilerTestClaim("deleting")
	controllerutil.AddFinalizer(claim, sandboxClaimFinalizer)
	now := metav1.Now()
	claim.DeletionTimestamp = &now
	claim.Status = v1alpha1.SandboxClaimStatus{
		Phase:      v1alpha1.SandboxPhaseBound,
		SandboxRef: &v1alpha1.ObjectReference{Name: "my-agent-deleting", Namespace: "agent-sandboxes"},
	}
	r := newReconciler(t, claim)
	ctx := context.Background()
	req := ctrl.Request{NamespacedName: types.NamespacedName{Namespace: "default", Name: "deleting"}}

	if _, err := r.Reconcile(ctx, req); err != nil {
		t.Fatalf("Reconcile() error = %v", err)
	}

	var got v1alpha1.SandboxClaim
	err := r.Get(ctx, req.NamespacedName, &got)
	switch {
	case err == nil:
		if controllerutil.ContainsFinalizer(&got, sandboxClaimFinalizer) {
			t.Errorf("finalizer still present after cleanup reconcile")
		}
		if got.Status.Phase != v1alpha1.SandboxPhaseReleased {
			t.Errorf("Status.Phase = %v, want %v", got.Status.Phase, v1alpha1.SandboxPhaseReleased)
		}
	case apierrors.IsNotFound(err):
		// The fake client garbage-collected the object once the finalizer
		// list emptied out, matching real apiserver behavior.
	default:
		t.Fatalf("unexpected error fetching claim: %v", err)
	}
}
