package it.unimib.datai.nanofaas.deploymentproviderapi;

import java.util.List;

/**
 * What the replicas of a function use.
 *
 * @param status   {@code AVAILABLE} when every replica was read, even if there is none
 * @param reason   why something is missing, for a person to read; null when nothing is
 * @param replicas the ones that were read
 */
public record FunctionUsage(Status status, String reason, List<ReplicaUsage> replicas) {
    public enum Status { AVAILABLE, PARTIAL, UNAVAILABLE }

    public FunctionUsage {
        replicas = List.copyOf(replicas);
        if ((status == Status.AVAILABLE) != (reason == null)) {
            throw new IllegalArgumentException("a usage has a reason when something is missing, and only then");
        }
        if (status == Status.UNAVAILABLE && !replicas.isEmpty()) {
            throw new IllegalArgumentException("an unavailable usage has no replicas");
        }
    }

    public static FunctionUsage unavailable(String reason) {
        return new FunctionUsage(Status.UNAVAILABLE, reason, List.of());
    }
}
