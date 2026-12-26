package it.unimib.datai.nanofaas.deploymentproviderapi;

import java.math.BigDecimal;

/**
 * How far a function's CPU limit has got: a backend may accept a change and apply it later, or not
 * at all while a node has no room.
 *
 * @param limit the limit, in cores, the backend is steering the replicas to
 * @param replicas the replicas the backend holds now
 * @param appliedReplicas how many of them already run with {@code limit}
 */
public record CpuStatus(BigDecimal limit, int replicas, int appliedReplicas) {
    public CpuStatus {
        if (replicas < 0 || appliedReplicas < 0 || appliedReplicas > replicas) {
            throw new IllegalArgumentException("applied replicas must be between zero and the replica count");
        }
    }
}
