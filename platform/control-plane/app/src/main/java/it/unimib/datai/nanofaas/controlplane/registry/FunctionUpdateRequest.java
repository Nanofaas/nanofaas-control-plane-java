package it.unimib.datai.nanofaas.controlplane.registry;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import it.unimib.datai.nanofaas.common.model.ConcurrencyControlConfig;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/** Omitted fields keep their values. An explicit environment replaces the user map. */
@JsonIgnoreProperties(ignoreUnknown = false)
public record FunctionUpdateRequest(
        @Min(1) Integer concurrency,
        @Min(1) @Max(FunctionSpec.MAX_TIMEOUT_MS) Integer timeoutMs,
        @Min(0) Integer maxRetries,
        ConcurrencyControlConfig concurrencyControl,
        String image,
        java.util.Map<String, String> env
) {
    public FunctionUpdateRequest {
        if (env != null) env = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(env));
    }

    @Override
    public java.util.Map<String, String> env() {
        return env == null ? null : java.util.Collections.unmodifiableMap(env);
    }

    public FunctionUpdateRequest(Integer concurrency, Integer timeoutMs, Integer maxRetries,
                                ConcurrencyControlConfig concurrencyControl) {
        this(concurrency, timeoutMs, maxRetries, concurrencyControl, null, null);
    }

    /**
     * Returns a copy of {@code current} with the non-null fields of this request applied.
     * {@code concurrencyControl} replaces the block wholesale — it is not merged field by field.
     */
    public FunctionSpec applyTo(FunctionSpec current) {
        if (image != null && !image.matches("[a-zA-Z0-9][a-zA-Z0-9._:/@-]*")) {
            throw new IllegalArgumentException("Invalid function image reference");
        }
        if (env != null) {
            var reserved = java.util.Set.of("FUNCTION_NAME", "WARM", "TIMEOUT_MS",
                    "EXECUTION_MODE", "WATCHDOG_CMD", "CALLBACK_URL");
            env.forEach((key, value) -> {
                if (!key.matches("[A-Za-z_][A-Za-z0-9_]*") || reserved.contains(key)
                        || value == null || value.indexOf(0) >= 0) {
                    throw new IllegalArgumentException("Invalid or reserved function environment entry");
                }
            });
        }
        return new FunctionSpec(
                current.name(),
                image == null ? current.image() : image,
                current.command(),
                env == null ? current.env() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(env)),
                current.resources(),
                timeoutMs == null ? current.timeoutMs() : timeoutMs,
                concurrency == null ? current.concurrency() : concurrency,
                current.queueSize(),
                maxRetries == null ? current.maxRetries() : maxRetries,
                current.endpointUrl(),
                current.executionMode(),
                current.runtimeMode(),
                current.runtimeCommand(),
                concurrencyControl == null
                        ? current.scalingConfig()
                        : withConcurrencyControl(current.scalingConfig(), concurrencyControl),
                current.imagePullSecrets(),
                current.offload()
        );
    }

    private static ScalingConfig withConcurrencyControl(ScalingConfig current, ConcurrencyControlConfig control) {
        return current == null
                ? new ScalingConfig(null, null, null, null, control)
                : new ScalingConfig(
                        current.strategy(),
                        current.minReplicas(),
                        current.maxReplicas(),
                        current.metrics(),
                        control
                );
    }
}
