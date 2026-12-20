package it.unimib.datai.nanofaas.controlplane.registry;

import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.controlplane.registry.catalog.FunctionCatalogCodec;
import jakarta.validation.Validator;
import java.io.IOException;
import it.unimib.datai.nanofaas.controlplaneapi.persistence.AtomicFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class FunctionCatalog implements FunctionCatalogStorage {
    private final Path path;
    private final FunctionCatalogCodec codec;

    public FunctionCatalog(FunctionCatalogProperties properties, ObjectMapper objectMapper, Validator validator) {
        this.path = properties.path();
        this.codec = new FunctionCatalogCodec(objectMapper, validator);
    }

    @Override
    public List<RegisteredFunction> load() {
        if (Files.notExists(path)) {
            return List.of();
        }
        try {
            return codec.decode(Files.readAllBytes(path));
        } catch (IllegalStateException exception) {
            throw exception;
        } catch (IOException | RuntimeException exception) {
            throw new IllegalStateException("Cannot load function catalog: " + path, exception);
        }
    }

    // ponytail: every mutation rewrites and fsyncs the whole catalog, serialized on the registry
    // monitor (including autoscaler setReplicas ticks). This is the "atomic snapshot before success"
    // durability guarantee; write-behind with a coalesced flush is the upgrade path if throughput
    // becomes the bottleneck.
    @Override
    public void save(Collection<RegisteredFunction> functions) {
        List<RegisteredFunction> sorted = codec.validateAndSort(functions);
        AtomicFile.replace(path, codec.encodeValidated(sorted));
    }
}
