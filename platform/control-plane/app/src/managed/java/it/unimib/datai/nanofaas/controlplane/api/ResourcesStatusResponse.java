package it.unimib.datai.nanofaas.controlplane.api;

import it.unimib.datai.nanofaas.common.model.ResourceQuantity;

public record ResourcesStatusResponse(
        String function,
        ResourceQuantity limits,
        int replicas,
        int appliedReplicas
) {
}
