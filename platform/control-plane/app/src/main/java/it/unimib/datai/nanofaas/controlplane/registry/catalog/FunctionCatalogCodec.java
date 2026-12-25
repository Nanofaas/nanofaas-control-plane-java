package it.unimib.datai.nanofaas.controlplane.registry.catalog;

import com.fasterxml.jackson.annotation.JsonInclude;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import jakarta.validation.Validator;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;

/** JSON format of the durable function catalog. The caller owns persistence. */
public final class FunctionCatalogCodec {
    private static final int SCHEMA = 1;

    private final ObjectMapper objectMapper;
    private final Validator validator;

    public FunctionCatalogCodec(ObjectMapper objectMapper, Validator validator) {
        // A null CPU is left out: DeploymentMetadata.desiredCpu is newer than the schema, and a control
        // plane from before it refuses the unknown field even when it is null. By type and not by
        // annotation because the contract library that owns the record has no Jackson.
        this.objectMapper = objectMapper.rebuild()
                .withConfigOverride(BigDecimal.class, override -> override.setInclude(
                        JsonInclude.Value.construct(JsonInclude.Include.NON_NULL, JsonInclude.Include.NON_NULL)))
                .build();
        this.validator = validator;
    }

    public List<RegisteredFunction> decode(byte[] bytes) {
        FunctionCatalogSnapshot snapshot = objectMapper.readValue(bytes, FunctionCatalogSnapshot.class);
        if (snapshot.schemaVersion() != SCHEMA) {
            throw new IllegalStateException("Unsupported function catalog schema: " + snapshot.schemaVersion());
        }
        return validateAndSort(snapshot.functions());
    }

    public byte[] encodeValidated(List<RegisteredFunction> sorted) {
        return objectMapper.writeValueAsBytes(new FunctionCatalogSnapshot(SCHEMA, sorted));
    }

    public List<RegisteredFunction> validateAndSort(Collection<RegisteredFunction> functions) {
        return FunctionCatalogRecords.validateAndSort(functions, spec -> validator.validate(spec).isEmpty());
    }

}
