package it.unimib.datai.nanofaas.controlplane.api;

import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/**
 * @param limits the limits to change, at least one; the coordinator checks them against the declared
 *               resources
 */
public record ResourcesRequest(
        @NotNull @Valid ResourceQuantity limits
) {
}
