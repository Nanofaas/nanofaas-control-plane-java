package it.unimib.datai.nanofaas.controlplane.api;

import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;

/** @param limit the CPU limit in cores; the coordinator checks its value against the declared resources */
public record CpuRequest(
        @NotNull BigDecimal limit
) {
}
