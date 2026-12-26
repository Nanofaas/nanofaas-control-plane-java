package it.unimib.datai.nanofaas.controlplane.registry.catalog;

import com.fasterxml.jackson.annotation.JsonInclude;
import it.unimib.datai.nanofaas.controlplaneapi.registry.DeploymentMetadata;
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
        this.objectMapper = objectMapper.rebuild().addMixIn(DeploymentMetadata.class, OptionalLimits.class).build();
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

    /**
     * The fields of {@link DeploymentMetadata} newer than the schema. A null one is left out: a control
     * plane from before it refuses the unknown field even when it is null. A mixin because the contract
     * library that owns the record has no Jackson.
     */
    interface OptionalLimits {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        BigDecimal desiredCpu();

        @JsonInclude(JsonInclude.Include.NON_NULL)
        Integer desiredMemoryMiB();
    }
}
