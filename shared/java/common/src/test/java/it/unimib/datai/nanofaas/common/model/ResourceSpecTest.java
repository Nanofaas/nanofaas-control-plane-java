package it.unimib.datai.nanofaas.common.model;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.exc.UnrecognizedPropertyException;
import tools.jackson.databind.json.JsonMapper;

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
}
