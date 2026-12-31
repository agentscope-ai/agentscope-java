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
	"time"

	corev1 "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/runtime"
	"k8s.io/client-go/tools/record"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/controller-runtime/pkg/controller/controllerutil"
	"sigs.k8s.io/controller-runtime/pkg/log"

	"github.com/agentscope-ai/agentscope-java/agentscope-examples/managed-agents/control-plane/v2/api/v1alpha1"
	"github.com/agentscope-ai/agentscope-java/agentscope-examples/managed-agents/control-plane/v2/internal/metrics"
	"github.com/agentscope-ai/agentscope-java/agentscope-examples/managed-agents/control-plane/v2/internal/sandbox"
)

// sandboxClaimFinalizer guards Broker.Release so the backing agent-sandbox
// Sandbox resource (and the Bound->Released transition) is always attempted
// before a SandboxClaim is removed from etcd, mirroring agentFinalizer's
// cleanup-before-delete contract in agent_controller.go.
const sandboxClaimFinalizer = "managed.ma.internal/sandbox-broker-finalizer"

// idlePollInterval bounds how often a Bound claim with an IdleTimeout is
// re-reconciled purely to evaluate expiry, since CheckIdleTimeout has no
// external trigger (no activity-tracking webhook exists yet).
const idlePollInterval = 30 * time.Second

// SandboxBrokerReconciler translates SandboxClaim to agent-sandbox Sandbox CRDs.
type SandboxBrokerReconciler struct {
	client.Client
	Scheme   *runtime.Scheme
	Recorder record.EventRecorder

	// Broker provisions/releases the backing agent-sandbox.sigs.k8s.io
	// Sandbox resource. Required for the reconciler to do anything beyond
	// validating the claim; nil disables provisioning (fail closed).
	Broker *sandbox.Broker
	// Lifecycle evaluates idle-timeout expiry for Bound claims. Optional;
	// when nil, idle-timeout based release is skipped and claims remain
	// Bound until explicitly deleted.
	Lifecycle *sandbox.LifecycleManager
}

// +kubebuilder:rbac:groups=managed.ma.internal,resources=sandboxclaims,verbs=get;list;watch;create;update;patch;delete
// +kubebuilder:rbac:groups=managed.ma.internal,resources=sandboxclaims/status,verbs=get;update;patch
// +kubebuilder:rbac:groups=managed.ma.internal,resources=sandboxclaims/finalizers,verbs=update
// +kubebuilder:rbac:groups=agent-sandbox.sigs.k8s.io,resources=sandboxes,verbs=get;list;watch;create;update;patch;delete

func (r *SandboxBrokerReconciler) Reconcile(ctx context.Context, req ctrl.Request) (ctrl.Result, error) {
	logger := log.FromContext(ctx)

	var claim v1alpha1.SandboxClaim
	if err := r.Get(ctx, req.NamespacedName, &claim); err != nil {
		if errors.IsNotFound(err) {
			return ctrl.Result{}, nil
		}
		metrics.RecordReconcileError("sandboxbroker", "fetch_failed")
		return ctrl.Result{}, err
	}

	// Deletion path: release the backing sandbox before letting the claim go.
	if !claim.DeletionTimestamp.IsZero() {
		if controllerutil.ContainsFinalizer(&claim, sandboxClaimFinalizer) {
			if r.Broker != nil {
				if err := r.Broker.Release(ctx, &claim); err != nil {
					logger.Error(err, "failed to release sandbox on claim deletion", "claim", claim.Name)
					metrics.RecordReconcileError("sandboxbroker", "release_on_delete_failed")
					return ctrl.Result{}, err
				}
			}
			controllerutil.RemoveFinalizer(&claim, sandboxClaimFinalizer)
			if err := r.Update(ctx, &claim); err != nil {
				metrics.RecordReconcileError("sandboxbroker", "finalizer_remove_failed")
				return ctrl.Result{}, err
			}
		}
		return ctrl.Result{}, nil
	}

	logger.Info("reconciling SandboxClaim", "name", claim.Name, "phase", claim.Status.Phase)

	// Validate agent ref before doing anything else, including before adding
	// the finalizer -- an invalid claim never provisions a sandbox, so there
	// is nothing for the finalizer to guard.
	if claim.Spec.AgentRef.Name == "" {
		cond := v1alpha1.Condition{
			Type:               v1alpha1.ConditionAccepted,
			Status:             metav1.ConditionFalse,
			LastTransitionTime: metav1.Now(),
			Reason:             "InvalidAgentRef",
			Message:            "agentRef.name is required",
		}
		setConditionInList(&claim.Status.Conditions, cond)
		return ctrl.Result{}, r.Status().Update(ctx, &claim)
	}

	// Ensure the finalizer is present before provisioning so a crash between
	// Provision() and this Update can never leave an unreleasable sandbox.
	if !controllerutil.ContainsFinalizer(&claim, sandboxClaimFinalizer) {
		controllerutil.AddFinalizer(&claim, sandboxClaimFinalizer)
		if err := r.Update(ctx, &claim); err != nil {
			metrics.RecordReconcileError("sandboxbroker", "finalizer_add_failed")
			return ctrl.Result{}, err
		}
		return ctrl.Result{}, nil
	}

	switch claim.Status.Phase {
	case v1alpha1.SandboxPhaseBound:
		return r.handleBound(ctx, &claim)
	case v1alpha1.SandboxPhaseReleased:
		return ctrl.Result{}, nil
	default:
		return r.handlePending(ctx, &claim)
	}
}

// handlePending accepts the claim and provisions the backing sandbox via the
// Broker. On success the claim transitions straight to Bound (Broker.Provision
// sets phase + status itself); on failure it stays Pending and the
// controller-runtime work-queue retries with exponential backoff.
func (r *SandboxBrokerReconciler) handlePending(ctx context.Context, claim *v1alpha1.SandboxClaim) (ctrl.Result, error) {
	logger := log.FromContext(ctx)

	acceptedCond := v1alpha1.Condition{
		Type:               v1alpha1.ConditionAccepted,
		Status:             metav1.ConditionTrue,
		LastTransitionTime: metav1.Now(),
		Reason:             "ClaimAccepted",
		Message:            "SandboxClaim accepted, provisioning sandbox",
	}
	setConditionInList(&claim.Status.Conditions, acceptedCond)
	if claim.Status.Phase == "" {
		claim.Status.Phase = v1alpha1.SandboxPhasePending
	}

	if r.Broker == nil {
		provisionedCond := v1alpha1.Condition{
			Type:               v1alpha1.ConditionProvisioned,
			Status:             metav1.ConditionFalse,
			LastTransitionTime: metav1.Now(),
			Reason:             "BrokerUnavailable",
			Message:            "Sandbox broker is not configured on this controller instance.",
		}
		setConditionInList(&claim.Status.Conditions, provisionedCond)
		return ctrl.Result{}, r.Status().Update(ctx, claim)
	}

	if err := r.Broker.Provision(ctx, claim); err != nil {
		logger.Error(err, "failed to provision sandbox", "claim", claim.Name)
		metrics.RecordReconcileError("sandboxbroker", "provision_failed")
		provisionedCond := v1alpha1.Condition{
			Type:               v1alpha1.ConditionProvisioned,
			Status:             metav1.ConditionFalse,
			LastTransitionTime: metav1.Now(),
			Reason:             "ProvisionFailed",
			Message:            err.Error(),
		}
		setConditionInList(&claim.Status.Conditions, provisionedCond)
		if statusErr := r.Status().Update(ctx, claim); statusErr != nil {
			logger.Error(statusErr, "failed to record provision failure status", "claim", claim.Name)
		}
		return ctrl.Result{}, err
	}

	// Broker.Provision already persisted Status.Phase/SandboxRef/ServiceFQDN
	// (and, transitively, the Accepted condition set above) via its own
	// Status().Update call against this same claim pointer. Layer the
	// Provisioned=True condition on top and persist once more.
	provisionedCond := v1alpha1.Condition{
		Type:               v1alpha1.ConditionProvisioned,
		Status:             metav1.ConditionTrue,
		LastTransitionTime: metav1.Now(),
		Reason:             "SandboxReady",
		Message:            "Sandbox resource created and claim bound.",
	}
	setConditionInList(&claim.Status.Conditions, provisionedCond)
	if err := r.Status().Update(ctx, claim); err != nil {
		return ctrl.Result{}, err
	}

	r.Recorder.Eventf(claim, corev1.EventTypeNormal, "SandboxProvisioned",
		"sandbox %s bound for claim %s", claim.Status.SandboxRef.Name, claim.Name)

	return r.requeueForIdleCheck(claim), nil
}

// handleBound checks whether a Bound claim has exceeded its IdleTimeout and
// releases it if so; otherwise it requeues just often enough to notice
// expiry, since no external activity signal drives reconciliation here yet.
func (r *SandboxBrokerReconciler) handleBound(ctx context.Context, claim *v1alpha1.SandboxClaim) (ctrl.Result, error) {
	logger := log.FromContext(ctx)

	if r.Lifecycle != nil && r.Lifecycle.CheckIdleTimeout(ctx, claim) {
		logger.Info("releasing sandbox after idle timeout", "claim", claim.Name)
		if r.Broker == nil {
			return ctrl.Result{}, nil
		}
		if err := r.Broker.Release(ctx, claim); err != nil {
			metrics.RecordReconcileError("sandboxbroker", "idle_release_failed")
			return ctrl.Result{}, err
		}
		r.Recorder.Eventf(claim, corev1.EventTypeNormal, "SandboxIdleReleased",
			"sandbox for claim %s released after idle timeout", claim.Name)
		return ctrl.Result{}, nil
	}

	return r.requeueForIdleCheck(claim), nil
}

// requeueForIdleCheck schedules another reconcile so idle-timeout expiry on a
// Bound claim is eventually observed even without a watch event.
func (r *SandboxBrokerReconciler) requeueForIdleCheck(claim *v1alpha1.SandboxClaim) ctrl.Result {
	if claim.Spec.SandboxTemplate.Lifecycle == nil || claim.Spec.SandboxTemplate.Lifecycle.IdleTimeout == "" {
		return ctrl.Result{}
	}
	return ctrl.Result{RequeueAfter: idlePollInterval}
}

func (r *SandboxBrokerReconciler) SetupWithManager(mgr ctrl.Manager) error {
	return ctrl.NewControllerManagedBy(mgr).
		For(&v1alpha1.SandboxClaim{}).
		Complete(r)
}
