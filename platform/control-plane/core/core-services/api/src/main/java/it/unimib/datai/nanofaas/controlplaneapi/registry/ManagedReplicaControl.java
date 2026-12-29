package it.unimib.datai.nanofaas.controlplaneapi.registry;

import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.executionruntimeapi.FunctionGeneration;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.ManagedDeploymentTarget;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.ReplicaObservation;
import it.unimib.datai.nanofaas.deploymentproviderapi.ResourceStatus;

/**
 * What a scaling control loop may do to a managed deployment's replicas.
 *
 * <p>It lives beside the catalog rather than beside the deployment DTOs because it names a
 * {@link RegisteredFunction}: the registry already depends on the deployment package, and putting
 * the port the other way round would close a package cycle.</p>
 *
 * <p>Reading is separated from acting on purpose. {@link #observeReplicaStatus} never blocks on
 * the provider and never reports a missing reading as zero replicas (invariant I9); the caller
 * narrows the observation before trusting a number. Mutation is generation-fenced, so a decision
 * computed for one registration cannot be applied to the function that replaced it.</p>
 */
public interface ManagedReplicaControl {

    default java.util.Optional<ReplicaControlLease> acquireReplicaLease(FunctionGeneration generation,String owner,java.time.Duration ttl) { return java.util.Optional.empty(); }
    default java.util.Optional<ReplicaControlLease> renewReplicaLease(ReplicaControlLease lease,java.time.Duration ttl) { return java.util.Optional.empty(); }
    /** Drains the retained owner's pool and replaces its lease without reopening dispatch before readiness. */
    default java.util.Optional<ReplicaControlLease> recoverReplicaLease(ReplicaControlLease lease,ManagedDeploymentTarget target,java.time.Duration ttl) { return java.util.Optional.empty(); }
    default boolean setReplicas(ReplicaControlLease lease,ManagedDeploymentTarget target,int replicas) { return false; }
    /** Excludes new dispatch while draining; incomplete drain retains ownership and suspension for retry. */
    default boolean drainAndReleaseReplicaLease(ReplicaControlLease lease,ManagedDeploymentTarget target) { return false; }
    /** Sets the node-wide admission cap from physically ready replicas, under the same generation fence. */
    default boolean setReadyConcurrency(ReplicaControlLease lease,int readyReplicas) { return false; }
    default boolean ownsReplicaLease(ReplicaControlLease lease) { return false; }
    default boolean supportsPhysicalReplicaControl(ManagedDeploymentTarget target) { return false; }

    default boolean supportsEpochReplicaControl(ManagedDeploymentTarget target) { return false; }
    default java.util.Optional<ReplicaQuiesceToken> pauseReplicaAdmission(ReplicaControlLease lease, ManagedDeploymentTarget target) { return java.util.Optional.empty(); }
    default boolean resumeRetainedReplicas(ReplicaControlLease lease, ManagedDeploymentTarget target, ReplicaQuiesceToken token, String admissionEpoch) { return false; }

    /** The latest observation for {@code target}: fresh, stale, or explicitly unavailable. */
    ReplicaObservation observeReplicaStatus(ManagedDeploymentTarget target);

    /**
     * Applies a replica target only while {@code expectedGeneration} is still the active one.
     *
     * @return {@code false} when the generation is gone (removed, or re-registered since the
     *         decision was computed), {@code true} once the change has been applied
     */
    boolean setReplicas(FunctionGeneration expectedGeneration, ManagedDeploymentTarget target, int replicas);

    /**
     * Saves new CPU and memory limits and applies them to the running replicas without restarting
     * them, only while {@code expectedGeneration} is still the active one. A null limit stays as it
     * is in force. The declared spec is left as it is, so a control loop can always read back the
     * values it started from.
     *
     * <p>A failure of the backend leaves the limits saved; repeating the call applies them again.</p>
     *
     * @return {@code false} when the generation is gone, {@code true} once the backend accepted the
     *         limits, which it may apply later: see {@link #getResourceStatus}
     * @throws IllegalArgumentException when both limits are null, or one is not declared or invalid
     * @throws UnsupportedOperationException when the backend cannot change a running replica
     */
    default boolean setResources(FunctionGeneration expectedGeneration, ManagedDeploymentTarget target,
                                 ResourceQuantity limits) {
        throw new UnsupportedOperationException("resource control is not available");
    }

    /** The limits the replicas run with. It reads the backend, so it may block. */
    default ResourceStatus getResourceStatus(ManagedDeploymentTarget target) {
        throw new UnsupportedOperationException("resource control is not available");
    }

    /**
     * The generation of {@code observed}, or {@code null} when the catalog entry is no longer that
     * exact object — which is how a control loop learns that its snapshot is stale before acting.
     */
    FunctionGeneration generationOf(RegisteredFunction observed);
}
