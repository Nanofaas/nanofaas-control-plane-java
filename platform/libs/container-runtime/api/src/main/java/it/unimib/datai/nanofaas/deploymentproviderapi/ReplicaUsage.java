package it.unimib.datai.nanofaas.deploymentproviderapi;

import java.time.Instant;

/**
 * What one replica has used.
 *
 * @param replicaId   changes when the replica is replaced, not when it restarts
 * @param at          when the backend measured it
 * @param cpuSeconds  since the replica started: it goes back to zero at a restart
 * @param memoryBytes in use, without the file cache the kernel can drop at once
 */
public record ReplicaUsage(String replicaId, Instant at, double cpuSeconds, long memoryBytes) {
    public ReplicaUsage {
        if (replicaId == null || at == null || !(cpuSeconds >= 0) || memoryBytes < 0) {
            throw new IllegalArgumentException("a usage needs a replica, a moment and amounts that are not negative");
        }
    }
}
