package it.unimib.datai.nanofaas.controlplane.api;

import java.math.BigDecimal;

public record CpuResponse(
        String function,
        BigDecimal limit
) {
}
