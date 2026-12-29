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
     * These resources with other limits, for a function that already runs; a null one stays as it is.
     * A request equal to its limit moves with it; a different one stays, and the limit must remain
     * above it. Together they keep the QoS class Kubernetes gave the pod, which it refuses to change
     * on a running one.
     *
     * @throws IllegalArgumentException when both are null, or one is not declared or not valid
     */
    public ResourceSpec withLimits(ResourceQuantity changed) {
        if (changed == null || (changed.cpu() == null && changed.memoryMiB() == null)) {
            throw new IllegalArgumentException("at least one of limits.cpu and limits.memoryMiB is required");
        }
        ResourceQuantity request = requests == null ? new ResourceQuantity(null, null) : requests;
        ResourceQuantity limit = limits == null ? new ResourceQuantity(null, null) : limits;
        if (changed.cpu() != null) {
            BigDecimal cpu = validCpu(changed.cpu());
            request = new ResourceQuantity(movedRequest("cpu", request.cpu(), limit.cpu(), cpu), request.memoryMiB());
            limit = new ResourceQuantity(cpu, limit.memoryMiB());
        }
        if (changed.memoryMiB() != null) {
            Integer memory = changed.memoryMiB();
            if (memory <= 0) {
                throw new IllegalArgumentException("memory limit must be positive");
            }
            request = new ResourceQuantity(request.cpu(),
                    movedRequest("memoryMiB", request.memoryMiB(), limit.memoryMiB(), memory));
            limit = new ResourceQuantity(limit.cpu(), memory);
        }
        return new ResourceSpec(requests == null ? null : request, limit);
    }

    private static BigDecimal validCpu(BigDecimal cpu) {
        if (cpu.signum() <= 0) {
            throw new IllegalArgumentException("CPU limit must be positive");
        }
        BigDecimal limit = cpu.stripTrailingZeros();
        // The same digits ResourceQuantity accepts at registration. In long: 1e2147483647 is a short
        // JSON number whose digit count overflows an int.
        if (limit.scale() > 3 || (long) limit.precision() - limit.scale() > 9) {
            throw new IllegalArgumentException("CPU limit accepts at most 9 integer and 3 decimal digits");
        }
        return limit.setScale(Math.max(0, limit.scale()));
    }

    private static <T extends Comparable<T>> T movedRequest(String resource, T request, T declaredLimit, T limit) {
        if (declaredLimit == null) {
            throw new IllegalArgumentException("resources.limits." + resource + " must be declared to change it");
        }
        if (request == null) {
            return null;
        }
        if (request.compareTo(declaredLimit) == 0) {
            return limit;
        }
        if (request.compareTo(limit) >= 0) {
            throw new IllegalArgumentException("limits." + resource + " must be greater than the declared request "
                    + request);
        }
        return request;
    }

    private static <T extends Comparable<T>> boolean notGreater(T request, T limit) {
        return request == null || limit == null || request.compareTo(limit) <= 0;
    }
}
