package it.unimib.datai.nanofaas.common.model;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.exc.UnrecognizedPropertyException;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

class ResourceSpecTest {
    private final JsonMapper mapper = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    @Test
    void validationIsNotAWireProperty() {
        for (String value : new String[]{"true", "false", "null"}) {
            var failure = assertThrows(UnrecognizedPropertyException.class, () ->
                    mapper.readValue("{\"requestWithinLimit\":" + value + "}", ResourceSpec.class));
            assertEquals("requestWithinLimit", failure.getPropertyName());
        }
    }

    @Test
    void configuredQuantitiesRoundTripWithoutDerivedFields() {
        String json = "{\"requests\":{\"cpu\":0.050,\"memoryMiB\":128},\"limits\":{\"cpu\":1,\"memoryMiB\":256}}";
        ResourceSpec resources = mapper.readValue(json, ResourceSpec.class);
        assertTrue(resources.isRequestWithinLimit());
        assertEquals(json, mapper.writeValueAsString(resources));
    }

    @Test
    void aRequestEqualToTheLimitMovesWithIt() {
        assertEquals(resources("2", 128, "2", 256), resources("1", 128, "1.0", 256).withCpuLimit(cpu("2")));
    }

    @Test
    void aLowerRequestStaysWhereItWasDeclared() {
        assertEquals(resources("0.25", 128, "2", 256), resources("0.25", 128, "1", 256).withCpuLimit(cpu("2")));
    }

    @Test
    void anUndeclaredRequestStaysUndeclared() {
        var limitOnly = new ResourceSpec(null, new ResourceQuantity(cpu("1"), 256));
        assertEquals(new ResourceSpec(null, new ResourceQuantity(cpu("2"), 256)), limitOnly.withCpuLimit(cpu("2")));
        var memoryRequest = new ResourceSpec(new ResourceQuantity(null, 128), new ResourceQuantity(cpu("1"), 256));
        assertEquals(new ResourceSpec(new ResourceQuantity(null, 128), new ResourceQuantity(cpu("2"), 256)),
                memoryRequest.withCpuLimit(cpu("2")));
    }

    @Test
    void aLimitMustStayAboveADifferentRequest() {
        var declared = resources("0.25", 128, "1", 256);
        // Equal would turn the pod Guaranteed, a QoS change Kubernetes refuses on a running pod.
        for (String limit : new String[]{"0.25", "0.250", "0.1"}) {
            assertThrows(IllegalArgumentException.class, () -> declared.withCpuLimit(cpu(limit)), limit);
        }
    }

    @Test
    void aLimitThatWasNeverDeclaredCannotBeChanged() {
        assertThrows(IllegalArgumentException.class, () -> new ResourceSpec(null, null).withCpuLimit(cpu("1")));
        assertThrows(IllegalArgumentException.class,
                () -> new ResourceSpec(null, new ResourceQuantity(null, 256)).withCpuLimit(cpu("1")));
    }

    @Test
    void aLimitObeysTheDeclaredQuantityConstraints() {
        var declared = resources("1", 128, "1", 256);
        for (String limit : new String[]{"0", "-1", "0.0001", "1000000000", "1e2147483647", "1e-2147483647"}) {
            assertThrows(IllegalArgumentException.class, () -> declared.withCpuLimit(cpu(limit)), limit);
        }
        assertThrows(IllegalArgumentException.class, () -> declared.withCpuLimit(null));
        assertEquals(resources("1.5", 128, "1.5", 256), declared.withCpuLimit(cpu("1.5000")));
    }

    @Test
    void replacingTheResourcesOfASpecKeepsEverythingElse() {
        var declared = new FunctionSpec("fn", "image", java.util.List.of("run"), java.util.Map.of("A", "b"),
                resources("1", 128, "1", 256), 1000, 2, 3, 4, "http://fn", ExecutionMode.DEPLOYMENT, RuntimeMode.HTTP,
                "command", new ScalingConfig(ScalingStrategy.INTERNAL, 1, 10, null, null),
                java.util.List.of("secret"), null);
        var changed = declared.withResources(resources("2", 128, "2", 256));
        assertEquals(resources("2", 128, "2", 256), changed.resources());
        assertEquals(declared, changed.withResources(declared.resources()));
    }

    private static ResourceSpec resources(String requestCpu, int requestMiB, String limitCpu, int limitMiB) {
        return new ResourceSpec(new ResourceQuantity(cpu(requestCpu), requestMiB),
                new ResourceQuantity(cpu(limitCpu), limitMiB));
    }

    private static BigDecimal cpu(String cores) {
        return new BigDecimal(cores);
    }
}
