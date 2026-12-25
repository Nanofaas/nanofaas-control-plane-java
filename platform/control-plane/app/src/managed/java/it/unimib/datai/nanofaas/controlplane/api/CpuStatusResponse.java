package it.unimib.datai.nanofaas.controlplane.api;

import java.math.BigDecimal;

public record CpuStatusResponse(
        String function,
        BigDecimal limit,
        int replicas,
        int appliedReplicas
) {
}
