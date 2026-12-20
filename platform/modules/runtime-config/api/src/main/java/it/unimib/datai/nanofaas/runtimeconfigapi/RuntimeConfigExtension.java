package it.unimib.datai.nanofaas.runtimeconfigapi;

import java.util.List;
import java.util.Map;

/** A namespace that prepares a complete, validated change before publishing it. */
public interface RuntimeConfigExtension {
    String namespace();

    Map<String, Object> snapshot();

    List<String> validate(Map<String, Object> patch);

    /** Compute the candidate from a validated patch without changing live state. */
    PreparedRuntimeConfigChange prepare(Map<String, Object> patch);
}
