package it.unimib.datai.nanofaas.deploymentproviderapi;

import it.unimib.datai.nanofaas.common.model.ResourceQuantity;

/**
 * How far a function's limits have got: a backend may accept a change and apply it later, or not at
 * all while a node has no room or a replica holds more memory than the new limit.
 *
 * @param limits the limits the backend is steering the replicas to; one the function does not
 *               declare is null
 * @param replicas the replicas the backend holds now
 * @param appliedReplicas how many of them already run with all of {@code limits}
 */
public record ResourceStatus(ResourceQuantity limits, int replicas, int appliedReplicas) {
    public ResourceStatus {
        if (replicas < 0 || appliedReplicas < 0 || appliedReplicas > replicas) {
            throw new IllegalArgumentException("applied replicas must be between zero and the replica count");
        }
    }
}
