package it.unimib.datai.nanofaas.controlplane.api;

import it.unimib.datai.nanofaas.common.model.ResourceQuantity;

public record ResourcesResponse(
        String function,
        ResourceQuantity limits
) {
}
