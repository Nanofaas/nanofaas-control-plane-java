package it.unimib.datai.nanofaas.common.model;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;

import java.math.BigDecimal;

// Keep the Bean Validation predicate out of the JSON schema in both directions.
@JsonAutoDetect(isGetterVisibility = JsonAutoDetect.Visibility.NONE)
public record ResourceSpec(
        @Valid ResourceQuantity requests,
        @Valid ResourceQuantity limits
) {
    @AssertTrue(message = "resource request must not exceed limit")
    public boolean isRequestWithinLimit() {
        if (requests == null || limits == null) {
            return true;
        }
        return notGreater(requests.cpu(), limits.cpu())
                && notGreater(requests.memoryMiB(), limits.memoryMiB());
    }

    /**
     * These resources with another CPU limit, for a function that already runs. A request equal to
     * the limit moves with it; a different one stays, and the limit must remain above it. Together
     * they keep the QoS class Kubernetes gave the pod, which it refuses to change on a running one.
     *
     * @throws IllegalArgumentException when no CPU limit is declared or the new one is not valid
     */
    public ResourceSpec withCpuLimit(BigDecimal cpuLimit) {
        if (limits == null || limits.cpu() == null) {
            throw new IllegalArgumentException("resources.limits.cpu must be declared to change the CPU limit");
        }
        if (cpuLimit == null || cpuLimit.signum() <= 0) {
            throw new IllegalArgumentException("CPU limit must be positive");
        }
        BigDecimal limit = cpuLimit.stripTrailingZeros();
        // The same digits ResourceQuantity accepts at registration. In long: 1e2147483647 is a short
        // JSON number whose digit count overflows an int.
        if (limit.scale() > 3 || (long) limit.precision() - limit.scale() > 9) {
            throw new IllegalArgumentException("CPU limit accepts at most 9 integer and 3 decimal digits");
        }
        limit = limit.setScale(Math.max(0, limit.scale()));
        ResourceQuantity newRequests = requests;
        if (requests != null && requests.cpu() != null) {
            if (requests.cpu().compareTo(limits.cpu()) == 0) {
                newRequests = new ResourceQuantity(limit, requests.memoryMiB());
            } else if (requests.cpu().compareTo(limit) >= 0) {
                throw new IllegalArgumentException("CPU limit must be greater than the declared CPU request "
                        + requests.cpu().toPlainString());
            }
        }
        return new ResourceSpec(newRequests, new ResourceQuantity(limit, limits.memoryMiB()));
    }

    private static <T extends Comparable<T>> boolean notGreater(T request, T limit) {
        return request == null || limit == null || request.compareTo(limit) <= 0;
    }
}
