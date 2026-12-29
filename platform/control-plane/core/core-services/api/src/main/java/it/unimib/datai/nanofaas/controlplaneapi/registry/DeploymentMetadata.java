package it.unimib.datai.nanofaas.controlplaneapi.registry;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;

import java.math.BigDecimal;
import java.util.Map;

/**
 * @param desiredCpu the CPU limit set on the running function, or {@code null} while the declared
 *                   one applies
 * @param desiredMemoryMiB the same for the memory limit
 */
public record DeploymentMetadata(
        ExecutionMode requestedExecutionMode,
        ExecutionMode effectiveExecutionMode,
        String deploymentBackend,
        String degradationReason,
        String effectiveEndpointUrl,
        Map<String, String> deploymentObjects,
        Integer desiredReplicas,
        BigDecimal desiredCpu,
        Integer desiredMemoryMiB
) {
    public DeploymentMetadata {
        deploymentObjects = deploymentObjects == null ? Map.of() : Map.copyOf(deploymentObjects);
        if (desiredReplicas != null && desiredReplicas < 0) {
            throw new IllegalArgumentException("desiredReplicas must be non-negative");
        }
        if (desiredReplicas != null && effectiveExecutionMode != ExecutionMode.DEPLOYMENT) {
            throw new IllegalArgumentException("desiredReplicas is only valid for DEPLOYMENT mode");
        }
        if ((desiredCpu != null || desiredMemoryMiB != null) && effectiveExecutionMode != ExecutionMode.DEPLOYMENT) {
            throw new IllegalArgumentException("desired limits are only valid for DEPLOYMENT mode");
        }
    }

    public DeploymentMetadata(ExecutionMode requestedExecutionMode,
                              ExecutionMode effectiveExecutionMode,
                              String deploymentBackend,
                              String degradationReason,
                              String effectiveEndpointUrl,
                              Map<String, String> deploymentObjects,
                              Integer desiredReplicas) {
        this(requestedExecutionMode, effectiveExecutionMode, deploymentBackend, degradationReason,
                effectiveEndpointUrl, deploymentObjects, desiredReplicas, null, null);
    }

    public DeploymentMetadata(ExecutionMode requestedExecutionMode,
                              ExecutionMode effectiveExecutionMode,
                              String deploymentBackend,
                              String degradationReason) {
        this(requestedExecutionMode, effectiveExecutionMode, deploymentBackend, degradationReason, null, Map.of(), null);
    }

    public DeploymentMetadata(ExecutionMode requestedExecutionMode,
                              ExecutionMode effectiveExecutionMode,
                              String deploymentBackend,
                              String degradationReason,
                              String effectiveEndpointUrl) {
        this(requestedExecutionMode, effectiveExecutionMode, deploymentBackend, degradationReason,
                effectiveEndpointUrl, Map.of(), null);
    }

    public DeploymentMetadata(ExecutionMode requestedExecutionMode,
                              ExecutionMode effectiveExecutionMode,
                              String deploymentBackend,
                              String degradationReason,
                              String effectiveEndpointUrl,
                              Map<String, String> deploymentObjects) {
        this(requestedExecutionMode, effectiveExecutionMode, deploymentBackend, degradationReason,
                effectiveEndpointUrl, deploymentObjects, null);
    }

    public static DeploymentMetadata nonManaged(ExecutionMode mode) {
        return new DeploymentMetadata(mode, mode, null, null, null);
    }

    public static DeploymentMetadata nonManaged(ExecutionMode mode, String effectiveEndpointUrl) {
        return new DeploymentMetadata(mode, mode, null, null, effectiveEndpointUrl);
    }

    public DeploymentMetadata withDesiredReplicas(int desiredReplicas) {
        return new DeploymentMetadata(requestedExecutionMode, effectiveExecutionMode, deploymentBackend,
                degradationReason, effectiveEndpointUrl, deploymentObjects, desiredReplicas, desiredCpu,
                desiredMemoryMiB);
    }

    public DeploymentMetadata withDesiredLimits(BigDecimal desiredCpu, Integer desiredMemoryMiB) {
        return new DeploymentMetadata(requestedExecutionMode, effectiveExecutionMode, deploymentBackend,
                degradationReason, effectiveEndpointUrl, deploymentObjects, desiredReplicas, desiredCpu,
                desiredMemoryMiB);
    }
}
